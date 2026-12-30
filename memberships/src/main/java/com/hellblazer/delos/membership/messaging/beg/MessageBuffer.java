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
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.Parameters;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.Verdict;
import com.hellblazer.delos.messaging.proto.AgedMessage;
import com.hellblazer.delos.utils.Entropy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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

    /**
     * So many genuine messages of one position are taken from others in the time that a message is kept. They say the same,
     * and whoever passes one on may be able to change it so that it is another one and still genuine
     */
    public static final int MAX_VERSIONS = 5;

    // With the seed of a filter, what that filter holds if its sender knows messages by their present hash, and not
    // only by the former one
    private static final Digest PRESENT_HASHES = DigestAlgorithm.DEFAULT.digest("beg: present message hashes");

    private final int              bufferSize;
    private final double           falsePositiveRate;
    private final int              maxMessages;
    private final int              maxMessageSize;
    private final long             maxBytes;
    private final IntSupplier      maxAge;
    private final int              highWaterMark;
    private final MessageAdapter   adapter;
    private final BegMetrics       metrics;
    private final Digest           memberId;
    private final Digest           contextId;
    private final Consumer<List<Msg>> deliveryCallback;

    /** Told of each message that is new and genuine, before it is delivered */
    private volatile Consumer<State> genuine = _ -> {
    };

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
    /** How many messages each member has brought in this round of positions that had enough */
    private final Map<Digest, AtomicInteger> superfluous        = new ConcurrentHashMap<>();
    /** The genuine messages that others brought of each position. They count for as long as they could be kept */
    private final Map<Long, Versions>        versions           = new ConcurrentHashMap<>();
    /** How often the adapter has learned something by which it can judge more messages */
    private final AtomicInteger              learned            = new AtomicInteger();

    /**
     * Immutable message state with thread-safe age tracking.
     * The AgedMessage is immutable; age is tracked separately via AtomicInteger
     * to allow lock-free concurrent updates.
     *
     * @param formerHash the hash by which members of an earlier build know the message, or null. It is computed when a
     *                   filter needs it, and so not for a duplicate
     * @param position   where the message stands in the order of the messages, or null
     * @param from       the member that brought the message first, which need not be its source
     * @param since      the round it came in
     * @param verdict    what the adapter makes of it, or null while it has yet to be judged. Only what is genuine is passed
     *                   on
     * @param learned    what the count of that name was before the message was judged
     */
    record State(Digest hash, Supplier<Digest> formerHash, Supplier<Long> position, AgedMessage msg, AtomicInteger age,
                 Digest from, int since, AtomicReference<Verdict> verdict, AtomicInteger learned) {
        State(Digest hash, Supplier<Digest> formerHash, Supplier<Long> position, AgedMessage msg, Digest from, int since) {
            this(hash, formerHash, position, msg, new AtomicInteger(msg.getAge()), from, since, new AtomicReference<>(),
                 new AtomicInteger());
        }

        boolean isGenuine() {
            return verdict.get() == Verdict.GENUINE;
        }

        int size() {
            return msg.getContent().size();
        }

        /**
         * Build an AgedMessage with the current age value for transmission.
         */
        AgedMessage buildWithCurrentAge() {
            return AgedMessage.newBuilder(msg).setAge(age.get()).build();
        }
    }

    public MessageBuffer(int bufferSize, double falsePositiveRate, int maxMessages, int maxMessageSize,
                         IntSupplier maxAge, MessageAdapter adapter, BegMetrics metrics, Digest memberId,
                         Digest contextId, Consumer<List<Msg>> deliveryCallback) {
        this(bufferSize, falsePositiveRate, maxMessages, maxMessageSize, Parameters.DEFAULT_MAX_BUFFER_BYTES, maxAge,
             adapter, metrics, memberId, contextId, deliveryCallback);
    }

    /**
     * Create a new MessageBuffer.
     *
     * @param bufferSize       maximum buffer capacity
     * @param falsePositiveRate bloom filter false positive rate
     * @param maxMessages      max messages per receive batch
     * @param maxMessageSize   max message size in bytes
     * @param maxBytes         the most bytes of messages to keep
     * @param maxAge           max age before expiry (rounds), which grows with the members
     * @param adapter          message adapter for verification/hashing
     * @param metrics          metrics recorder (may be null)
     * @param memberId         local member ID for logging
     * @param contextId        context ID for logging
     * @param deliveryCallback callback to deliver verified messages
     */
    public MessageBuffer(int bufferSize, double falsePositiveRate, int maxMessages, int maxMessageSize, long maxBytes,
                         IntSupplier maxAge, MessageAdapter adapter, BegMetrics metrics,
                         Digest memberId, Digest contextId, Consumer<List<Msg>> deliveryCallback) {
        this.bufferSize = bufferSize;
        this.falsePositiveRate = falsePositiveRate;
        this.maxMessages = maxMessages;
        this.maxMessageSize = maxMessageSize;
        this.maxBytes = maxBytes;
        this.maxAge = maxAge;
        this.adapter = adapter;
        this.metrics = metrics;
        this.memberId = memberId;
        this.contextId = contextId;
        this.deliveryCallback = deliveryCallback;
        // Ensure highWaterMark is at least 1 for tiny buffer sizes
        this.highWaterMark = Math.max(1, (int) (bufferSize * 0.9));
    }

    void onGenuine(Consumer<State> genuine) {
        this.genuine = genuine;
    }

    public void clear() {
        state.clear();
        evicted.clear();
        sourceMessageCount.clear();
        unverified.clear();
        superfluous.clear();
        versions.clear();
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
                                // Duplicate - update age if incoming is fresher. The message is as old as the time it
                                // has been here at least, or whoever sends it again and again could keep it for ever
                                int least = Math.max(s.age.get(), round.get() - existing.since);
                                existing.age.updateAndGet(prev -> Math.min(prev, least));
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

    /** The adapter has learned something: judge again what it could not tell of, and deliver what it now finds genuine */
    public void recheck() {
        learned.incrementAndGet();
        judgeAgain();
    }

    /** Judge again what was judged before the adapter learned the last it did. It would make the same of the others */
    public void judgeAgain() {
        var found = new ArrayList<Msg>();
        for (var s : state.values()) {
            if (s.verdict.get() != Verdict.UNKNOWN || s.learned.get() == learned.get()) {
                continue;
            }
            var verdict = judge(s);
            if (verdict == Verdict.FALSE) {
                refuse(s);
            } else if (verdict == Verdict.GENUINE && accept(s)) {
                genuine.accept(s);
                var msg = toDeliver(s);
                if (msg != null) {
                    found.add(msg);
                }
            }
        }
        if (!found.isEmpty()) {
            deliveryCallback.accept(found);
        }
    }

    private Verdict judge(State s) {
        s.learned.set(learned.get()); // before, as it may learn meanwhile
        var verdict = read(adapter.verifier(), s.msg.getContent());
        return verdict == null ? Verdict.FALSE : verdict;
    }

    private void refuse(State s) {
        drop(s);
        if (metrics != null) {
            metrics.incrementVerificationFailure();
        }
        log.debug("Verification failed for: {} on: {}", s.hash, memberId);
    }

    /**
     * Verify the message and track metrics. Returns true if it is to be delivered: it is genuine, or that cannot be told
     * yet. If not, removes the entry from state that was added during dedup.
     */
    private boolean verifyAndTrack(State s) {
        if (isSuperfluous(s)) {
            // The others would bring it again if its hash were not kept. But anyone can make up any number of them, and
            // their hashes are not to displace those of genuine messages
            if (superfluous.computeIfAbsent(s.from, _ -> new AtomicInteger()).incrementAndGet() <= maxMessages) {
                forget(s, s.age.get());
            } else {
                drop(s);
            }
            return false;
        }
        // Counted before the check, as one can bring many at the same time, and taken back if the message is genuine. One
        // of which that cannot be told yet counts, as it can be made up
        final var brought = unverified.computeIfAbsent(s.from, _ -> new AtomicInteger());
        if (brought.incrementAndGet() > maxMessages) {
            brought.decrementAndGet();
            drop(s);
            log.debug("Byzantine defense: not verified, as too many from: {} were not genuine this round on: {}", s.from,
                      memberId);
            return false;
        }
        long verifyStart = metrics != null ? System.nanoTime() : 0;
        var verdict = judge(s);
        if (metrics != null) {
            metrics.recordVerificationDuration(System.nanoTime() - verifyStart);
        }
        if (verdict == Verdict.FALSE) {
            refuse(s);
            return false;
        }
        if (verdict == Verdict.UNKNOWN) {
            s.verdict.set(verdict);
            return true;
        }
        brought.decrementAndGet();
        if (!accept(s)) {
            return false;
        }
        genuine.accept(s);
        return true;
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

    /** @return true if the message is genuine from now on, and was not before */
    private boolean accept(State s) {
        synchronized (s.verdict) { // two can judge it at the same time
            if (s.isGenuine() || !isWithinLimit(s)) {
                return false;
            }
            var position = s.position.get();
            if (position != null
            && versions.merge(position, new Versions(1, round.get()), (v, _) -> v.another()).count > MAX_VERSIONS) {
                forget(s, s.age.get());
                return false;
            }
            s.verdict.set(Verdict.GENUINE);
            return true;
        }
    }

    /** Whether as many genuine messages of its position have come as are kept, so that this one need not be judged */
    private boolean isSuperfluous(State s) {
        var position = s.position.get();
        var had = position == null ? null : versions.get(position);
        return had != null && had.count >= MAX_VERSIONS;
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
        () -> adapter.position() == null ? null : read(adapter.position(), content))::get, message, from, round.get());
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
     * member may refuse some of them each time, in a fixed order those could keep out the rest. The members that brought
     * them take turns, so that one that brings many does not keep out what the others brought.
     */
    private static List<AgedMessage> fit(List<State> lacked) {
        var all = lacked.stream().map(State::buildWithCurrentAge).toList();
        if (all.stream().mapToLong(MessageBuffer::sizeOf).sum() <= MAX_RECONCILED_BYTES) {
            return all;
        }
        var shuffled = new ArrayList<>(lacked);
        Collections.shuffle(shuffled, ThreadLocalRandom.current());
        var byMember = new LinkedHashMap<Digest, Deque<State>>();
        shuffled.forEach(s -> byMember.computeIfAbsent(s.from, _ -> new ArrayDeque<>()).add(s));
        var turns = new ArrayList<>(byMember.values());
        Collections.shuffle(turns, ThreadLocalRandom.current());
        var drawn = new ArrayList<AgedMessage>();
        while (!turns.isEmpty()) {
            turns.forEach(t -> drawn.add(t.poll().buildWithCurrentAge()));
            turns.removeIf(Deque::isEmpty);
        }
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
             .filter(State::isGenuine)
             .filter(s -> s.age.get() < maxAge)
             .filter(lacked)
             .filter(s -> reached == null || !isUpTo(s.position.get(), reached))
             .forEach(mailBox::add);
        List<AgedMessage> reconciled = fit(List.copyOf(mailBox));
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
        s.verdict.set(Verdict.GENUINE);
        state.put(hash, s);
        genuine.accept(s);
        gc();
        log.trace("Send message:{} on: {}", hash, member.getId());
        return message;
    }

    public int size() {
        return state.size();
    }

    /** @return the bytes of the messages kept */
    public long bytes() {
        return state.values().stream().mapToLong(State::size).sum();
    }

    public void tick() {
        round.incrementAndGet();
        // Reset per-source rate limits each round (Delos-d1an)
        sourceMessageCount.clear();
        unverified.clear();
        superfluous.clear();
        if (!tickGate.tryAcquire()) {
            log.trace("Unable to acquire tick gate for: {} tick already in progress on: {}", contextId,
                      memberId);
            return;
        }
        try {
            trimEvicted();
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
            versions.values().removeIf(v -> round.get() - v.since > maxAge);
            evicted.values().removeIf(e -> e.age.getAndIncrement() >= maxAge);
            if (gcd != 0)
                log.trace("GC'ing: {} on: {}", gcd, memberId);
        } finally {
            tickGate.release();
        }
    }

    private void gc() {
        if ((size() < highWaterMark && bytes() <= maxBytes) || !garbageCollecting.tryAcquire()) {
            return;
        }
        try {
            int startSize = state.size();
            if (startSize < highWaterMark && bytes() <= maxBytes) {
                return;
            }
            log.trace("Compacting buffer: {} size: {} on: {}", contextId, startSize, memberId);
            purgeTheAged();
            var bytes = bytes();
            if (size() > bufferSize || bytes > maxBytes) {
                log.warn("Buffer overflow: {} > {} or bytes: {} > {} after compact for: {} on: {} ", size(), bufferSize,
                         bytes, maxBytes, contextId, memberId);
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
     * Drop messages until the buffer has its size, each time the oldest of the member that brought the most: the most
     * messages if there are too many, else the most bytes. The source of a message may not be known, or be made up, so a
     * member that floods another uses up its own share and not that of the rest. What is dropped has been delivered here;
     * others may no longer get it from this member. Its hash is kept for as long as the message would have been, or
     * another member would bring it and it would be delivered again.
     */
    private void evict() {
        var byMember = new HashMap<Digest, Share>();
        int count = 0;
        long bytes = 0;
        for (var s : state.values()) {
            byMember.computeIfAbsent(s.from, _ -> new Share()).add(new Aged(s, s.age.get()));
            count++;
            bytes += s.size();
        }
        while (count > bufferSize || bytes > maxBytes) {
            var most = Collections.max(byMember.values(),
                                       count > bufferSize ? Comparator.<Share>comparingInt(share -> share.messages.size())
                                                          : Comparator.<Share>comparingLong(share -> share.bytes)).poll();
            if (most == null) {
                return;
            }
            var s = most.state;
            count--;
            bytes -= s.size();
            forget(s, most.age);
        }
        trimEvicted();
    }

    /** Keep only the hash */
    private void forget(State s, int age) {
        evicted.put(s.hash, new Evicted(s.formerHash.get(), new AtomicInteger(age)));
        if (!state.remove(s.hash, s)) {
            evicted.remove(s.hash); // refused meanwhile, and it can come again
        }
        if (evicted.size() > 2 * bufferSize) {
            trimEvicted();
        }
    }

    private void trimEvicted() {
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

    /** @param since the round in which the first came. The age that a message is said to have can be made up */
    private record Versions(int count, int since) {
        Versions another() {
            return new Versions(count + 1, since);
        }
    }

    /** What is left of a message that was dropped before its time. At most as many are kept as the buffer has messages */
    private record Evicted(Digest formerHash, AtomicInteger age) {
    }

    /** The age as it was: that of the state changes while they are put in order */
    private record Aged(State state, int age) {
    }

    /** What one member has brought, the oldest first */
    private static class Share {
        private final PriorityQueue<Aged> messages = new PriorityQueue<>(Comparator.comparingInt(Aged::age).reversed());
        private       long                bytes;

        void add(Aged aged) {
            messages.add(aged);
            bytes += aged.state.size();
        }

        Aged poll() {
            var oldest = messages.poll();
            if (oldest != null) {
                bytes -= oldest.state.size();
            }
            return oldest;
        }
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
