/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.membership.messaging.beg;

import com.google.common.base.Suppliers;
import com.google.protobuf.ByteString;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.bloomFilters.BloomFilter.DigestBloomFilter;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.MessageAdapter;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.Msg;
import com.hellblazer.delos.messaging.proto.AgedMessage;
import com.hellblazer.delos.utils.Entropy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Thread-safe message buffer for BoundedEpidemicGossip.
 * Handles message storage, deduplication, age-based expiry, and Byzantine defenses.
 * <p>
 * Extracted from BoundedEpidemicGossip for improved testability (Delos-ybss).
 *
 * @author hal.hildebrand
 * @see BoundedEpidemicGossip
 */
public class MessageBuffer {
    private static final Logger log = LoggerFactory.getLogger(MessageBuffer.class);

    // Max messages per source per round (prevents flooding attacks)
    private static final int MAX_MESSAGES_PER_SOURCE = 100;
    /**
     * The most bytes of messages in one gossip message, unless a single one is larger. A block of CHOAM is cut at 3 MiB,
     * and is to fit with its header and certifications: one that does not is sent only when it is drawn first.
     */
    static final int MAX_RECONCILED_BYTES = 3584 * 1024;

    // With the seed of a filter, what that filter holds if its sender knows messages by their present hash, and not
    // only by the former one
    private static final Digest PRESENT_HASHES = DigestAlgorithm.DEFAULT.digest("beg: present message hashes");

    private final int              bufferSize;
    private final double           falsePositiveRate;
    private final int              maxMessages;
    private final int              maxMessageSize;
    private final IntSupplier      maxAge;
    private final int              highWaterMark;
    private final MessageAdapter   adapter;
    private final BegMetrics       metrics;
    private final Digest           memberId;
    private final Digest           contextId;
    private final Consumer<List<Msg>> deliveryCallback;

    private final Semaphore          garbageCollecting = new Semaphore(1);
    private final AtomicInteger      round             = new AtomicInteger();
    private final Map<Digest, State> state             = new ConcurrentHashMap<>();
    /** What was dropped before its time, with its age. Others still have it, and it must not be delivered again */
    private final Map<Digest, Evicted> evicted           = new ConcurrentHashMap<>();
    private final Semaphore          tickGate          = new Semaphore(1);
    // Per-source message count for rate limiting (Delos-d1an Byzantine defense)
    private final Map<Digest, AtomicInteger> sourceMessageCount = new ConcurrentHashMap<>();
    /** How many messages each member has brought in this round that were not genuine, and those not verified yet */
    private final Map<Digest, AtomicInteger> unverified         = new ConcurrentHashMap<>();

    /**
     * Immutable message state with thread-safe age tracking.
     * The AgedMessage is immutable; age is tracked separately via AtomicInteger
     * to allow lock-free concurrent updates.
     *
     * @param formerHash the hash by which members of an earlier build know the message, or null. It is computed when a
     *                   filter needs it, and so not for a duplicate
     * @param position   where the message stands in the order of the messages, or null
     * @param from       the member that brought the message first, which need not be its source
     */
    record State(Digest hash, Supplier<Digest> formerHash, Supplier<Long> position, AgedMessage msg, AtomicInteger age,
                 Digest from) {
        State(Digest hash, Supplier<Digest> formerHash, Supplier<Long> position, AgedMessage msg, Digest from) {
            this(hash, formerHash, position, msg, new AtomicInteger(msg.getAge()), from);
        }

        /**
         * Build an AgedMessage with the current age value for transmission.
         */
        AgedMessage buildWithCurrentAge() {
            return AgedMessage.newBuilder(msg).setAge(age.get()).build();
        }
    }

    /**
     * Create a new MessageBuffer.
     *
     * @param bufferSize       maximum buffer capacity
     * @param falsePositiveRate bloom filter false positive rate
     * @param maxMessages      max messages per receive batch
     * @param maxMessageSize   max message size in bytes
     * @param maxAge           max age before expiry (rounds), which grows with the members
     * @param adapter          message adapter for verification/hashing
     * @param metrics          metrics recorder (may be null)
     * @param memberId         local member ID for logging
     * @param contextId        context ID for logging
     * @param deliveryCallback callback to deliver verified messages
     */
    public MessageBuffer(int bufferSize, double falsePositiveRate, int maxMessages, int maxMessageSize,
                         IntSupplier maxAge, MessageAdapter adapter, BegMetrics metrics,
                         Digest memberId, Digest contextId, Consumer<List<Msg>> deliveryCallback) {
        this.bufferSize = bufferSize;
        this.falsePositiveRate = falsePositiveRate;
        this.maxMessages = maxMessages;
        this.maxMessageSize = maxMessageSize;
        this.maxAge = maxAge;
        this.adapter = adapter;
        this.metrics = metrics;
        this.memberId = memberId;
        this.contextId = contextId;
        this.deliveryCallback = deliveryCallback;
        // Ensure highWaterMark is at least 1 for tiny buffer sizes
        this.highWaterMark = Math.max(1, (int) (bufferSize * 0.9));
    }

    public void clear() {
        state.clear();
        evicted.clear();
        sourceMessageCount.clear();
        unverified.clear();
    }

    /**
     * The messages this member has. If earlier builds hash messages in another way, the filter holds two hashes of each:
     * the former, for a member of such a build to look up, and the present, which this build looks up. Messages can be
     * made up to have a given former hash, so the present ones, and the marker which says that they are there, depend on
     * the seed of the filter. That is not known until the filter is made.
     */
    public BloomFilter<Digest> forReconcilliation() {
        long seed = Entropy.nextBitsStreamLong();
        if (adapter.formerHasher() == null) {
            var biff = new DigestBloomFilter(seed, bufferSize + evicted.size(), falsePositiveRate);
            // Bloom filter doesn't require ordering - skip shuffle (Delos-2ft7)
            state.keySet().forEach(biff::add);
            evicted.keySet().forEach(biff::add);
            return biff;
        }
        var biff = new DigestBloomFilter(seed, 2 * (bufferSize + evicted.size()) + 1, falsePositiveRate);
        biff.add(PRESENT_HASHES.prefix(seed));
        state.values().forEach(s -> {
            biff.add(s.hash.prefix(seed));
            var former = s.formerHash.get();
            if (former != null) {
                biff.add(former);
            }
        });
        evicted.forEach((hash, e) -> {
            biff.add(hash.prefix(seed));
            if (e.formerHash != null) {
                biff.add(e.formerHash);
            }
        });
        return biff;
    }

    /**
     * @param from the member that brings the messages
     */
    public void receive(List<AgedMessage> messages, Digest from) {
        if (messages.isEmpty()) {
            return;
        }
        log.trace("receiving: {} msgs on: {}", messages.size(), memberId);
        final var maxAge = this.maxAge.getAsInt();
        // Log DoS protection filtering if active
        int inputSize = messages.size();
        if (inputSize > maxMessages) {
            log.debug("DoS protection: truncating {} messages to {} limit on: {}",
                      inputSize, maxMessages, memberId);
        }

        // Phase 1: Fast filtering (no crypto) - collect candidates for verification
        List<State> candidates = messages.stream()
                        .limit(maxMessages)
                        // Filter oversized messages (DoS protection)
                        .filter(am -> {
                            boolean ok = am.getContent().size() <= maxMessageSize;
                            if (!ok) {
                                log.debug("DoS protection: rejecting oversized message ({} > {} bytes) on: {}",
                                          am.getContent().size(), maxMessageSize, memberId);
                            }
                            return ok;
                        })
                        // Age bounds validation (Delos-d1an Byzantine defense)
                        .filter(am -> {
                            int age = am.getAge();
                            if (age < 0 || age > maxAge) {
                                log.debug("Byzantine defense: rejecting invalid age {} (valid: 0-{}) on: {}",
                                          age, maxAge, memberId);
                                return false;
                            }
                            if (metrics != null) {
                                metrics.recordMessageAge(age);
                            }
                            return true;
                        })
                        // Per-source rate limiting (Delos-d1an Byzantine defense). A message counts once it is verified
                        .filter(am -> {
                            List<Digest> sources = read(adapter.source(), am.getContent());
                            if (sources == null) {
                                return false;
                            }
                            for (Digest source : sources) {
                                var counter = sourceMessageCount.get(source);
                                if (counter != null && counter.get() >= MAX_MESSAGES_PER_SOURCE) {
                                    limited(source);
                                    return false;
                                }
                            }
                            return true;
                        })
                        // Create state with hash
                        .map(am -> stateOf(am, from))
                        .filter(Objects::nonNull)
                        // Insert-first dedup using putIfAbsent (Delos-l1bl)
                        .filter(s -> {
                            var existing = state.putIfAbsent(s.hash, s);
                            if (existing != null) {
                                // Duplicate - update age if incoming is fresher
                                int previousAge = existing.age.get();
                                int incomingAge = s.age.get();
                                if (incomingAge < previousAge) {
                                    existing.age.updateAndGet(prev -> Math.min(prev, incomingAge));
                                }
                                if (metrics != null) {
                                    metrics.incrementDedupCount();
                                }
                                return false;
                            }
                            // Looked up after the message is in, as one is in here before it is out of the other
                            if (evicted.containsKey(s.hash)) {
                                state.remove(s.hash, s);
                                if (metrics != null) {
                                    metrics.incrementDedupCount();
                                }
                                return false;
                            }
                            return true; // New message, need verification
                        })
                        .toList();

        // Phase 2: Parallel signature verification using virtual threads (Delos-7set)
        // This prevents crypto from blocking the gossip receiver
        List<Msg> verified;
        if (candidates.size() <= 1) {
            // Single message - verify inline (no parallelism overhead)
            verified = candidates.stream()
                .filter(this::verifyAndTrack)
                .map(this::toDeliver)
                .filter(Objects::nonNull)
                .toList();
        } else {
            // Multiple messages - verify in parallel with virtual threads
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var futures = candidates.stream()
                    .map(s -> CompletableFuture.supplyAsync(() -> verifyAndTrack(s) ? s : null, executor))
                    .toList();
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
                verified = futures.stream()
                    .map(f -> {
                        try { return f.join(); } catch (Exception e) { return null; }
                    })
                    .filter(Objects::nonNull)
                    .map(this::toDeliver)
                    .filter(Objects::nonNull)
                    .toList();
            }
        }

        deliveryCallback.accept(verified);
        gc();
        // Record buffer size for observability (Delos-xwen)
        if (metrics != null) {
            metrics.recordBufferSize(state.size());
        }
    }

    /**
     * Verify signature and track metrics. Returns true if verified, false otherwise.
     * On failure, removes the entry from state that was added during dedup.
     */
    private boolean verifyAndTrack(State s) {
        // Counted before the check, as one can bring many at the same time, and taken back if the message is genuine
        final var brought = unverified.computeIfAbsent(s.from, _ -> new AtomicInteger());
        if (brought.incrementAndGet() > maxMessages) {
            brought.decrementAndGet();
            drop(s);
            log.debug("Byzantine defense: not verified, as too many from: {} were not genuine this round on: {}", s.from,
                      memberId);
            return false;
        }
        long verifyStart = metrics != null ? System.nanoTime() : 0;
        boolean verified = Boolean.TRUE.equals(read(adapter.verifier()::test, s.msg.getContent()));
        if (metrics != null) {
            metrics.recordVerificationDuration(System.nanoTime() - verifyStart);
        }
        if (!verified) {
            drop(s);
            if (metrics != null) {
                metrics.incrementVerificationFailure();
            }
            log.debug("Signature verification failed for: {} on: {}", s.hash, memberId);
            return false;
        }
        brought.decrementAndGet();
        return isWithinLimit(s);
    }

    /**
     * Count a verified message for those that made it. Anyone can name another as the source of one that is not, and would
     * use up its limit. One that is over the limit is not kept: the others bring it again
     */
    private boolean isWithinLimit(State s) {
        var sources = read(adapter.source(), s.msg.getContent());
        if (sources == null) {
            drop(s);
            return false;
        }
        for (Digest source : sources) {
            if (sourceMessageCount.computeIfAbsent(source, _ -> new AtomicInteger()).incrementAndGet()
            > MAX_MESSAGES_PER_SOURCE) {
                limited(source);
                drop(s);
                return false;
            }
        }
        return true;
    }

    /** As if it had never come. A full buffer may have dropped it before it was verified, and would not take it again */
    private void drop(State s) {
        state.remove(s.hash, s);
        evicted.remove(s.hash);
    }

    private void limited(Digest source) {
        log.debug("Byzantine defense: rate limiting source {} (>{} msgs/round) on: {}", source, MAX_MESSAGES_PER_SOURCE,
                  memberId);
        if (metrics != null) {
            metrics.incrementRateLimitRejection();
        }
    }

    /** @return what the handlers get, or null if the message cannot be read. It is not kept then */
    private Msg toDeliver(State s) {
        var delivered = read(content -> new Msg(adapter.source().apply(content), adapter.extractor().apply(s.msg), s.hash),
                             s.msg.getContent());
        if (delivered == null) {
            state.remove(s.hash, s);
        }
        return delivered;
    }

    /**
     * What the adapter makes of the content, or null if it cannot read that. One that is thrown out of here would end the
     * batch, with messages in the state that were not verified, and that no other member would bring again.
     */
    private <T> T read(Function<ByteString, T> function, ByteString content) {
        try {
            return function.apply(content);
        } catch (RuntimeException e) {
            log.debug("Dropping a message that cannot be read on: {}", memberId, e);
            return null;
        }
    }

    /** @return null if the message cannot be read */
    private State stateOf(AgedMessage message, Digest from) {
        var content = message.getContent();
        var hash = read(adapter.hasher(), content);
        return hash == null ? null : new State(hash, Suppliers.memoize(
        () -> adapter.formerHasher() == null ? null : adapter.formerHasher().apply(content))::get, Suppliers.memoize(
        () -> adapter.position() == null ? null : read(adapter.position(), content))::get, message, from);
    }

    /**
     * How to tell from a filter whether the member that sent it lacks a message. The former hash counts only if that
     * member knows no other: messages can share it, and a member that has one of them may still need the other.
     */
    private Predicate<State> lackedBy(BloomFilter<Digest> biff) {
        if (adapter.formerHasher() == null) {
            return s -> !biff.contains(s.hash);
        }
        long seed = biff.getSeed();
        if (biff.contains(PRESENT_HASHES.prefix(seed))) {
            return s -> !biff.contains(s.hash.prefix(seed));
        }
        return s -> {
            var former = s.formerHash.get();
            return former != null && !biff.contains(former);
        };
    }

    /**
     * All of these if they fit into one gossip message, else those which do, drawn at random, and one at least. gRPC
     * refuses a message over 4 MiB, and would refuse the same ones each time. The others follow in later rounds. As a
     * member may refuse some of them each time, in a fixed order those could keep out the rest.
     */
    private static List<AgedMessage> fit(List<AgedMessage> messages) {
        if (messages.stream().mapToLong(MessageBuffer::sizeOf).sum() <= MAX_RECONCILED_BYTES) {
            return messages;
        }
        var drawn = new ArrayList<>(messages);
        Collections.shuffle(drawn, ThreadLocalRandom.current());
        var fitting = new ArrayList<AgedMessage>();
        var left = (long) MAX_RECONCILED_BYTES;
        for (var message : drawn) {
            var size = sizeOf(message);
            if (size <= left || fitting.isEmpty()) {
                fitting.add(message);
                left -= size;
            }
        }
        return fitting;
    }

    /** With its tag and length in the gossip message */
    private static int sizeOf(AgedMessage message) {
        return message.getSerializedSize() + 8;
    }

    public Iterable<? extends AgedMessage> reconcile(BloomFilter<Digest> biff, Digest from) {
        return reconcile(biff, from, null);
    }

    /**
     * @param biff    what the other member has
     * @param from    the other member
     * @param reached the position up to which it needs no messages, or null. It says so of itself, and nobody else goes
     *                without a message if that is not true
     * @return what it lacks
     */
    public Iterable<? extends AgedMessage> reconcile(BloomFilter<Digest> biff, Digest from, Long reached) {
        final var maxAge = this.maxAge.getAsInt();
        // PriorityQueue sorts by age - no need to shuffle first (Delos-2ft7)
        var lacked = lackedBy(biff);
        PriorityQueue<State> mailBox = new PriorityQueue<>(
        Comparator.comparingInt(s -> s.age.get()));
        state.values()
             .stream()
             .filter(s -> s.age.get() < maxAge)
             .filter(lacked)
             .filter(s -> reached == null || !isUpTo(s.position.get(), reached))
             .forEach(mailBox::add);
        List<AgedMessage> reconciled = fit(mailBox.stream().map(State::buildWithCurrentAge).toList());
        if (!reconciled.isEmpty()) {
            log.trace("reconciled: {} for: {} on: {}", reconciled.size(), from, memberId);
        }
        return reconciled;
    }

    private static boolean isUpTo(Long position, long reached) {
        return position != null && Long.compareUnsigned(position, reached) <= 0;
    }

    public int round() {
        return round.get();
    }

    public AgedMessage send(ByteString msg, SigningMember member) {
        AgedMessage message = AgedMessage.newBuilder().setContent(adapter.wrapper().apply(member, msg)).build();
        var s = stateOf(message, memberId);
        if (s == null) {
            throw new IllegalArgumentException("The adapter cannot read what it has wrapped on: " + memberId);
        }
        var hash = s.hash;
        state.put(hash, s);
        log.trace("Send message:{} on: {}", hash, member.getId());
        return message;
    }

    public int size() {
        return state.size();
    }

    public void tick() {
        round.incrementAndGet();
        // Reset per-source rate limits each round (Delos-d1an)
        sourceMessageCount.clear();
        unverified.clear();
        if (!tickGate.tryAcquire()) {
            log.trace("Unable to acquire tick gate for: {} tick already in progress on: {}", contextId,
                      memberId);
            return;
        }
        try {
            final var maxAge = this.maxAge.getAsInt();
            var trav = state.entrySet().iterator();
            int gcd = 0;
            while (trav.hasNext()) {
                var next = trav.next().getValue();
                int currentAge = next.age.get();
                if (currentAge >= maxAge) {
                    trav.remove();
                    gcd++;
                } else {
                    next.age.incrementAndGet();
                }
            }
            evicted.values().removeIf(e -> e.age.getAndIncrement() >= maxAge);
            if (gcd != 0)
                log.trace("GC'ing: {} on: {}", gcd, memberId);
        } finally {
            tickGate.release();
        }
    }

    private void gc() {
        if ((size() < highWaterMark) || !garbageCollecting.tryAcquire()) {
            return;
        }
        try {
            int startSize = state.size();
            if (startSize < highWaterMark) {
                return;
            }
            log.trace("Compacting buffer: {} size: {} on: {}", contextId, startSize, memberId);
            purgeTheAged();
            if (size() > bufferSize) {
                log.warn("Buffer overflow: {} > {} after compact for: {} on: {} ", size(), bufferSize,
                         contextId, memberId);
                evict();
            }
            int freed = startSize - state.size();
            if (freed > 0) {
                log.debug("Buffer freed: {} after compact for: {} on: {} ", freed, contextId, memberId);
                // Record GC cycle metrics (Delos-xwen)
                if (metrics != null) {
                    metrics.recordGcCycle(freed);
                }
            }
        } finally {
            garbageCollecting.release();
        }
    }

    /**
     * Drop messages until the buffer has its size, each time the oldest of the member that brought the most. The source
     * of a message may not be known, or be made up, so a member that floods another uses up its own share and not that
     * of the rest. What is dropped has been delivered here; others may no longer get it from this member. Its hash is
     * kept for as long as the message would have been, or another member would bring it and it would be delivered again.
     */
    private void evict() {
        var byMember = new HashMap<Digest, PriorityQueue<Aged>>();
        for (var s : state.values()) {
            byMember.computeIfAbsent(s.from, _ -> new PriorityQueue<>(Comparator.comparingInt(Aged::age).reversed()))
                    .add(new Aged(s, s.age.get()));
        }
        for (int excess = size() - bufferSize; excess > 0; excess--) {
            var most = Collections.max(byMember.values(), Comparator.comparingInt(PriorityQueue::size)).poll();
            if (most == null) {
                return;
            }
            var s = most.state;
            evicted.put(s.hash, new Evicted(s.formerHash.get(), new AtomicInteger(most.age)));
            if (!state.remove(s.hash, s)) {
                evicted.remove(s.hash); // refused meanwhile, and it can come again
            }
        }
        var excess = evicted.size() - bufferSize;
        if (excess > 0) {
            evicted.entrySet()
                   .stream()
                   .map(e -> new AbstractMap.SimpleEntry<>(e.getKey(), e.getValue().age.get()))
                   .sorted(Map.Entry.<Digest, Integer>comparingByValue().reversed())
                   .limit(excess)
                   .forEach(e -> evicted.remove(e.getKey()));
        }
    }

    /** What is left of a message that was dropped before its time. At most as many are kept as the buffer has messages */
    private record Evicted(Digest formerHash, AtomicInteger age) {
    }

    /** The age as it was: that of the state changes while they are put in order */
    private record Aged(State state, int age) {
    }

    private void purgeTheAged() {
        final var maxAge = this.maxAge.getAsInt();
        // Direct iteration is O(n), vs O(n log n) for PriorityQueue (Delos-2ft7)
        var iterator = state.values().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (entry.age.get() > maxAge) {
                iterator.remove();
            }
        }
    }
}
