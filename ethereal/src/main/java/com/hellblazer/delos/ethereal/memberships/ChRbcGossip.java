/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal.memberships;

import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.archipelago.server.FernetServerInterceptor;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.ethereal.Processor;
import com.hellblazer.delos.ethereal.memberships.comm.EtherealMetrics;
import com.hellblazer.delos.ethereal.memberships.comm.Gossiper;
import com.hellblazer.delos.ethereal.memberships.comm.GossiperClient;
import com.hellblazer.delos.ethereal.memberships.comm.GossiperServer;
import com.hellblazer.delos.ethereal.memberships.comm.GossiperService;
import com.hellblazer.delos.ethereal.proto.ContextUpdate;
import com.hellblazer.delos.ethereal.proto.EpochAnswer;
import com.hellblazer.delos.ethereal.proto.EpochAsked;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.utils.Utils;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static com.hellblazer.delos.ethereal.memberships.comm.GossiperClient.getCreate;

/**
 * Handles the gossip propagation of proposals, the commits and preVotes from this node, and the notification of the
 * Adder of such events from other nodes.
 *
 * @author hal.hildebrand
 */
public class ChRbcGossip {
    private static final Logger   log      = LoggerFactory.getLogger(ChRbcGossip.class);
    // how long a member goes on asking for what it lost before it lets the partner gossip again
    private static final long     ASKING   = TimeUnit.MILLISECONDS.toNanos(200);
    // how many units a member that is behind outputs before it begins again to ask all that are ahead. It is what an exchange
    // brings of one creator, as the others can lack the units of a single one
    private static final int      PROGRESS = 3;
    // how long after it asked one does it ask that again, each time without having output so many
    private static final long[]   PAUSES   = LongStream.of(5, 15, 45).map(TimeUnit.MILLISECONDS::toNanos).toArray();
    private static final Asked    NEVER    = new Asked(0, 0);
    // the first round, each after it takes twice as long until that is the interval
    private static final Duration FIRST_ROUND = Duration.ofMillis(20);

    private final    CommonCommunications<Gossiper, GossiperService> comm;
    private final    Set<Digest>                                     busy     = ConcurrentHashMap.newKeySet(); // those whose turn has not ended
    private final    Digest                                          id;
    private final    SigningMember                                   member;
    private final    EtherealMetrics                                 metrics;
    private final    Processor                                       processor;
    private final    Set<Digest>                                     committee; // without this member
    private final    List<Member>                                    others;
    private final    AtomicBoolean                                   started  = new AtomicBoolean();
    private final    Allowance                                       allowance = new Allowance(System::nanoTime);
    private final    Push                                            push;
    private final    Terminal                                        terminal = new Terminal();
    private final    ScheduledExecutorService                        scheduler;
    private final    int                                             retryLimit;
    private final    long                                            baseBackoffMs;
    private final    long                                            maxBackoffMs;
    private final    IntSupplier                                     pendingUnitsSupplier;
    private final    Duration                                        minGossipInterval;
    private final    Duration                                        maxGossipInterval;
    private          Sleeper                                         sleeper  = Thread::sleep;
    private final    long                                            slowest; // round, in nanoseconds
    private final    AtomicBoolean                                   lacking  = new AtomicBoolean(true); // something, in this round
    private final    Set<Digest>                                     ahead    = ConcurrentHashMap.newKeySet(); // by their last answer
    private final    List<Member>                                    members; // the others, in an order of its own
    // those asked out of turn, how often and when, since the progress below. It guards the next three
    private final    Map<Digest, Asked>                              unanswered = new HashMap<>();
    private          int                                             asking; // how many threads do
    private          int                                             lastAsked; // of the members
    private          long                                            progress; // when this was last cleared
    private volatile long                                            round; // how long it takes, in nanoseconds
    private volatile ScheduledFuture<?>                              scheduled;
    private volatile int                                             asked; // how many of the others had their turn in this round
    private volatile int                                             rounds; // those begun

    /**
     * A failed peer is not retried in line; it has its turn again in the next round.
     */
    public ChRbcGossip(Digest id, SigningMember member, Collection<Member> membership, Processor processor,
                       Router communications, EtherealMetrics m, ScheduledExecutorService scheduler) {
        this(id, member, membership, processor, communications, m, scheduler, 0, 100L, 5000L, () -> 0,
             Duration.ofMillis(10), Duration.ofMillis(1000));
    }

    /**
     * Gossip with the retry settings of the supplied configuration
     */
    public ChRbcGossip(Digest id, SigningMember member, Collection<Member> membership, Processor processor,
                       Router communications, EtherealMetrics m, ScheduledExecutorService scheduler, Config config) {
        this(id, member, membership, processor, communications, m, scheduler, config.gossipRetryLimit(),
             config.gossipBaseBackoffMs(), config.gossipMaxBackoffMs(), () -> 0, Duration.ofMillis(10),
             Duration.ofMillis(1000), Duration.ofMillis(config.gossipCallTimeoutMs()),
             Duration.ofMillis(config.slowestGossipMs()));
    }

    public ChRbcGossip(Digest id, SigningMember member, Collection<Member> membership, Processor processor,
                       Router communications, EtherealMetrics m, ScheduledExecutorService scheduler,
                       int retryLimit, long baseBackoffMs, long maxBackoffMs) {
        this(id, member, membership, processor, communications, m, scheduler, retryLimit, baseBackoffMs, maxBackoffMs,
             () -> 0, Duration.ofMillis(10), Duration.ofMillis(1000));
    }

    public ChRbcGossip(Digest id, SigningMember member, Collection<Member> membership, Processor processor,
                       Router communications, EtherealMetrics m, ScheduledExecutorService scheduler,
                       int retryLimit, long baseBackoffMs, long maxBackoffMs, IntSupplier pendingUnitsSupplier,
                       Duration minGossipInterval, Duration maxGossipInterval) {
        this(id, member, membership, processor, communications, m, scheduler, retryLimit, baseBackoffMs, maxBackoffMs,
             pendingUnitsSupplier, minGossipInterval, maxGossipInterval, GossiperClient.DEFAULT_TIMEOUT, Duration.ZERO);
    }

    private ChRbcGossip(Digest id, SigningMember member, Collection<Member> membership, Processor processor,
                        Router communications, EtherealMetrics m, ScheduledExecutorService scheduler, int retryLimit,
                        long baseBackoffMs, long maxBackoffMs, IntSupplier pendingUnitsSupplier,
                        Duration minGossipInterval, Duration maxGossipInterval, Duration callTimeout,
                        Duration slowest) {
        this.slowest = slowest.toNanos();
        this.processor = processor;
        this.member = member;
        this.metrics = m;
        this.id = id;
        this.scheduler = scheduler;
        this.retryLimit = retryLimit;
        this.baseBackoffMs = baseBackoffMs;
        this.maxBackoffMs = maxBackoffMs;
        this.pendingUnitsSupplier = pendingUnitsSupplier;
        this.minGossipInterval = minGossipInterval;
        this.maxGossipInterval = maxGossipInterval;
        comm = communications.create(member, id, terminal, getClass().getCanonicalName(),
                                     r -> new GossiperServer(communications.getClientIdentityProvider(), metrics, r),
                                     getCreate(metrics, callTimeout), Gossiper.getLocalLoopback(member));
        // A turn with itself brings nothing
        others = new ArrayList<>(membership.stream().filter(p -> !p.getId().equals(member.getId())).toList());
        final var shuffled = new ArrayList<>(others);
        Entropy.secureShuffle(shuffled);
        members = List.copyOf(shuffled);
        committee = others.stream().map(Member::getId).collect(Collectors.toUnmodifiableSet());
        push = new Push(id, member.getId(), others, this::send, processor::sync, this::lacking,
                        scheduler);
        // Before consensus starts, as the first unit is made then
        processor.whenNews(push::tell);
        processor.whenLacking(this::lacking);
    }

    /**
     * Start the receiver's gossip. While it finds nothing that is lacking here or there, each round takes twice as long as the
     * one before, up to {@link Config#slowestGossipMs}. Once it does, the rest of that round and the next go as fast as the given
     * duration.
     * <p>
     * The members do not start at the same moment, and what one sends at once to another that has not started is lost. The first
     * rounds are therefore short, so that it gets there soon, however long a round is later: 20 ms for the first, and at most
     * twice as long for each one after it.
     *
     * @param duration of a round while something is lacking, in which this member gossips once with each of the others
     */
    public void start(Duration duration) {
        start(duration, null);
    }

    /**
     * Start the receiver's gossip
     */
    public void start(Duration duration, Predicate<FernetServerInterceptor.HashedToken> validator) {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        var initialDelay = Entropy.nextBitsStreamLong(Math.max(1, roundOf(0, duration).toMillis()));
        log.trace("Starting GossipService[{}] on: {}", id, member.getId());
        comm.register(id, terminal, validator);
        try {
            scheduler.schedule(() -> Threads.start(scheduler, Utils.wrapped(() -> {
                try {
                    gossip(duration, scheduler);
                } catch (Throwable e) {
                    log.error("Error in gossip on: {}", member.getId(), e);
                }
            }, log)), initialDelay, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            log.trace("Rejected scheduling gossip on: {}", member.getId());
        } catch (Throwable e) {
            log.error("Error in gossip on: {}", member.getId(), e);
        }
    }

    /**
     * Stop the receiver's gossip
     */
    public void stop() {
        if (!started.compareAndSet(true, false)) {
            return;
        }
        log.trace("Stopping GossipService [{}] for {}", id, member.getId());
        push.stop();
        comm.deregister(id);
        final var current = scheduled;
        scheduled = null;
        if (current != null) {
            current.cancel(true);
        }
    }

    /** @return how long the round takes that comes after this many others, if one takes the interval later */
    static Duration roundOf(int before, Duration interval) {
        var quick = FIRST_ROUND.multipliedBy(1L << Math.min(before, 20));
        return quick.compareTo(interval) < 0 ? quick : interval;
    }

    /**
     * Calculate adaptive gossip interval based on pending unit count.
     * <p>
     * Uses AIMD-style adaptation:
     * - Pending count = 0: Use base interval (feature not configured, fallback to original behavior)
     * - High backlog (>100 units): Fast gossip (min interval)
     * - Low backlog (<10 units): Slow gossip (max interval)
     * - Medium backlog: Linear interpolation between min and max
     *
     * @param baseInterval The base gossip interval (used as fallback when feature not configured)
     * @return Adaptive interval, or baseInterval when pendingUnitsSupplier returns 0
     */
    private Duration calculateAdaptiveInterval(Duration baseInterval) {
        var pendingCount = pendingUnitsSupplier.getAsInt();

        // CRITICAL: When pendingCount is 0, the feature is likely not configured
        // (default supplier returns () -> 0). Fall back to original fixed interval behavior
        // to maintain backward compatibility and avoid 50x slowdown.
        if (pendingCount == 0) {
            return baseInterval;
        }

        // Thresholds for adaptation
        final int HIGH_THRESHOLD = 100;
        final int LOW_THRESHOLD = 10;

        Duration adaptiveInterval;

        if (pendingCount >= HIGH_THRESHOLD) {
            // High backlog: use minimum interval (fastest gossip)
            adaptiveInterval = minGossipInterval;
        } else if (pendingCount <= LOW_THRESHOLD) {
            // Low backlog: use maximum interval (slowest gossip)
            adaptiveInterval = maxGossipInterval;
        } else {
            // Medium backlog: linear interpolation between max and min
            // As pending increases from LOW to HIGH, interval decreases from max to min
            var ratio = (double) (pendingCount - LOW_THRESHOLD) / (HIGH_THRESHOLD - LOW_THRESHOLD);
            var minNanos = minGossipInterval.toNanos();
            var maxNanos = maxGossipInterval.toNanos();
            var interpolatedNanos = (long) (maxNanos - (ratio * (maxNanos - minNanos)));
            adaptiveInterval = Duration.ofNanos(interpolatedNanos);
        }

        // Ensure we stay within bounds (defensive programming)
        if (adaptiveInterval.compareTo(minGossipInterval) < 0) {
            adaptiveInterval = minGossipInterval;
        } else if (adaptiveInterval.compareTo(maxGossipInterval) > 0) {
            adaptiveInterval = maxGossipInterval;
        }

        return adaptiveInterval;
    }

    /**
     * Start the turn of the next member. Each of the others has one turn in a round, see {@link #roundOf}, and the
     * order of them is new in each round. The turns are spread evenly over the round, so that a turn can bring on what
     * those before it brought. No turn waits for the one before it, as a member can take the whole time that a call has,
     * and would hold up the consensus of all. One that has not answered yet is left out.
     */
    private void gossip(Duration interval, ScheduledExecutorService scheduler) {
        if (!started.get()) {
            return;
        }
        if (others.isEmpty()) {
            return;
        }
        final var shortest = calculateAdaptiveInterval(interval).toNanos();
        if (asked != 0 && lacking.get()) {
            round = shortest; // the rest of it. Each of the others still has its turn, and the next round is short too
        }
        if (asked == 0) {
            round = lacking.getAndSet(false) ? shortest : Math.max(shortest, Math.min(slowest, 2 * round));
            Entropy.secureShuffle(others);
            rounds++;
        }
        final var next = others.get(asked);
        asked = (asked + 1) % others.size();
        try {
            // before the turn, so that no failure of it ends the gossip
            scheduled = scheduler.schedule(
            () -> Threads.start(scheduler, Utils.wrapped(() -> gossip(interval, scheduler), log)),
            roundOf(rounds - 1, Duration.ofNanos(round)).toNanos() / others.size(), TimeUnit.NANOSECONDS);
            takeTurn(next);
        } catch (RejectedExecutionException e) {
            log.trace("Reject scheduling on: {}", member.getId());
        }
    }

    /** Something was lost, so gossip goes faster again. One that merely does not answer is not a reason */
    private void lacking() {
        lacking.set(true);
    }

    /** How long a round of gossip takes now */
    public Duration round() {
        return Duration.ofNanos(round);
    }

    /** @return false if the partner cannot be reached */
    private boolean send(Member partner, Update made) {
        try (var link = comm.connect(partner)) {
            if (link == null) {
                return false;
            }
            link.update(ContextUpdate.newBuilder().setUpdate(made).build());
            return true;
        } catch (StatusRuntimeException | IOException e) {
            log.debug("Telling[{}]: {} failed: {} on: {}", id, partner.getId(), e.getMessage(), member.getId());
            return false;
        }
    }

    private void takeTurn(Member partner) {
        if (!busy.add(partner.getId())) {
            log.trace("Not answered yet: {} on: {}", partner.getId(), member.getId());
            return;
        }
        final long start = System.nanoTime();
        Threads.start(scheduler, Utils.wrapped(() -> {
            try (var link = comm.connect(partner)) {
                if (exchange(partner, link)) {
                    askForLost(partner.getId(), link);
                }
            } catch (IOException e) {
                log.debug("Error closing", e);
            } finally {
                busy.remove(partner.getId());
                if (metrics != null) {
                    metrics.recordGossipRoundDuration(System.nanoTime() - start);
                }
            }
            catchUp();
        }, log));
    }

    /**
     * Go on with those that are ahead, without waiting for their next turns. One exchange brings only the next few units of
     * each creator, so with one in a turn it would take many rounds to get there, and the others may wait for it. That is so
     * for a member that was away, and then for the others: it makes a unit on each level it missed, faster than they take them.
     * <p>
     * They are asked one after the other, as it can take the votes of a quorum to output a unit, and one that has output it
     * long ago may have only its own left. If this member has not output {@link #PROGRESS} units since it asked one, it asks
     * that one again a little later, as others may be fetching the same and vote on it, and after {@link #PAUSES} leaves it at
     * the turns until it has. So one that only says it is ahead is asked less often than others send messages for these units.
     * <p>
     * One more than can be faulty are asked at a time, so that those cannot hold it up by being slow. More would mostly
     * bring the same.
     */
    void catchUp() {
        if (!started.get() || ahead.isEmpty()) {
            return;
        }
        synchronized (unanswered) {
            if (asking > members.size() / 3) {
                return;
            }
            asking++;
        }
        try {
            while (started.get()) {
                final var wait = askNext();
                if (wait < 0) {
                    return;
                }
                if (wait > 0) {
                    sleeper.sleep(Math.max(1, TimeUnit.NANOSECONDS.toMillis(wait)));
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (unanswered) {
                asking--;
            }
        }
    }

    /** @return 0 if one was asked, how long to wait until one can be, in nanoseconds, or -1 if there is none */
    private long askNext() {
        Member next = null;
        synchronized (unanswered) {
            final var reached = processor.progress();
            if (reached < progress || reached - progress >= PROGRESS) { // it falls when an epoch is dropped
                progress = reached;
                unanswered.clear();
            }
            final var now = System.nanoTime();
            var wait = Long.MAX_VALUE;
            for (int i = 0; i < members.size() && next == null; i++) {
                final var candidate = members.get((lastAsked + 1 + i) % members.size());
                final var so = unanswered.getOrDefault(candidate.getId(), NEVER);
                if (!ahead.contains(candidate.getId()) || so.times() > PAUSES.length || busy.contains(candidate.getId())) {
                    continue;
                }
                final var left = so.times() == 0 ? 0 : so.last() + PAUSES[so.times() - 1] - now;
                if (left > 0) {
                    wait = Math.min(wait, left);
                } else {
                    next = candidate;
                    lastAsked = (lastAsked + 1 + i) % members.size();
                    unanswered.put(candidate.getId(), new Asked(so.times() + 1, now));
                }
            }
            if (next == null) {
                return wait == Long.MAX_VALUE ? -1 : wait;
            }
        }
        exchange(next);
        return 0;
    }

    /** One exchange, out of turn */
    private void exchange(Member partner) {
        if (!busy.add(partner.getId())) {
            return;
        }
        try (var link = comm.connect(partner)) {
            exchange(partner, link);
        } catch (IOException e) {
            log.debug("Error closing", e);
        } finally {
            busy.remove(partner.getId());
        }
    }

    /** @return whether the partner answers */
    private boolean exchange(Member partner, Gossiper link) {
        final var update = link == null ? null : gossipRound(link);
        if (update == null) {
            ahead.remove(partner.getId());
            return false;
        }
        handle(Optional.of(update), link);
        if (processor.isAhead(update)) {
            ahead.add(partner.getId());
        } else {
            ahead.remove(partner.getId());
        }
        return true;
    }

    private static boolean hasContent(Update update) {
        return update.getMissingsList()
                     .stream()
                     .anyMatch(m -> m.getUnitsCount() + m.getPrevotesCount() + m.getCommitsCount() > 0);
    }

    /**
     * Ask the partner for what this member needs of the epochs it has lost, one request after the other for as long as
     * that brings something, but not so long that the partner is kept from gossip with this member
     */
    void askForLost(Digest partner, Gossiper link) {
        final var start = System.nanoTime();
        while (started.get() && System.nanoTime() - start < ASKING) {
            final var asked = processor.asks(partner);
            if (asked == null) {
                return;
            }
            EpochAnswer answer = null;
            try {
                answer = link.ordered(asked);
            } catch (StatusRuntimeException e) {
                log.debug("Asking[{}] for epoch: {} failed: {} with: {} on: {}", id, asked.getEpoch(), e.getMessage(),
                          partner, member.getId());
            } finally {
                processor.answered(partner, asked, answer);
            }
        }
    }

    // Test seam: the only way this class delays a retry
    void setSleeper(Sleeper sleeper) {
        this.sleeper = sleeper;
    }

    /**
     * Perform the first phase of the gossip. Send our partner the Have state of the receiver.
     * <p>
     * With a retry in line the partner is left out of the gossip loop for the whole backoff. By default there is none.
     */
    Update gossipRound(Gossiper link) {
        if (!started.get()) {
            return null;
        }
        log.trace("gossiping[{}] with {} on {}", id, link.getMember(), member.getId());

        // In line retry with exponential backoff, when configured
        for (int attempt = 0; attempt <= retryLimit; attempt++) {
            try {
                return link.gossip(processor.gossip(id));
            } catch (StatusRuntimeException e) {
                if (attempt < retryLimit) {
                    var backoffMs = calculateBackoff(attempt);
                    log.debug("gossiping[{}] failed (attempt {}/{}): {} with: {} on: {} - retrying in {}ms",
                             id, attempt + 1, retryLimit + 1, e.getMessage(), link.getMember().getId(),
                             member.getId(), backoffMs);
                    try {
                        sleeper.sleep(backoffMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        log.debug("gossiping[{}] retry interrupted with: {} on: {}", id,
                                 link.getMember().getId(), member.getId());
                        return null;
                    }
                } else {
                    log.debug("gossiping[{}] failed after {} attempts: {} with: {} on: {}", id, retryLimit + 1,
                             e.getMessage(), link.getMember().getId(), member.getId());
                    return null;
                }
            } catch (Throwable e) {
                if (attempt < retryLimit) {
                    var backoffMs = calculateBackoff(attempt);
                    log.warn("gossiping[{}] failed unexpectedly (attempt {}/{}): with: {} on: {} - retrying in {}ms",
                            id, attempt + 1, retryLimit + 1, link.getMember().getId(), member.getId(), backoffMs, e);
                    try {
                        sleeper.sleep(backoffMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        log.warn("gossiping[{}] retry interrupted with: {} on: {}", id,
                                link.getMember().getId(), member.getId());
                        return null;
                    }
                } else {
                    log.warn("gossiping[{}] failed after {} attempts: with: {} on: {}", id, retryLimit + 1,
                            link.getMember().getId(), member.getId(), e);
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * Calculate exponential backoff delay for retry attempt
     *
     * @param attempt The retry attempt number (0-based)
     * @return Backoff delay in milliseconds, capped at maxBackoffMs
     */
    private long calculateBackoff(int attempt) {
        var exponentialBackoff = baseBackoffMs * (1L << attempt);  // 2^attempt
        return Math.min(exponentialBackoff, maxBackoffMs);
    }

    /**
     * The second phase of the gossip. Handle the update from our gossip partner
     */
    private void handle(Optional<Update> result, Gossiper link) {
        if (!started.get()) {
            return;
        }
        if (link == null) {
            return;
        }
        if (result.isEmpty()) {
            return;
        }
        Update update = result.get();
        if (update.equals(Update.getDefaultInstance())) {
            return;
        }
        try {
            var u = processor.update(update, link.getMember().getId());
            if (!Update.getDefaultInstance().equals(u)) {
                log.trace("Gossip update with: {} on: {}", link.getMember().getId(), member.getId());
                link.update(ContextUpdate.newBuilder().setUpdate(u).build());
                if (hasContent(u)) {
                    lacking(); // there, and so perhaps at others
                }
            }
        } catch (StatusRuntimeException e) {
            log.debug("gossiping[{}] failed: {} with: {} with {} on: {}", id, e.getMessage(), member.getId(),
                      link.getMember().getId(), member.getId());
        } catch (Throwable e) {
            log.warn("gossiping[{}] failed: {} with: {} with {} on: {}", id, e.getMessage(), member.getId(),
                     link.getMember().getId(), member.getId(), e);
        }
    }

    private record Asked(int times, long last) {
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /**
     * The Service implementing the 3-phase gossip
     */
    private class Terminal implements GossiperService, Router.ServiceRouting {
        @Override
        public Update gossip(Gossip request, Digest from) {
            final var update = processor.gossip(request);
            log.trace("GossipService received from: {} missing: {} on: {}", from, update.getMissingCount(),
                      member.getId());
            return update;
        }

        @Override
        public EpochAnswer ordered(EpochAsked asked, Digest from) {
            if (!committee.contains(from)) {
                log.warn("Asked for epoch: {} by: {} which is not a member of: {} on: {}", asked.getEpoch(), from, id,
                         member.getId());
                return EpochAnswer.getDefaultInstance();
            }
            if (!allowance.begin(from)) {
                return EpochAnswer.newBuilder().setLater(true).build();
            }
            var size = 0;
            try {
                final var answer = processor.ordered(asked);
                size = answer.getSerializedSize();
                return answer;
            } finally {
                allowance.end(from, size);
            }
        }

        @Override
        public void update(ContextUpdate request, Digest from) {
            log.trace("gossip update with {} on: {}", from, member.getId());
            try {
                processor.updateFrom(request.getUpdate(), from);
            } catch (IllegalStateException e) {
                // CRITICAL (Delos-sxh3): Equivocation detected by Adder
                // Log and continue gracefully - do not disrupt RPC or gossip service
                log.warn("Equivocation detected during update from: {} on: {} - {}", from, member.getId(),
                         e.getMessage());
                if (log.isDebugEnabled()) {
                    log.debug("Equivocation stack trace from: {}", from, e);
                }
                // Continue gracefully - exception is logged but RPC completes normally
                // Byzantine detection is handled by Adder.addUnit() via blacklistStore
            }
        }
    }
}
