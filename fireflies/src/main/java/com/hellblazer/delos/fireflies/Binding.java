/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;
import com.google.common.collect.HashMultiset;
import com.google.common.collect.Multiset;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.HexBloom;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.proto.HexBloome;
import com.hellblazer.delos.fireflies.View.Node;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.View.Seed;
import com.hellblazer.delos.fireflies.View.Service;
import com.hellblazer.delos.fireflies.comm.entrance.Entrance;
import com.hellblazer.delos.fireflies.proto.*;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.ring.SliceIterator;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.utils.Utils;
import io.grpc.StatusRuntimeException;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;

/**
 * Embodiment of the client side join protocol
 *
 * @author hal.hildebrand
 */
class Binding {
    private final static Logger                                  log = LoggerFactory.getLogger(Binding.class);
    private final        CommonCommunications<Entrance, Service> approaches;
    private final        DynamicContext<Participant>             context;
    private final        DigestAlgorithm                         digestAlgo;
    private final        Duration                                duration;
    private final        FireflyMetrics                          metrics;
    private final        Node                                    node;
    private final        Parameters                              params;
    private final        List<Seed>                              seeds;
    /** Rounds with the same introductions. One of them may have left, or be lying, so ask the seeds for others */
    private static final int                                     ROUNDS_PER_SEEDING = 3;

    private final        View                                    view;
    private final        ScheduledExecutorService                scheduler;

    private final        AtomicInteger                            endedEarly = new AtomicInteger();
    private final        AtomicInteger                            reseedDepth = new AtomicInteger(0);
    // Over all the introductions this member has been given
    private final        AtomicInteger                            rounds      = new AtomicInteger(0);

    public Binding(View view, List<Seed> seeds, Duration duration, DynamicContext<Participant> context,
                   CommonCommunications<Entrance, Service> approaches, Node node, Parameters params,
                   FireflyMetrics metrics, DigestAlgorithm digestAlgo, ScheduledExecutorService scheduler) {
        this.scheduler = scheduler;
        assert node != null;
        this.view = view;
        this.duration = duration;
        this.seeds = new ArrayList<>(seeds);
        this.context = context;
        this.node = node;
        this.params = params;
        this.metrics = metrics;
        this.approaches = approaches;
        this.digestAlgo = digestAlgo;
    }

    void seeding() {
        if (seeds.isEmpty()) {// This node is the bootstrap seed
            bootstrap();
            return;
        }
        if (!view.isStarted()) {
            return;
        }
        Entropy.secureShuffle(seeds);
        log.info("Seeding view: {} context: {} with seeds: {} started on: {}", view.currentView(), this.context.getId(),
                 seeds.size(), node.getId());

        var redirect = new CompletableFuture<Redirect>();
        var startNanos = metrics != null ? System.nanoTime() : 0L;
        redirect.whenComplete(join(duration, startNanos));

        var bootstrappers = seeds.stream()
                                 .map(this::seedFor)
                                 .map(nw -> view.new Participant(nw))
                                 .filter(p -> !node.getId().equals(p.getId()))
                                 .collect(Collectors.toList());
        var seedlings = new SliceIterator<>("Seedlings", node, bootstrappers, approaches, scheduler);
        AtomicReference<Runnable> reseed = new AtomicReference<>();
        reseed.set(() -> {
            if (!view.isStarted()) {
                return;
            }
            final var registration = registration();
            seedlings.iterate((link) -> {
                log.debug("Requesting Seeding from: {} on: {}", link.getMember().getId(), node.getId());
                return link.seed(registration);
            }, (futureSailor, _, _, member) -> complete(redirect, futureSailor, member), () -> {
                if (!redirect.isDone()) {
                    after(params.retryDelay().toNanos(), reseed.get());
                }
            }, params.retryDelay());
        });
        reseed.get().run();
    }

    private void bootstrap() {
        log.info("Bootstrapping seed node view: {} context: {} on: {}", view.currentView(), this.context.getId(),
                 node.getId());
        var nw = node.getNote();

        view.bootstrap(nw, duration);
    }

    private boolean complete(CompletableFuture<Redirect> redirect, Optional<Redirect> futureSailor, Member m) {
        if (futureSailor.isEmpty()) {
            return true;
        }
        if (redirect.isDone()) {
            return false;
        }
        final var r = futureSailor.get();
        // Reject empty/default Redirects — these indicate the seed is not yet ready
        if (r.equals(Redirect.getDefaultInstance())) {
            log.debug("Skipping empty redirect from: {} on: {}", m.getId(), node.getId());
            return true;
        }
        // Before it is taken: the first taken is the one gone by, and the other seeds are not asked any more
        final Digest named;
        try {
            named = Digest.from(r.getView());
        } catch (RuntimeException | AssertionError e) {
            log.warn("Skipping redirect to no view from: {} on: {}", m.getId(), node.getId(), e);
            return true;
        }
        if (redirect.complete(r)) {
            log.info("Redirected to view: {} context: {} from: {} on: {}", named,
                     this.context.getId(), m.getId(), node.getId());
            return false;
        }
        return true;
    }

    void complete(Member member, Round round, ListenableFuture<Gateway> futureSailor) {
        if (!view.isStarted() || round.complete.isDone()) {
            return;
        }
        Gateway g = null;
        try {
            g = futureSailor.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            var cause = e.getCause();
            if (cause instanceof StatusRuntimeException sre) {
                log.warn("Error retrieving Gateway: {} from: {} on: {}", sre.getMessage(), member.getId(),
                         node.getId());
                // Check for OUT_OF_RANGE - stale observer information
                if (sre.getStatus().getCode() == io.grpc.Status.Code.OUT_OF_RANGE) {
                    log.info("OUT_OF_RANGE detected in complete(), incrementing abandon counter for view: {} from: {} on: {}",
                             round.view, member.getId(), node.getId());
                    // Increment abandon counter - reseed will trigger if >= majority of observers are stale
                    // This allows joins to succeed even when minority of observers have stale view info
                    round.abandon.incrementAndGet();
                    answered(round);
                    return;
                }
            } else {
                log.error("Error retrieving Gateway from: {} on: {}", member.getId(), node.getId(), cause);
            }
            answered(round);
            return;
        }

        if (g.equals(Gateway.getDefaultInstance())) {
            log.warn("Empty gateway returned from: {} on: {}", member.getId(), node.getId());
            answered(round);
            return;
        }
        if (g.getInitialSeedSetCount() == 0) {
            log.warn("No seeds in gateway returned from: {} on: {}", member.getId(), node.getId());
            answered(round);
            return;
        }

        if (g.getTrust().equals(BootstrapTrust.getDefaultInstance()) || g.getTrust()
                                                                         .getDiadem()
                                                                         .equals(HexBloome.getDefaultInstance())) {
            log.trace("Empty bootstrap trust in join returned from: {} on: {}", member.getId(), node.getId());
            answered(round);
            return;
        }

        if (!g.getTrust().hasLink()) {
            log.warn("No link of the view in gateway returned from: {} on: {}", member.getId(), node.getId());
            answered(round);
            return;
        }

        try {
            // Replies are handled each on a thread of its own
            synchronized (round) {
                tally(g, member, round);
            }
        } catch (RuntimeException e) {
            log.warn("Unusable gateway from: {} on: {}", member.getId(), node.getId(), e);
        }
        answered(round);
    }

    private void tally(Gateway g, Member member, Round round) {
        var offered = new Bootstrapping(g.getTrust());
        // Notes that cannot be read are refused here, as the notes of all that agree are used
        var successors = offered.successors.stream().map(sn -> new NoteWrapper(sn, digestAlgo)).toList();
        g.getInitialSeedSetList().forEach(sn -> new NoteWrapper(sn, digestAlgo));
        round.seeds.addAll(g.getInitialSeedSetList());
        round.trusts.elementSet()
                    .stream()
                    .filter(offered::equals)
                    .forEach(e -> e.successors.addAll(offered.successors));
        round.trusts.add(offered);
        if (!offered.chained.link().equals(round.view) && round.letIn.compareAndSet(false, true)) {
            round.onLetIn.accept(round);
        }
        round.logs.add(offered.diadem, g, successors);
        log.trace("Initial seed set count: {} view: {} from: {} on: {}", g.getInitialSeedSetCount(), round.view,
                  member.getId(), node.getId());
    }

    /**
     * One more of those that were asked has answered, or never will. The last one decides the round, whatever it said:
     * else one that is silent could keep this member out
     */
    private void answered(Round round) {
        synchronized (round) {
            var last = round.remaining.decrementAndGet() <= 0;
            if (round.complete.isDone()) {
                return;
            }
            var decided = false;
            try {
                decided = decide(round, last);
            } catch (RuntimeException e) {
                log.error("Cannot use the gateways of view: {} on: {}", round.view, node.getId(), e);
            }
            if (decided) {
                round.complete.complete(true);
            } else if (last) {
                round.complete.complete(false);
            } else {
                log.debug("Waiting for: {} more gateways, majority: {} trusts: {} view: {} context: {} on: {}",
                          round.remaining.get(), round.majority, round.trusts.entrySet()
                                                                             .stream()
                                                                             .map(e -> "%s x %s".formatted(
                                                                             e.getElement().diadem, e.getCount()))
                                                                             .toList(), round.view,
                          this.context.getId(), node.getId());
            }
        }
    }

    /** @return true if there is a gateway now */
    private boolean decide(Round round, boolean last) {
        var trust = round.trusts.entrySet()
                                .stream()
                                .filter(e -> e.getCount() >= round.needed(e.getElement()))
                                .map(Multiset.Entry::getElement)
                                .filter(e -> round.logs.agreeOn(e.diadem)
                                || last && round.logs.areOfUse(e.diadem))
                                .findFirst()
                                .orElse(null);
        if (trust != null) {
            round.logs.adopt(); // before the notes are looked at
            var bound = new Bound(trust.crown, trust.chained, membersOf(trust.crown, trust.successors),
                                  membersOf(trust.crown, round.seeds));
            if (round.gateway.complete(bound)) {
                log.info("Gateway acquired: {} context: {} on: {}", trust.diadem, this.context.getId(),
                         node.getId());
            }
            return true;
        }
        return false;
    }

    /** One gateway alone may have sent a note, so those of others than the members of the view are left out */
    private List<NoteWrapper> membersOf(HexBloom crown, Set<SignedNote> notes) {
        return notes.stream()
                    .map(sn -> new NoteWrapper(sn, digestAlgo))
                    .filter(nw -> crown.contains(nw.getId()))
                    .toList();
    }

    private void gatewaySRE(Digest v, Entrance link, StatusRuntimeException sre, AtomicInteger abandon,
                            CompletableFuture<Boolean> complete) {
        switch (sre.getStatus().getCode()) {
        case OUT_OF_RANGE -> {
            log.info("Gateway view: {} OUT_OF_RANGE (stale observer) from: {} msg: {} on: {}", v,
                     link.getMember().getId(), sre.getMessage(), node.getId());
            // OUT_OF_RANGE means stale observer info - increment abandon counter
            // Reseed will trigger if >= majority of observers are stale
            // This allows joins to tolerate minority of stale observers (BFT property)
            abandon.incrementAndGet();
        }
        case FAILED_PRECONDITION -> {
            log.trace("Gateway view: {} unavailable: {} from: {} on: {}", v, sre.getMessage(), link.getMember().getId(),
                      node.getId());
            abandon.incrementAndGet();
        }
        case PERMISSION_DENIED -> {
            log.info("Gateway view: {} permission denied: {} from: {} on: {}", v, sre.getMessage(),
                     link.getMember().getId(), node.getId());
            abandon.incrementAndGet();
        }
        case RESOURCE_EXHAUSTED -> {
            log.debug("Gateway view: {} full: {} from: {} on: {}", v, sre.getMessage(), link.getMember().getId(),
                      node.getId());
            abandon.incrementAndGet();
        }
        default -> log.info("Join view: {} error: {} from: {} on: {}", v, sre.getMessage(), link.getMember().getId(),
                            node.getId());
        }
    }

    private boolean join(Member member, Optional<ListenableFuture<Gateway>> fs, Round round) {
        if (round.complete.isDone()) {
            log.trace("join round already completed for: {} on: {}", member.getId(), node.getId());
            return false;
        }
        if (fs.isEmpty()) {
            log.warn("No gateway returned from: {} on: {}", member == null ? "<null>" : member.getId(), node.getId());
            answered(round);
            return true;
        }
        if (round.gateway.isDone()) {
            log.warn("gateway is complete, ignoring from: {} on: {}", member == null ? "<null>" : member.getId(),
                     node.getId());
            round.complete.complete(true);
            return false;
        }
        var futureSailor = fs.get();
        // Made here and not once there is an answer, so that whoever waits for the end of the view waits for this too
        var answer = Threads.factory(scheduler, "Gateway: " + node.getId()).newThread(Utils.wrapped(() -> {
            view.unanswered.remove(futureSailor);
            complete(member, round, futureSailor);
        }, log));
        view.unanswered.add(futureSailor);
        futureSailor.addListener(answer::start, Runnable::run);
        if (!view.isStarted()) { // stopped meanwhile, perhaps before this could be cancelled
            futureSailor.cancel(true);
        }

        return true;
    }

    private Join join(Digest v) {
        return Join.newBuilder()
                   .setView(v.toDigeste())
                   .setNote(node.getNote().getWrapped())
                   .setKeys(view.keysOf(node.getIdentifier()))
                   .build();
    }

    private BiConsumer<? super Redirect, ? super Throwable> join(Duration duration, long startNanos) {
        return (r, t) -> {
            if (t != null) {
                log.error("Failed seeding on: {}", node.getId(), t);
                return;
            }
            if (!r.isInitialized()) {
                log.error("Empty seeding response on: {}", node.getId());
                return;
            }

            Threads.start(scheduler, Utils.wrapped(() -> {
                var view = Digest.from(r.getView());
                if (metrics != null && startNanos > 0) {
                    metrics.recordSeedDuration(System.nanoTime() - startNanos);
                }
                try {
                    log.debug("Rebalancing to cardinality: {} (validate) for: {} context: {} on: {}",
                              r.getCardinality(), view, context.getId(), node.getId());
                    this.context.rebalance(r.getCardinality());
                    node.noteToJoin(view);

                    log.debug("Completing redirect to view: {} context: {} introductions: {} on: {}", view,
                              this.context.getId(), r.getIntroductionsCount(), node.getId());
                    join(r, view, duration);
                } catch (RuntimeException e) {
                    log.warn("Unusable redirect to view: {} on: {}", view, node.getId(), e);
                    if (rounds.incrementAndGet() > params.joinRetries()) {
                        giveUp(view);
                        return;
                    }
                    after(params.retryDelay().toNanos(), this::seeding);
                }
            }, log));
        };
    }

    private void join(Redirect redirect, Digest v, Duration duration) {
        var sample = redirect.getIntroductionsList()
                             .stream()
                             .map(sn -> new NoteWrapper(sn, digestAlgo))
                             .map(nw -> view.new Participant(nw))
                             .collect(Collectors.toList());
        // Randomize observer contact order to spread load and increase likelihood of fresh view
        Entropy.secureShuffle(sample);

        log.info("Redirecting to: {} context: {} sample: {} on: {}", v, this.context.getId(),
                 sample.size(), node.getId());
        var gateway = new CompletableFuture<Bound>();
        var joinStartNanos = metrics != null ? System.nanoTime() : 0L;
        gateway.whenComplete(view.join(duration, joinStartNanos));

        var regate = new AtomicReference<Runnable>();
        var asked = new AtomicInteger();
        var letInSince = new AtomicReference<Long>();

        final var cardinality = redirect.getCardinality();

        log.debug("Rebalancing to cardinality: {} (join) for: {} context: {} on: {}", cardinality, v, context.getId(),
                  node.getId());
        this.context.rebalance(cardinality);
        node.noteToJoin(v);

        int quorum = Context.minimalQuorum(redirect.getRings(), this.context.getBias());
        // A bootstrap view may have fewer members to introduce than a quorum needs: then more than half of them. The seed
        // says bootstrap however large its view has since grown, so that flag alone does not lower the quorum.
        var majority = redirect.getBootstrap() ? Math.min(quorum, sample.size() / 2 + 1) : quorum;
        final var join = join(v);
        // So that all are asked in half of the time in which their answers count for a member of the view
        final var counted = answersCount(params.rebuttalTime(), duration, this.context.timeToLive());
        final var inTime = counted.dividedBy(2L * Math.max(1, sample.size()));
        final var spacing = params.retryDelay().compareTo(inTime) < 0 ? params.retryDelay() : inTime;
        regate.set(() -> {
            log.info("Round: {} formally joining view: {} on: {}", rounds.get(), v, node.getId());
            if (!view.isStarted()) {
                return;
            }
            // Of this round only: an answer to an earlier one may still arrive
            // Those that have taken this member back give up on it again if they do not hear of it in time
            final var began = System.nanoTime();
            final ToIntFunction<Bootstrapping> present = in -> present(in, System.nanoTime() - began <= counted.toNanos());
            // One that says that this member was let in into the next view: if it had no place at the others they have refused
            // it, and answer now if they are asked again. They do so for a time, and one that is silent may take all of it.
            // One that lies can say so at once every time, while the others are slow. So each time waits twice as long as the
            // one before, whatever view it is for
            final Consumer<Round> onLetIn = letIn -> after(
            counted.dividedBy(2).toNanos() << Math.min(endedEarly.getAndIncrement(), 7), letIn::end);
            final var attempt = new Round(v, majority, present, sample.size(), gateway, view.gatewayLogs(majority), onLetIn);
            final var trusts = attempt.trusts;
            final var complete = attempt.complete;
            final var abandon = attempt.abandon;
            complete.whenComplete((success, error) -> {
                if (error != null) {
                    log.info("Failed Join on: {}", node.getId(), error);
                    return;
                }
                if (success) {
                    reseedDepth.set(0); // Reset on successful join
                    return;
                }
                if (!view.isStarted()) {
                    return;
                }
                List<String> trustsSummary;
                int answers;
                synchronized (attempt) {
                    answers = trusts.size();
                    trustsSummary = trusts.entrySet()
                                          .stream()
                                          .map(e -> "%s x %s".formatted(e.getElement().diadem, e.getCount()))
                                          .toList();
                }
                log.info("Join unsuccessful - expected view: {} abandoned: {} majority: {} of: {} trusts: {} on: {}", v,
                         abandon.get(), majority, sample.size(), trustsSummary, node.getId());

                if (attempt.letIn.get()) {
                    // The seeds would send it to the observers of the next view, which may all have joined with this member.
                    // Whoever says so may be lying, so this ends when the others would not answer any more
                    final var now = System.nanoTime();
                    letInSince.compareAndSet(null, now);
                    if (now - letInSince.get() < 2 * counted.toNanos()) {
                        after(spacing.toNanos(), regate.get());
                        return;
                    }
                }
                if (abandon.get() >= majority || (answers == 0 && abandon.get() > 0)) {
                    // The introductions are stale
                    final int depth = reseedDepth.incrementAndGet();
                    if (depth > params.maxReseedDepth()) {
                        giveUp(v);
                        return;
                    }
                    // Reseed with backoff to allow gossip propagation
                    // Use higher base delay than retry (2x) since view changes need time to propagate
                    // Gossip propagation typically takes 500-1000ms for 100-node networks
                    // Increased exponential cap from 3 to 5 to give more time at higher reseed depths
                    final long reseedBaseDelay = params.retryDelay().toNanos() * 2;
                    final long reseedExponentialDelay = reseedBaseDelay * (1L << Math.min(depth - 1, 5));
                    reseed(v, reseedExponentialDelay);
                    return;
                }
                final int round = rounds.incrementAndGet();
                if (round > params.joinRetries()) {
                    giveUp(v);
                    return;
                }
                // Moderate exponential backoff: baseDelay * 2^min(round-1, 3) with jitter
                // Capped at 8x base delay to prevent excessive wait times
                final long exponentialDelay = params.retryDelay().toNanos() * (1L << Math.min(round - 1, 3));
                if (sample.size() < majority || asked.incrementAndGet() >= ROUNDS_PER_SEEDING) {
                    reseed(v, exponentialDelay);
                    return;
                }
                final long delayWithJitter = Entropy.nextBitsStreamLong(exponentialDelay);
                log.info("Failed to join view: {} retry: {} out of: {} backoff: {}ms on: {}", v, round,
                         params.joinRetries(), TimeUnit.NANOSECONDS.toMillis(delayWithJitter), node.getId());
                after(delayWithJitter, regate.get());
            });
            if (sample.isEmpty()) {
                complete.complete(false);
                return;
            }
            // Its own: a round can end before all have been asked, and the next one asks them all
            final var redirecting = new SliceIterator<>("Gateways", node, sample, approaches, scheduler);
            redirecting.iterate((link) -> join(v, link, gateway, join, abandon, complete),
                                (futureSailor, _, _, member) -> join(member, futureSailor, attempt),
                                () -> {
                                    if (!view.isStarted() || gateway.isDone() || complete.isDone()) {
                                        return;
                                    }
                                    if (abandon.get() >= majority) {
                                        complete.complete(false);
                                    }
                                }, spacing);
        });
        regate.get().run();
    }

    /**
     * Whoever answers a member gives it {@link Parameters#rebuttalTime()} and the rounds of a rebuttal to come back,
     * whichever takes longer, and answers in the first half of that. One that has started again does not hear the
     * rounds of the others, so it goes by its own.
     *
     * @return for how long the answers of a round count: half of what is left then
     */
    static Duration answersCount(Duration rebuttalTime, Duration gossip, int timeToLive) {
        final var rounds = gossip.multipliedBy(View.roundsToAnswer(timeToLive));
        return (rounds.compareTo(rebuttalTime) > 0 ? rounds : rebuttalTime).dividedBy(4);
    }

    /** By what the observers agree on. The seed may be lying about the rings */
    private int present(Bootstrapping in, boolean inTime) {
        final var rings = context.ringsOf(in.crown.getCardinality());
        return present(rings, Context.minimalQuorum(rings, context.getBias()) - 1, in.chained.observers().size(),
                       in.chained.listed(node.getId()) != null, inTime);
    }

    /**
     * An answer with the view that was asked for says that this is a member of it already. Others may have voted to leave
     * it out all the same. The ballot of a vote that failed is taken over by the rest only if its votes and those that are
     * not seen could install the view, and at least as many are seen as install one.
     *
     * @param listed   - how many observers the view has
     * @param observer - whether this member is one of them. It does not answer itself, nor vote until it is in
     * @param inTime   - whether they still wait for this member. If no view can do without it they always do
     * @return how many of the observers have to answer, so that fewer are left than that takes
     */
    static int present(int rings, int tolerated, int listed, boolean observer, boolean inTime) {
        final var others = observer ? listed - 1 : listed;
        final var majority = View.viewMajority(rings, tolerated);
        return inTime || others < majority ? others - (2 * majority - listed) + 1 : Integer.MAX_VALUE;
    }

    /** The member will not join: stopping the view tells whoever waits for it */
    private void giveUp(Digest v) {
        log.error("Failed to join view: {} rounds: {} reseed depth: {} cannot obtain majority Gateway on: {}", v,
                  rounds.get(), reseedDepth.get(), node.getId());
        view.stop();
    }

    /** Ask the seeds for the current view and other introductions, within the delay */
    private void reseed(Digest v, long delay) {
        final long delayWithJitter = Entropy.nextBitsStreamLong(delay);
        log.info("Abandoning Gateway view: {} reseeding (depth: {} round: {}) after backoff: {}ms on: {}", v,
                 reseedDepth.get(), rounds.get(), TimeUnit.NANOSECONDS.toMillis(delayWithJitter), node.getId());
        after(delayWithJitter, this::seeding);
    }

    /** Go on after this many nanoseconds, on a thread of its own, unless the view stops before that */
    private void after(long delay, Runnable action) {
        try {
            scheduler.schedule(() -> Threads.start(scheduler, Utils.wrapped(action, log)), delay, TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) {
            log.trace("Stopped, not joining on: {}", node.getId());
        }
    }

    private ListenableFuture<Gateway> join(Digest v, Entrance link, CompletableFuture<Bound> gateway, Join join,
                                           AtomicInteger abandon, CompletableFuture<Boolean> complete) {
        if (!view.isStarted() || complete.isDone() || gateway.isDone()) {
            return null;
        }
        log.debug("Joining: {} contacting: {} on: {}", v, link.getMember().getId(), node.getId());
        try {
            var g = link.join(join, params.seedingTimeout());
            if (g == null || g.equals(Gateway.getDefaultInstance())) {
                log.debug("Gateway view: {} empty from: {} on: {}", v, link.getMember().getId(), node.getId());
                abandon.incrementAndGet();
                return null;
            }
            return g;
        } catch (StatusRuntimeException sre) {
            gatewaySRE(v, link, sre, abandon, complete);
            return null;
        } catch (Throwable t) {
            log.info("Gateway view: {} error: {} from: {} on: {}", v, t, link.getMember().getId(), node.getId());
            abandon.incrementAndGet();
            return null;
        }
    }

    private Registration registration() {
        return Registration.newBuilder()
                           .setView(view.viewManagement.viewId().toDigeste())
                           .setNote(node.note.getWrapped())
                           .build();
    }

    private NoteWrapper seedFor(Seed seed) {
        SignedNote seedNote = SignedNote.newBuilder()
                                        .setNote(Note.newBuilder()
                                                     .setEndpoint(seed.endpoint())
                                                     .setIdentifier(seed.identifier().toIdent())
                                                     .setEpoch(-1)
                                                     .setMask(ByteString.copyFrom(
                                                     Node.createInitialMask(context).toByteArray())))
                                        .setSignature(
                                        SignatureAlgorithm.NULL_SIGNATURE.nullSignature().toSig())
                                        .build();
        return new NoteWrapper(seedNote, digestAlgo);
    }

    record Bootstrapping(Digest diadem, HexBloom crown, Chained chained, Set<SignedNote> successors) {
        public Bootstrapping(BootstrapTrust trust) {
            this(HexBloom.from(trust.getDiadem()), Chained.of(trust),
                 new HashSet<>(trust.getSuccessorsList()));
            log.info("BOOTSTRAPPING FROM GATEWAY: diadem: {} compactWrapped: {} compact: {} crowns: {}",
                     diadem, crown.compactWrapped(), crown.compact(), crown.crowns().size());
        }

        public Bootstrapping(HexBloom crown, Chained chained, Set<SignedNote> successors) {
            this(crown.compact(), crown, chained, new HashSet<>(successors));
        }

        @Override
        public boolean equals(Object o) {
            if (this == o)
                return true;
            if (o == null || getClass() != o.getClass())
                return false;

            Bootstrapping that = (Bootstrapping) o;
            // the crowns alone leave the cardinality and the membership to whoever answers first
            return diadem.equals(that.diadem) && chained.equals(that.chained) && crown.toHexBloome().equals(that.crown.toHexBloome());
        }

        @Override
        public int hashCode() {
            return diadem.hashCode();
        }
    }

    /**
     * What the gateways have answered in one round. Also the lock for it, as each answer is handled on a thread of its own
     *
     * @param majority  - how many have to answer with the same new view
     * @param present   - and with the view that was asked for, if that takes more
     * @param remaining - how many have not answered yet
     * @param abandon   - how many said that they are not to be asked
     * @param letIn     - whether one said that this member is in another view than the one that was asked for
     * @param onLetIn   - run once when the first one says so
     */
    record Round(Digest view, int majority, ToIntFunction<Bootstrapping> present, AtomicInteger remaining, AtomicInteger abandon,
                 CompletableFuture<Bound> gateway, CompletableFuture<Boolean> complete,
                 HashMultiset<Bootstrapping> trusts, Set<SignedNote> seeds,
                 GatewayLogs logs, AtomicBoolean letIn, Consumer<Round> onLetIn) {
        Round(Digest view, int majority, ToIntFunction<Bootstrapping> present, int asked, CompletableFuture<Bound> gateway,
              GatewayLogs logs, Consumer<Round> onLetIn) {
            this(view, majority, present, new AtomicInteger(asked), new AtomicInteger(), gateway, new CompletableFuture<>(),
                 HashMultiset.create(), new HashSet<>(), logs, new AtomicBoolean(), onLetIn);
        }

        /** Wait for no more answers */
        synchronized void end() {
            complete.complete(false);
        }

        int needed(Bootstrapping offered) {
            return offered.chained.link().equals(view) ? Math.max(majority, present.applyAsInt(offered))
                                                       : majority;
        }
    }

    /**
     * The place of a view among all others of the group, and who votes there on the next one
     *
     * @param origin    - random, of the first view of the group
     * @param height    - how many views there are before it
     * @param history   - of the views from the first to this one
     * @param observers - sorted by id
     * @param link      - what the messages carry. It follows from all of the place, so nobody can have a member take one that
     *                  it has voted in for another one
     */
    record Chained(Digest origin, long height, Digest history, List<Observing> observers, Digest link) {
        Chained(Digest origin, long height, Digest history, List<Observing> observers) {
            this(origin, height, history, observers, history.prefix(origin).prefix(height));
        }

        static Chained of(BootstrapTrust trust) {
            return new Chained(Digest.from(trust.getOrigin()), trust.getHeight(), Digest.from(trust.getLink()),
                               Observing.of(trust.getObserversList()));
        }

        Chained next(Digest view, List<Observing> observers) {
            return new Chained(origin, height + 1, history.prefix(view), observers);
        }

        /** @return how the view lists the member, or null if it is no observer */
        Observing listed(Digest member) {
            return observers.stream().filter(o -> o.id().equals(member)).findFirst().orElse(null);
        }
    }

    record Bound(HexBloom view, Chained chained, List<NoteWrapper> successors, List<NoteWrapper> initialSeedSet) {
    }
}
