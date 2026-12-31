/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.membership.messaging.beg;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.archipelago.server.FernetServerInterceptor;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.proto.Biff;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.messaging.beg.comms.BegServer;
import com.hellblazer.delos.membership.messaging.beg.comms.Gossip;
import com.hellblazer.delos.messaging.proto.*;
import com.hellblazer.delos.utils.Utils;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.Executors;
import java.util.OptionalInt;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.hellblazer.delos.membership.messaging.beg.comms.BegClient.getCreate;

/**
 * Bounded epidemic gossip for disseminating messages across a ring topology.
 * <p>
 * This implementation provides best-effort message dissemination with Byzantine fault tolerance
 * through several defensive mechanisms:
 * <ul>
 *   <li><b>Bounded buffer</b> - Limited in messages and in bytes. When it is full, the member that brought the most
 *       gives way first</li>
 *   <li><b>Bounded message age</b> - Messages expire after maxAge rounds, preventing stale accumulation</li>
 *   <li><b>Bounded message size</b> - Oversized messages rejected to prevent DoS</li>
 *   <li><b>Per-source rate limiting</b> - Limits messages per source per round, if the adapter names their sources. For
 *       the blocks of CHOAM it does not</li>
 *   <li><b>Verification</b> - A message is passed on only once the adapter has found it genuine. What that takes is up to
 *       the adapter</li>
 *   <li><b>Predecessor validation</b> - Ring topology enforced on gossip operations</li>
 * </ul>
 * <p>
 * <b>Important:</b> This is NOT reliable broadcast in the formal distributed systems sense
 * (Bracha/Cachin). Messages may be lost due to buffer overflow, age expiry, network partitions,
 * or node failures. Use for disseminating already-certified content where occasional loss is
 * acceptable. For guaranteed delivery, use ChRbcGossip (Bracha-style reliable broadcast).
 *
 * @author hal.hildebrand
 * @see MessageBuffer
 */
public class BoundedEpidemicGossip {
    private static final Logger log = LoggerFactory.getLogger(BoundedEpidemicGossip.class);

    private static final int CIRCUIT_BREAKER_THRESHOLD = 10;
    /** An exchange in one of this many rounds past counts as recent */
    private static final int RECENT_ROUNDS             = 3;

    /** To how many others a member passes on a message at once, if messages have an order */
    private static final int PUSHED_TO      = 3;
    /** So many wait at most for one that is slow. It gets the others in the rounds */
    private static final int PUSHED_WAITING = 100;
    /** Messages up to this size are sent as they are. For larger ones it costs less to ask first who lacks them */
    private static final int PUSHED_BYTES   = 16 * 1024;
    /** Of so many positions a member knows whether it has passed on a message */
    private static final int PUSHED_BEFORE  = 1000;

    /** A round waits so long for the slower half of the members before it goes on without them, an exchange is two calls */
    private static final Duration FOR_THE_SLOWER = Duration.ofSeconds(2);

    private final MessageAdapter                                   adapter;
    private final MessageBuffer                                    buffer;
    private final Map<UUID, MessageHandler>                        channelHandlers = new ConcurrentHashMap<>();
    private final CommonCommunications<Gossip, Service> comm;
    private final Context<Member>                                  context;
    private final SigningMember                                    member;
    /** The position up to which this member needs no messages, or null */
    private final Supplier<Long>                                   reached;
    /** For a new message: which members have it without gossip, and so are not passed it at once */
    private final Function<ByteString, Predicate<Digest>>          supplied;
    private final BegMetrics                                       metrics;
    private final Parameters                                       params;
    private final Map<UUID, Consumer<Integer>>                     roundListeners  = new ConcurrentHashMap<>();
    private final AtomicBoolean                                    started         = new AtomicBoolean();
    private volatile ScheduledExecutorService                      scheduler;
    // Circuit breaker: track consecutive failures per handler (Delos-4oww)
    private final Map<UUID, AtomicInteger>                         handlerFailures = new ConcurrentHashMap<>();
    private final Set<UUID>                                        disabledHandlers = ConcurrentHashMap.newKeySet();
    // Health tracking
    private final AtomicInteger                                    lastSuccessfulRound = new AtomicInteger(-1);
    private final AtomicInteger                                    successfulGossips = new AtomicInteger();
    private final AtomicInteger                                    failedGossips = new AtomicInteger();
    /** The round of the last exchange with each member */
    private final Map<Digest, Integer>                             contacts      = new ConcurrentHashMap<>();
    /** The exchanges that have not ended */
    private final Map<Exchange, CompletableFuture<Void>>           underWay      = new ConcurrentHashMap<>();
    /** The positions of the messages that this member has passed on at once */
    private final ConcurrentSkipListSet<Long>                      pushed        = new ConcurrentSkipListSet<>(Long::compareUnsigned);
    /** What has come up while a member is being sent such messages. It is sent after them */
    private final Map<Digest, List<MessageBuffer.State>>           pushing       = new ConcurrentHashMap<>();
    /** The exchanges that took longer than a round waits */
    private final Map<Exchange, Late>                              late          = new ConcurrentHashMap<>();
    /** How long the last round would wait, in nanoseconds */
    private volatile long                                          patience      = FOR_THE_SLOWER.toNanos();
    /** Held to receive an answer, and by stop() so that none is received after it */
    private final ReadWriteLock                                    receiving     = new ReentrantReadWriteLock();
    private volatile ContactListener                               contactListener = (_, _) -> {
    };

    public BoundedEpidemicGossip(Context<Member> context, SigningMember member, Parameters parameters,
                                 Router communications, BegMetrics metrics, MessageAdapter adapter) {
        this(context, member, parameters, communications, metrics, adapter, () -> null);
    }

    /**
     * @param reached the position, see {@link MessageAdapter#position()}, up to which this member needs no messages, or null
     *                if there is none. The others then send it none of those. It passes on only what it was sent, so one that
     *                gets them in another way does not pass them on
     */
    public BoundedEpidemicGossip(Context<Member> context, SigningMember member, Parameters parameters,
                                 Router communications, BegMetrics metrics, MessageAdapter adapter,
                                 Supplier<Long> reached) {
        this(context, member, parameters, communications, metrics, adapter, reached, _ -> _ -> false);
    }

    /**
     * @param supplied for a new message, which members have it without gossip, as they make it themselves. It is not passed
     *                 on to these at once. If one lacks it after all, it gets it in the rounds
     */
    public BoundedEpidemicGossip(Context<Member> context, SigningMember member, Parameters parameters,
                                 Router communications, BegMetrics metrics, MessageAdapter adapter,
                                 Supplier<Long> reached, Function<ByteString, Predicate<Digest>> supplied) {
        this.reached = reached;
        this.supplied = supplied;
        this.params = parameters;
        this.context = context;
        this.member = member;
        this.metrics = metrics;
        this.adapter = adapter;
        // Use configurable maxAge with fallback to context TTL (Delos-i9nd)
        // Extract buffer to separate class for testability (Delos-ybss)
        buffer = new MessageBuffer(
            params.bufferSize,
            params.falsePositiveRate,
            params.maxMessages,
            params.maxMessageSize,
            params.maxBufferBytes,
            () -> params.getMaxAge(context),
            adapter,
            metrics,
            member.getId(),
            context.getId(),
            this::deliver
        );
        buffer.onGenuine(state -> {
            try {
                push(state);
            } catch (RuntimeException e) {
                // it is delivered here all the same, and the others get it in the rounds
                log.warn("Cannot pass on a message at once on: {}", member.getId(), e);
            }
        });
        this.comm = communications.create(member, context.getId(), new Service(),
                                          r -> new BegServer(communications.getClientIdentityProvider(), metrics, r),
                                          getCreate(metrics), Gossip.getLocalLoopback(member));
    }

    public static MessageAdapter defaultMessageAdapter(Context<Member> context, DigestAlgorithm algo) {
        final Predicate<ByteString> verifier = any -> {
            SignedDefaultMessage sdm;
            try {
                sdm = SignedDefaultMessage.parseFrom(any);
            } catch (InvalidProtocolBufferException e) {
                throw new IllegalStateException("Cannot unwrap", e);
            }
            var dm = sdm.getContent();
            var member = context.getMember(Digest.from(dm.getSource()));
            if (member == null) {
                return false;
            }
            return member.verify(JohnHancock.from(sdm.getSignature()), dm.toByteString());
        };
        final Function<ByteString, Digest> hasher = any -> {
            try {
                // Hash the content for deduplication, not the signature (which includes nonce)
                return algo.digest(SignedDefaultMessage.parseFrom(any).getContent().toByteString());
            } catch (InvalidProtocolBufferException e) {
                throw new IllegalStateException("Cannot unwrap", e);
            }
        };
        Function<ByteString, List<Digest>> source = any -> {
            try {
                return Collections.singletonList(
                Digest.from(SignedDefaultMessage.parseFrom(any).getContent().getSource()));
            } catch (InvalidProtocolBufferException e) {
                throw new IllegalStateException("Cannot unwrap", e);
            }
        };
        var sn = new AtomicInteger();
        BiFunction<SigningMember, ByteString, ByteString> wrapper = (m, any) -> {
            final var dm = DefaultMessage.newBuilder()
                                         .setNonce(sn.incrementAndGet())
                                         .setSource(m.getId().toDigeste())
                                         .setContent(any)
                                         .build();
            return SignedDefaultMessage.newBuilder()
                                       .setContent(dm)
                                       .setSignature(m.sign(dm.toByteString()).toSig())
                                       .build()
                                       .toByteString();
        };
        Function<AgedMessageOrBuilder, ByteString> extractor = am -> {
            try {
                return SignedDefaultMessage.parseFrom(am.getContent()).getContent().getContent();
            } catch (InvalidProtocolBufferException e) {
                throw new IllegalStateException("Cannot unwrap", e);
            }
        };
        return new MessageAdapter(verifier, hasher, source, wrapper, extractor);
    }

    public void clearBuffer() {
        log.warn("Clearing message buffer on: {}", member.getId());
        buffer.clear();
    }

    /**
     * Judge again the messages of which the adapter could not tell yet whether they are genuine. To be called when the
     * adapter has learned what it lacked. Nothing is judged again before.
     */
    public void recheck() {
        whileStarted(buffer::recheck);
    }

    private void whileStarted(Runnable action) {
        receiving.readLock().lock();
        try {
            if (started.get()) {
                action.run();
            }
        } finally {
            receiving.readLock().unlock();
        }
    }

    public Context<Member> getContext() {
        return context;
    }

    public Member getMember() {
        return member;
    }

    /**
     * @return the number of gossip rounds this member keeps a message for, from the round it is sent to the one that
     * drops it
     */
    public int messageLifetime() {
        return params.getMaxAge(context) + 1;
    }

    public int getRound() {
        return buffer.round();
    }

    public void publish(Message message) {
        publish(message, false);
    }

    public void publish(Message message, boolean notifyLocal) {
        if (!started.get()) {
            return;
        }
        AgedMessage m = buffer.send(message.toByteString(), member);
        if (notifyLocal) {
            deliver(Collections.singletonList(
            new Msg(Collections.singletonList(member.getId()), adapter.extractor.apply(m),
                    adapter.hasher.apply(m.getContent()))));
        }
    }

    public UUID register(Consumer<Integer> roundListener) {
        UUID reg = UUID.randomUUID();
        roundListeners.put(reg, roundListener);
        return reg;
    }

    public UUID registerHandler(MessageHandler listener) {
        UUID reg = UUID.randomUUID();
        channelHandlers.put(reg, listener);
        return reg;
    }

    public void removeHandler(UUID registration) {
        channelHandlers.remove(registration);
        handlerFailures.remove(registration);
        disabledHandlers.remove(registration);
    }

    public void removeRoundListener(UUID registration) {
        roundListeners.remove(registration);
    }

    /**
     * Reset a disabled handler's circuit breaker, allowing it to receive messages again.
     * @param registration the handler registration UUID
     * @return true if the handler was re-enabled, false if it wasn't disabled
     */
    public boolean resetHandler(UUID registration) {
        boolean wasDisabled = disabledHandlers.remove(registration);
        if (wasDisabled) {
            handlerFailures.remove(registration);
            log.info("Circuit breaker reset for handler on: {}", member.getId());
        }
        return wasDisabled;
    }

    // === Health Check API (Delos-2xfp) ===

    /**
     * Get the current health status of this broadcaster.
     */
    public HealthStatus getHealth() {
        int successful = successfulGossips.get();
        int failed = failedGossips.get();
        int total = successful + failed;
        double successRate = total > 0 ? (double) successful / total : 1.0;

        return new HealthStatus(
            started.get(),
            buffer.size(),
            params.bufferSize,
            successRate,
            buffer.round(),
            lastSuccessfulRound.get(),
            disabledHandlers.size(),
            channelHandlers.size()
        );
    }

    /**
     * Quick health check - returns true if broadcaster is operational.
     */
    public boolean isHealthy() {
        if (!started.get()) {
            return false;
        }
        // Healthy if: running, buffer not overflowing, and recent successful gossip
        int currentRound = buffer.round();
        boolean recentSuccess = lastSuccessfulRound.get() >= currentRound - RECENT_ROUNDS;
        boolean bufferOk = buffer.size() < params.bufferSize;
        return recentSuccess && bufferOk;
    }

    /**
     * The members that this one has exchanged digests with in the last {@value RECENT_ROUNDS} rounds,
     * whichever of the two began it. Each of them has sent what it had that this member lacked, unless it is faulty.
     */
    public List<Digest> recentContacts() {
        var since = buffer.round() - RECENT_ROUNDS;
        return contacts.entrySet().stream().filter(e -> e.getValue() >= since).map(Map.Entry::getKey).toList();
    }

    /** @param listener told of every exchange, and of every member that did not answer */
    public void setContactListener(ContactListener listener) {
        contactListener = Objects.requireNonNull(listener);
    }

    private void exchanged(Member with, boolean answered) {
        if (answered) {
            contacts.put(with.getId(), buffer.round());
        }
        try {
            contactListener.contact(with, answered);
        } catch (Throwable t) {
            log.error("Error in contact listener on: {}", member.getId(), t);
        }
    }

    @FunctionalInterface
    public interface ContactListener {
        void contact(Member with, boolean answered);
    }

    /**
     * Health status record for monitoring and orchestration.
     */
    public record HealthStatus(
        boolean running,
        int bufferSize,
        int bufferCapacity,
        double gossipSuccessRate,
        int currentRound,
        int lastSuccessfulRound,
        int disabledHandlers,
        int totalHandlers
    ) {
        public double bufferUtilization() {
            return bufferCapacity > 0 ? (double) bufferSize / bufferCapacity : 0.0;
        }

        public boolean isOverloaded() {
            return bufferUtilization() > 0.9;
        }
    }

    public void start(Duration duration) {
        start(duration, null);
    }

    public void start(Duration duration, Predicate<FernetServerInterceptor.HashedToken> validator) {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        log.info("Starting BoundedEpidemicGossip[{}] for {}", context.getId(), member.getId());
        comm.register(context.getId(), new Service(), validator);
        // Synchronize scheduler access to prevent race with concurrent stop()
        synchronized (this) {
            // Use platform thread for scheduler - virtual threads are for I/O (Delos-rnsw)
            scheduler = Executors.newScheduledThreadPool(1);
            // Start first round immediately (Delos-4ww4)
            scheduler.execute(Utils.wrapped(() -> oneRound(duration, scheduler), log));
        }
    }

    public void stop() {
        if (!started.compareAndSet(true, false)) {
            return;
        }
        log.info("Stopping BoundedEpidemicGossip[{}] on: {}", context.getId(), member.getId());
        // Synchronize scheduler access to prevent race with concurrent start()
        synchronized (this) {
            ScheduledExecutorService toShutdown = scheduler;
            scheduler = null;
            if (toShutdown != null) {
                toShutdown.shutdown();
                try {
                    if (!toShutdown.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                        toShutdown.shutdownNow();
                    }
                } catch (InterruptedException e) {
                    toShutdown.shutdownNow();
                    Thread.currentThread().interrupt();
                }
            }
        }
        // one that hands messages to a handler may be the caller, so this does not wait for ever
        var alone = false;
        try {
            alone = receiving.writeLock().tryLock(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            buffer.clear();
            pushed.clear();
        } finally {
            if (alone) {
                receiving.writeLock().unlock();
            }
        }
        comm.deregister(context.getId());
    }

    private void deliver(List<Msg> newMsgs) {
        if (newMsgs.isEmpty()) {
            return;
        }
        log.trace("delivering: {} on: {}", newMsgs.size(), member.getId());
        channelHandlers.forEach((id, handler) -> {
            // Circuit breaker: skip disabled handlers (Delos-4oww)
            if (disabledHandlers.contains(id)) {
                return;
            }
            try {
                handler.message(context.getId(), newMsgs);
                // Reset failure count on success
                var failures = handlerFailures.get(id);
                if (failures != null) {
                    failures.set(0);
                }
            } catch (Throwable e) {
                log.warn("Error in message handler on: {}", member.getId(), e);
                // Track consecutive failures
                var failures = handlerFailures.computeIfAbsent(id, _ -> new AtomicInteger(0));
                if (failures.incrementAndGet() >= CIRCUIT_BREAKER_THRESHOLD) {
                    disabledHandlers.add(id);
                    log.error("Circuit breaker tripped: disabling handler after {} consecutive failures on: {}",
                              CIRCUIT_BREAKER_THRESHOLD, member.getId());
                }
            }
        });
    }

    private Reconcile gossipRound(Gossip link, int ring) {
        if (!started.get()) {
            return null;
        }
        log.trace("beg gossiping[{}:{}] with: {} ring: {} on: {}", context.getId(), buffer.round(),
                  link.getMember().getId(), ring, member.getId());
        try {
            var request = MessageBff.newBuilder().setRing(ring).setDigests(buffer.forReconcilliation().toBff());
            var position = reached.get();
            if (position != null) {
                request.setReached(position);
            }
            return link.gossip(request.build());
        } catch (StatusRuntimeException sre) {
            log.trace("beg gossiping[{}:{}] failed: {} with: {} ring: {} on: {}", context.getId(), buffer.round(),
                      sre.getStatus(), link.getMember().getId(), ring, member.getId());
            return null;
        } catch (Throwable e) {
            log.trace("beg gossiping[{}:{}] failed with: {} ring: {} on: {}", context.getId(), buffer.round(),
                      link.getMember().getId(), ring, member.getId(), e);
            return null;
        }
    }

    /** @return without those that this member is past. One that passes on a message at once does not know who is */
    private List<AgedMessage> needed(List<AgedMessage> messages) {
        var upTo = reached.get();
        if (upTo == null || adapter.position() == null) {
            return messages;
        }
        return messages.stream().filter(m -> {
            try {
                var position = adapter.position().apply(m.getContent());
                return position == null || Long.compareUnsigned(position, upTo) > 0;
            } catch (RuntimeException e) {
                return true; // the buffer finds out that it cannot be read
            }
        }).toList();
    }

    private void handle(Reconcile gossip, Gossip link, int ring, long startNanos) {
        try {
            receiving.readLock().lock();
            try {
                if (!started.get()) {
                    return;
                }
                buffer.receive(needed(gossip.getUpdatesList()), link.getMember().getId());
            } finally {
                receiving.readLock().unlock();
            }
            var biff = gossip.getDigests();
            if (!Biff.getDefaultInstance().equals(biff)) {
                link.update(ReconcileContext.newBuilder()
                                            .setRing(ring)
                                            .addAllUpdates(
                                            buffer.reconcile(BloomFilter.from(biff), link.getMember().getId(),
                                                             gossip.hasReached() ? gossip.getReached() : null))
                                            .build());
            }
        } finally {
            if (metrics != null && startNanos > 0) {
                metrics.recordGossipRoundDuration(System.nanoTime() - startNanos);
            }
        }
    }

    private void close(Gossip link) {
        try {
            link.close();
        } catch (IOException e) {
            log.debug("Error closing link to: {} on: {}", link.getMember().getId(), member.getId(), e);
        }
    }

    /**
     * Gossip with the member on the ring, unless the last exchange with it there is still under way
     *
     * @return complete when the exchange has ended in whatever way
     */
    private CompletableFuture<Void> exchange(Member with, int ring) {
        var exchange = new Exchange(with.getId(), ring);
        var ended = new CompletableFuture<Void>();
        var last = underWay.putIfAbsent(exchange, ended);
        if (last != null) {
            return last;
        }
        var began = System.nanoTime();
        Thread.ofVirtual().start(Utils.wrapped(() -> {
            var succeeded = false;
            try {
                succeeded = gossipWith(with, ring);
            } finally {
                (succeeded ? successfulGossips : failedGossips).incrementAndGet();
                if (succeeded) {
                    lastSuccessfulRound.accumulateAndGet(buffer.round(), Math::max);
                    if (System.nanoTime() - began <= patience) {
                        late.computeIfPresent(exchange, (_, l) -> l.inTime());
                    }
                }
                underWay.remove(exchange);
                ended.complete(null);
            }
        }, log));
        return ended;
    }

    /**
     * Pass on a message that has come up at once, to a few of the members that this one gossips with. Most of the others
     * then have it within a few steps, and need not wait for a round. Those that are left out get it in the rounds. Only
     * the first message at a position is passed on this way, and none that this member no longer needs itself: whoever
     * sends old ones again is not to have them sent all around.
     */
    private void push(MessageBuffer.State state) {
        var position = state.position().get();
        if (position == null || !started.get()) {
            return;
        }
        var upTo = reached.get();
        if (upTo != null && Long.compareUnsigned(position, upTo) <= 0 || !pushed.add(position)) {
            return;
        }
        while (pushed.size() > PUSHED_BEFORE) {
            pushed.pollFirst();
        }
        var has = suppliedWith(state);
        var successors = context.successors(member.getId(), _ -> true, member);
        Collections.shuffle(successors);
        var chosen = new HashSet<Digest>();
        for (var successor : successors) {
            var with = successor.m();
            if (chosen.size() == PUSHED_TO) {
                return;
            }
            if (with != null && !with.equals(member) && !has.test(with.getId()) && chosen.add(with.getId())) {
                pushTo(with, successor.ring(), state);
            }
        }
    }

    /** @return whether a member has the message. If that cannot be told, all are passed it: no copy of it is tried again */
    private Predicate<Digest> suppliedWith(MessageBuffer.State state) {
        try {
            return supplied.apply(state.msg().getContent());
        } catch (RuntimeException e) {
            log.warn("Cannot tell who has message: {} on: {}", state.hash(), member.getId(), e);
            return _ -> false;
        }
    }

    private void pushTo(Member with, int ring, MessageBuffer.State state) {
        var idle = new AtomicBoolean();
        pushing.compute(with.getId(), (_, waiting) -> {
            if (waiting == null) {
                idle.set(true);
                waiting = new ArrayList<>();
            }
            if (waiting.size() < PUSHED_WAITING) {
                waiting.add(state);
            }
            return waiting;
        });
        if (!idle.get()) {
            return;
        }
        Thread.ofVirtual().start(Utils.wrapped(() -> {
            for (var next = nextFor(with); !next.isEmpty(); next = nextFor(with)) {
                if (next.stream().mapToLong(MessageBuffer.State::size).sum() > PUSHED_BYTES) {
                    var underWay = this.underWay.get(new Exchange(with.getId(), ring));
                    if (underWay != null) {
                        underWay.join(); // it may have compared the messages before these came up
                    }
                    exchange(with, ring).join();
                } else {
                    send(next.stream().map(MessageBuffer.State::buildWithCurrentAge).toList(), with, ring);
                }
            }
        }, log));
    }

    /** @return what waits for the member. If that is nothing, the next message to it finds none under way */
    private List<MessageBuffer.State> nextFor(Member with) {
        var next = new ArrayList<MessageBuffer.State>();
        pushing.computeIfPresent(with.getId(), (_, waiting) -> {
            next.addAll(waiting);
            waiting.clear();
            return next.isEmpty() ? null : waiting;
        });
        return next;
    }

    private void send(List<AgedMessage> messages, Member to, int ring) {
        Gossip link = null;
        try {
            link = comm.connect(to);
            if (link != null && started.get()) {
                link.update(ReconcileContext.newBuilder().setRing(ring).addAllUpdates(messages).build());
            }
        } catch (Throwable t) {
            log.debug("Cannot pass on messages to: {} on: {}", to.getId(), member.getId(), t);
        } finally {
            if (link != null) {
                close(link);
            }
        }
    }

    private boolean gossipWith(Member with, int ring) {
        long startNanos = metrics != null ? System.nanoTime() : 0;
        Gossip link = null;
        Reconcile reconcile = null;
        try {
            link = comm.connect(with);
            reconcile = link == null ? null : gossipRound(link, ring);
        } catch (Throwable t) {
            log.debug("Cannot gossip with: {} on: {}", with.getId(), member.getId(), t);
        }
        try {
            // one that refuses the exchange answers without its digests
            exchanged(with, reconcile != null && reconcile.hasDigests());
            if (reconcile == null) {
                return false;
            }
            if (started.get()) {
                handle(reconcile, link, ring, startNanos);
            }
            return true;
        } catch (Throwable t) {
            log.debug("Failed to handle the answer of: {} on: {}", with.getId(), member.getId(), t);
            return false;
        } finally {
            if (link != null) {
                close(link);
            }
        }
    }

    /**
     * Wait until half of the members have ended their exchanges, and then for the others: {@link #FOR_THE_SLOWER} in all,
     * or twice what the half took if that is more. Messages age by rounds, so a round has to stand for progress: over a
     * slow network it takes longer. One that takes too long is late, and is waited for again once it has answered in
     * time, the more often the more often it was late. While it is late the rounds run ahead of it, and messages may be
     * gone before it has asked for them. This goes for each ring apart, as one that answers on a ring can still be
     * silent on another. But one that is late on the only ring it was asked on counts as late on its others too, until it
     * answers there, or each of them could hold up a round of its own.
     *
     * @param exchanges those under way
     * @param following all that there could be, on each ring on which a member follows
     */
    private void await(Map<Exchange, CompletableFuture<Void>> exchanges, Set<Exchange> following) {
        var began = System.nanoTime();
        var byMember = new HashMap<Digest, CompletableFuture<Void>>();
        exchanges.forEach((e, ended) -> byMember.merge(e.with(), ended, (a, b) -> CompletableFuture.allOf(a, b)));
        var half = new CountDownLatch((byMember.size() + 1) / 2);
        byMember.values().forEach(e -> e.thenRun(half::countDown));
        try {
            half.await();
            var limit = Math.max(FOR_THE_SLOWER.toNanos(), 2 * (System.nanoTime() - began));
            patience = limit;
            var expected = exchanges.keySet().stream().filter(e -> !late.getOrDefault(e, Late.NEVER).isLate()).toList();
            var others = new CountDownLatch(expected.size());
            expected.forEach(e -> exchanges.get(e).thenRun(others::countDown));
            if (!others.await(limit - (System.nanoTime() - began), TimeUnit.NANOSECONDS)) {
                expected.stream()
                        .filter(e -> !exchanges.get(e).isDone())
                        .forEach(e -> {
                            late.merge(e, Late.NEVER.again(), (l, _) -> l.again());
                            following.stream()
                                     .filter(f -> f.with().equals(e.with()) && !exchanges.containsKey(f))
                                     .forEach(f -> late.putIfAbsent(f, Late.NEVER.again()));
                        });
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void oneRound(Duration duration, ScheduledExecutorService scheduler) {
        if (!started.get()) {
            return;
        }
        try {
            var successors = context.successors(member.getId(), m -> true, member);
            Collections.shuffle(successors);
            // One that does not answer holds up neither the others nor what they sent
            var exchanges = new HashMap<Exchange, CompletableFuture<Void>>();
            // One exchange brings all there is, so a member that follows on several rings has it on one of them, another
            // each time. One that was late has it on all, so that each ring shows whether it answers there
            var wereLate = late.keySet().stream().map(Exchange::with).collect(Collectors.toSet());
            var following = new HashSet<Exchange>();
            var chosen = new HashSet<Digest>();
            for (var successor : successors) {
                if (successor.m() != null) {
                    var with = successor.m().getId();
                    var exchange = new Exchange(with, successor.ring());
                    following.add(exchange);
                    if (chosen.add(with) || wereLate.contains(with)) {
                        exchanges.put(exchange, exchange(successor.m(), successor.ring()));
                    }
                }
            }
            late.keySet().retainAll(following);
            await(exchanges, following);
            contacts.values().removeIf(round -> round < buffer.round() - RECENT_ROUNDS);

            // Single delay after parallel gossips
            try {
                Thread.sleep(duration.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } finally {
            // Tick once per round regardless of gossip success (Delos-tofw)
            if (started.get()) {
                buffer.tick();
                try {
                    whileStarted(buffer::judgeAgain); // what came in while the adapter was learning
                } catch (Throwable t) {
                    log.error("Error judging messages again on: {}", member.getId(), t);
                }
                int gossipRound = buffer.round();
                roundListeners.values().forEach(l -> {
                    try {
                        l.accept(gossipRound);
                    } catch (StatusRuntimeException e) {
                        log.error("error: {} sending round() to listener on: {}", e.getStatus(), member.getId(), e);
                    } catch (Throwable e) {
                        log.error("error sending round() to listener on: {}", member.getId(), e);
                    }
                });
            }
            schedule(duration, scheduler);
        }
    }

    private void schedule(final Duration duration, ScheduledExecutorService scheduler) {
        if (!started.get()) {
            return;
        }
        try {
            // Use scheduler instead of creating new virtual thread (Delos-4ww4)
            scheduler.schedule(
                Utils.wrapped(() -> oneRound(duration, scheduler), log),
                duration.toNanos(),
                TimeUnit.NANOSECONDS
            );
        } catch (RejectedExecutionException e) {
            // Scheduler shut down, ignore
        }
    }

    /**
     * How often an exchange took longer than a round waits, and how many have to end in time before it is waited for
     * again: twice as many each time, or one that answers now and then could make every second round a long one. One of the
     * times is forgotten after as many answers in time as can be owed at most.
     */
    record Late(int times, int owed) {
        static final Late NEVER = new Late(0, 0);
        private static final int MOST  = 10;
        private static final int LIMIT = 1 << MOST - 1;

        Late again() {
            var next = Math.min(times + 1, MOST);
            return new Late(next, 1 << next - 1);
        }

        Late inTime() {
            return owed > -LIMIT ? new Late(times, owed - 1) : new Late(Math.max(0, times - 1), 0);
        }

        boolean isLate() {
            return owed > 0;
        }
    }

    private record Exchange(Digest with, int ring) {
    }

    @FunctionalInterface
    public interface MessageHandler {
        void message(Digest context, List<Msg> messages);
    }

    /** What an adapter makes of a message */
    public enum Verdict {
        /** Delivered and passed on */
        GENUINE,
        /** Dropped */
        FALSE,
        /**
         * It cannot tell yet. The message is delivered, as it may be needed, and not passed on. It is judged again later,
         * and is delivered once more if it turns out to be genuine: the handler may not have kept it the first time.
         */
        UNKNOWN;

        public static Function<ByteString, Verdict> of(Predicate<ByteString> verifier) {
            return content -> verifier.test(content) ? GENUINE : FALSE;
        }
    }

    /**
     * @param verifier     whether a message is genuine
     * @param formerHasher how builds before the present one hash a message, or null if they do it as {@code hasher} does.
     *                     Members of either build then know which messages the other has, and do not send them again. It
     *                     returns null for a message that such a build cannot hash
     * @param position     where a message stands in the order of the messages, as an unsigned number, or null if they have
     *                     none. A member that has got so far is not sent the message. It returns null for a message that is
     *                     sent in any case
     */
    public record MessageAdapter(Function<ByteString, Verdict> verifier, Function<ByteString, Digest> hasher,
                                 Function<ByteString, List<Digest>> source,
                                 BiFunction<SigningMember, ByteString, ByteString> wrapper,
                                 Function<AgedMessageOrBuilder, ByteString> extractor,
                                 Function<ByteString, Digest> formerHasher, Function<ByteString, Long> position) {
        public MessageAdapter(Predicate<ByteString> verifier, Function<ByteString, Digest> hasher,
                              Function<ByteString, List<Digest>> source,
                              BiFunction<SigningMember, ByteString, ByteString> wrapper,
                              Function<AgedMessageOrBuilder, ByteString> extractor) {
            this(verifier, hasher, source, wrapper, extractor, null);
        }

        public MessageAdapter(Predicate<ByteString> verifier, Function<ByteString, Digest> hasher,
                              Function<ByteString, List<Digest>> source,
                              BiFunction<SigningMember, ByteString, ByteString> wrapper,
                              Function<AgedMessageOrBuilder, ByteString> extractor,
                              Function<ByteString, Digest> formerHasher) {
            this(Verdict.of(verifier), hasher, source, wrapper, extractor, formerHasher, null);
        }
    }

    public record Msg(List<Digest> source, ByteString content, Digest hash) {
    }

    public record Parameters(int bufferSize, int maxMessages, DigestAlgorithm digestAlgorithm,
                             double falsePositiveRate, int maxMessageSize, long maxBufferBytes,
                             OptionalInt maxAgeOverride) {
        /**
         * Default maximum message size: 10 MB
         */
        public static final int DEFAULT_MAX_MESSAGE_SIZE = 10 * 1024 * 1024;

        /**
         * Default for the most bytes of messages in the buffer: 128 MB
         */
        public static final long DEFAULT_MAX_BUFFER_BYTES = 128L * 1024 * 1024;

        /**
         * Get the effective maxAge, using override if set, otherwise default to context TTL + 1
         */
        public int getMaxAge(Context<?> context) {
            return maxAgeOverride.orElse(context.timeToLive() + 1);
        }

        public static Parameters.Builder newBuilder() {
            return new Builder();
        }

        public static class Builder implements Cloneable {
            private int             bufferSize        = 1500;
            private DigestAlgorithm digestAlgorithm   = DigestAlgorithm.DEFAULT;
            private double          falsePositiveRate = 0.0000125;
            private int             maxMessages       = 500;
            private int             maxMessageSize    = DEFAULT_MAX_MESSAGE_SIZE;
            private long            maxBufferBytes    = DEFAULT_MAX_BUFFER_BYTES;
            private OptionalInt     maxAgeOverride    = OptionalInt.empty();

            public Parameters build() {
                // Validate all parameters (Delos-zpgo)
                if (bufferSize <= 0) {
                    throw new IllegalArgumentException("bufferSize must be positive: " + bufferSize);
                }
                if (maxMessages <= 0) {
                    throw new IllegalArgumentException("maxMessages must be positive: " + maxMessages);
                }
                if (maxMessages > bufferSize) {
                    throw new IllegalArgumentException(
                        "maxMessages (" + maxMessages + ") cannot exceed bufferSize (" + bufferSize + ")");
                }
                if (falsePositiveRate <= 0 || falsePositiveRate >= 1) {
                    throw new IllegalArgumentException(
                        "falsePositiveRate must be in (0, 1): " + falsePositiveRate);
                }
                if (maxMessageSize <= 0) {
                    throw new IllegalArgumentException("maxMessageSize must be positive: " + maxMessageSize);
                }
                if (maxBufferBytes < maxMessageSize) {
                    throw new IllegalArgumentException(
                        "maxBufferBytes (" + maxBufferBytes + ") must hold a message of maxMessageSize (" + maxMessageSize
                        + ")");
                }
                if (digestAlgorithm == null) {
                    throw new IllegalArgumentException("digestAlgorithm cannot be null");
                }
                maxAgeOverride.ifPresent(age -> {
                    if (age <= 0) {
                        throw new IllegalArgumentException("maxAgeOverride must be positive: " + age);
                    }
                });
                return new Parameters(bufferSize, maxMessages, digestAlgorithm, falsePositiveRate,
                                      maxMessageSize, maxBufferBytes, maxAgeOverride);
            }

            @Override
            public Builder clone() {
                try {
                    return (Builder) super.clone();
                } catch (CloneNotSupportedException e) {
                    throw new IllegalStateException();
                }
            }

            public int getBufferSize() {
                return bufferSize;
            }

            public Parameters.Builder setBufferSize(int bufferSize) {
                this.bufferSize = bufferSize;
                return this;
            }

            public DigestAlgorithm getDigestAlgorithm() {
                return digestAlgorithm;
            }

            public Parameters.Builder setDigestAlgorithm(DigestAlgorithm digestAlgorithm) {
                this.digestAlgorithm = digestAlgorithm;
                return this;
            }

            public double getFalsePositiveRate() {
                return falsePositiveRate;
            }

            public Builder setFalsePositiveRate(double falsePositiveRate) {
                this.falsePositiveRate = falsePositiveRate;
                return this;
            }

            public int getMaxMessages() {
                return maxMessages;
            }

            public Builder setMaxMessages(int maxMessages) {
                this.maxMessages = maxMessages;
                return this;
            }

            public int getMaxMessageSize() {
                return maxMessageSize;
            }

            public Builder setMaxMessageSize(int maxMessageSize) {
                this.maxMessageSize = maxMessageSize;
                return this;
            }

            public long getMaxBufferBytes() {
                return maxBufferBytes;
            }

            /** The most bytes of messages to keep. Beyond that, the member that brought the most gives way first */
            public Builder setMaxBufferBytes(long maxBufferBytes) {
                this.maxBufferBytes = maxBufferBytes;
                return this;
            }

            public OptionalInt getMaxAgeOverride() {
                return maxAgeOverride;
            }

            /**
             * Set a custom maxAge override instead of deriving from context TTL.
             * Useful for tuning retention independently of cluster size.
             */
            public Builder setMaxAgeOverride(int maxAge) {
                this.maxAgeOverride = OptionalInt.of(maxAge);
                return this;
            }

            /**
             * Clear any maxAge override, reverting to context.timeToLive() + 1
             */
            public Builder clearMaxAgeOverride() {
                this.maxAgeOverride = OptionalInt.empty();
                return this;
            }
        }

    }

    public class Service implements Router.ServiceRouting {

        public Reconcile gossip(MessageBff request, Digest from) {
            if (!validatePredecessor(request.getRing(), from, "gossip")) {
                return Reconcile.getDefaultInstance();
            }
            var predecessor = context.getMember(from);
            if (predecessor != null) {
                exchanged(predecessor, true);
            }
            var reply = Reconcile.newBuilder()
                                 .addAllUpdates(buffer.reconcile(BloomFilter.from(request.getDigests()), from,
                                                                 request.hasReached() ? request.getReached() : null))
                                 .setDigests(buffer.forReconcilliation().toBff());
            var position = reached.get();
            if (position != null) {
                reply.setReached(position);
            }
            return reply.build();
        }

        public void update(ReconcileContext reconcile, Digest from) {
            if (!validatePredecessor(reconcile.getRing(), from, "update")) {
                return;
            }
            receiving.readLock().lock();
            try {
                if (started.get()) {
                    buffer.receive(needed(reconcile.getUpdatesList()), from);
                }
            } finally {
                receiving.readLock().unlock();
            }
        }

        /**
         * Validate that the sender is our predecessor on the specified ring (Delos-c2w5)
         */
        private boolean validatePredecessor(int ring, Digest from, String operation) {
            if (!context.validRing(ring)) {
                // Members that do not know of each other's last view may have another number of rings
                log.debug("Invalid inbound {} on {}:{} from: {} no such ring: {}", operation, context.getId(),
                          member.getId(), from, ring);
                return false;
            }
            Member predecessor = context.predecessor(ring, member);
            if (predecessor == null || !from.equals(predecessor.getId())) {
                log.debug("Invalid inbound {} on {}:{} from: {} on ring: {} - not predecessor: {}",
                          operation, context.getId(), member.getId(), from, ring,
                          predecessor == null ? "<null>" : predecessor.getId());
                return false;
            }
            return true;
        }
    }
}
