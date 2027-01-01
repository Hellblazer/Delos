/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.HexBloom;
import com.hellblazer.delos.fireflies.Binding.Bound;
import com.hellblazer.delos.fireflies.Binding.Chained;
import com.hellblazer.delos.fireflies.View.Node;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.proto.*;
import com.hellblazer.delos.fireflies.proto.Update.Builder;
import com.hellblazer.delos.fireflies.ViewVotes.Said;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.ring.SliceIterator;
import com.hellblazer.delos.stereotomy.EstablishmentSeal;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.google.protobuf.ByteString;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Management of the view state logic
 *
 * @author hal.hildebrand
 */
public class ViewManagement {
    /** Rounds without another join before a vote, so that the observers know of the same */
    private static final int    JOIN_QUIESCENCE_ROUNDS = 20;
    /** The same for shunning, as accusations take longer to get to all, and many members may fail at once */
    static final         int    SHUN_QUIESCENCE_ROUNDS = 40;
    /** For so long another run of the same observer is no reason for a view change, or a faulty one could go on for ever */
    static final         int    LISTED_ANEW_ROUNDS     = 1000;
    private static final Logger log = LoggerFactory.getLogger(ViewManagement.class);

    /**
     * Immutable result of atomic view installation: the data completeInstall needs after the write lock is released.
     * installCore queues listener notifications while the lock is held, and they are delivered asynchronously; pending
     * join callbacks run outside the lock.
     */
    record InstallResult(
        Digest previousView,
        Digest currentView,
        HexBloom diadem,
        Chained chained,
        List<SelfAddressingIdentifier> joining,
        List<Digest> leaving,
        Set<SignedNote> seedSet,
        List<PendingJoin> pendingCallbacks,
        List<PendingJoin> refused
    ) { }

    /** One that waits here for the next view, to be told of it or that it has to ask again */
    /** Of all key logs in one gateway, in bytes. A message has to stay below 4 MB */
    private static final int MAX_KEYS_SIZE = 2 * 1024 * 1024;

    private interface PendingJoin {
        void joined(HexBloom installed, Chained chained, Collection<SignedNote> seeds);

        void refused(StatusRuntimeException reason);
    }

    /**
     * @param nanos    - the time that the vote first waited
     * @param round    - and the round
     * @param answered - when the accused had enough of both to answer. Null before that
     */
    private record Wait(long nanos, long round, Wait answered) {
    }

    final            AtomicReference<HexBloom>                     diadem       = new AtomicReference<>();
    /** Those that vote on the next view, see {@link #resetObservers()} */
    private volatile Set<Digest>                                   observers    = Set.of();
    final            AtomicLong                                    observerVersion = new AtomicLong(0);
    final            AtomicReference<HexBloom>                     cachedDiadem = new AtomicReference<>();
    /**
     * Members that joined in the current view (from the most recent ballot).
     * Deterministically derived from ballot.joining() so all nodes have the same view.
     * Excluded from introductions to prevent circular dependencies during batch joins.
     */
    final            Set<Digest>                                   recentJoins  = ConcurrentHashMap.newKeySet();
    /** When the present view was installed, and in which round. Under the view change lock */
    private          long                                          installedAt;
    private          int                                           installedIn;
    /** The place of the view that this member was in when it installed the present one, or null if it joined in that */
    private volatile Digest                                        installedAfter;
    /**
     * Members that joined in the previous view (from the second-most-recent ballot).
     * Deterministically derived from previous ballot to ensure consistency across nodes.
     * Provides a two-generation grace period before members can serve as observers.
     */
    final            Set<Digest>                                   previousRecentJoins  = ConcurrentHashMap.newKeySet();
    /**
     * The joining list from the previous ballot, used to populate previousRecentJoins
     * in the next view change. This ensures all nodes have consistent join generation tracking.
     */
    final            List<Digest>                                  previousBallotJoining = new CopyOnWriteArrayList<>();
    /** Those that joined in a view that this member has installed, and for which it has no note since */
    private volatile Map<Digest, Admitted>                         admitted     = Map.of();
    final            AtomicLong                                    cachedDiademVersion = new AtomicLong(-1L);
    /**
     * Tracks the round when the last join was added to the joins map.
     * Used for join quiescence detection - view change waits until no new joins
     * have arrived for a minimum number of rounds to prevent ballot divergence.
     */
    private final    AtomicLong                                    lastJoinRound = new AtomicLong(0);
    /**
     * Tracks the round when the last member was shunned/removed.
     * Used for shunned quiescence detection - view change waits until no members
     * have been shunned for a minimum number of rounds to prevent ballot divergence.
     * Critical for virtual synchrony: accusations propagate via gossip at different
     * rates, so nodes need time to converge on the same shunned set before ballot creation.
     */
    private final    AtomicLong                                    lastShunnedRound = new AtomicLong(0);
    private volatile long                                          lastShunnedAt;
    /** The observers that were listed with another run, and the round of that */
    final            Map<Digest, Integer>                          listedAnew       = new ConcurrentHashMap<>();
    /** When the next vote first waited, see {@link #roundsToWait()}. Null if it has not */
    private final    AtomicReference<Wait>                         waiting      = new AtomicReference<>();
    private final    AtomicInteger                                 attempt      = new AtomicInteger(); // of the next vote
    /** The ballot that another member may have installed, for which this one votes next. Null if there is none */
    private final    AtomicReference<Ballot>                       nextBallot   = new AtomicReference<>();
    final            Digest                                        bootstrapView;
    private final    DynamicContext<Participant>                   context;
    private final    DigestAlgorithm                               digestAlgo;
    private final    ConcurrentMap<Digest, NoteWrapper>            joins        = new ConcurrentSkipListMap<>();
    private final    FireflyMetrics                                metrics;
    private final    Node                                          node;
    private final    Parameters                                    params;
    private final    Map<Digest, PendingJoin>                       pendingJoins = new ConcurrentSkipListMap<>();
    /** What this member had said last when it started. Null if there is nothing */
    private volatile CastVotes                                     remembered;
    /** Whether this member may have said something in the current view that it does not know. Then it says nothing there */
    private volatile boolean                                       silent;
    private final    View                                          view;
    private final    AtomicReference<ViewChange>                   vote         = new AtomicReference<>();
    private final    Lock                                          joinLock     = new ReentrantLock();
    private final    AtomicReference<Digest>                       currentView  = new AtomicReference<>();
    /**
     * Of the current view to all before it, back to the random one that the first member began with. All messages carry the
     * place that follows from it, as a view has the same id again when it has the same members again. Set under the view lock
     */
             volatile Chained                                       chained;
    private final    ScheduledExecutorService                      scheduler;
    private volatile boolean                                       bootstrap;
    private volatile CompletableFuture<Void>                       onJoined;
    /** Whether this member has been voted out of the view. There is no way back from this */
    private volatile boolean                                       out;

    ViewManagement(View view, DynamicContext<Participant> context, Parameters params, FireflyMetrics metrics, Node node,
                   DigestAlgorithm digestAlgo, ScheduledExecutorService scheduler) {
        this.node = node;
        this.view = view;
        this.context = context;
        this.params = params;
        this.metrics = metrics;
        this.digestAlgo = digestAlgo;
        this.scheduler = scheduler;
        resetBootstrapView();
        bootstrapView = currentView.get();
    }

    private void joinArrived() {
        lastJoinRound.set(view.currentRound());
        view.hasten(delayOf(JOIN_QUIESCENCE_ROUNDS));
    }

    /**
     * Keep the latest note of a joiner, so that all come to the same one
     *
     * @return true if this one is kept
     */
    boolean addJoin(NoteWrapper note) {
        var before = new AtomicReference<NoteWrapper>();
        var kept = joins.merge(note.getId(), note, (held, next) -> {
            before.set(held);
            return view.follows(next, held) ? next : held;
        });
        if (before.get() == null) {
            joinArrived();
        }
        return kept == note;
    }

    void bootstrap(NoteWrapper nw, final Duration dur) {
        joins.put(nw.getId(), nw);
        context.activate(node);

        resetBootstrapView();
        // Capture InstallResult from inside lock for post-lock completion
        var bootstrapResult = new AtomicReference<InstallResult>();
        view.viewChange(() -> {
            // Random, or votes from before all have started again would count
            chained = new Chained(digestAlgo.random(), 0, digestAlgo.getOrigin(), List.of());
            bootstrapResult.set(installCore(ballot(Collections.emptyList(), Collections.singletonList(node.getId()))));
            view.recall();
            view.scheduleViewChange();
        });

        // Complete the installation outside the write lock
        var result = bootstrapResult.get();
        if (result != null) {
            completeInstall(result);
        }

        view.schedule(dur);

        log.info("Bootstrapped view: {} cardinality: {} count: {} context: {} on: {}", currentView(),
                 context.cardinality(), context.activeCount(), context.getId(), node.getId());
        onJoined.complete(null);
        view.introduced();
        if (metrics != null) {
            metrics.recordViewChange();
        }
    }

    int cardinality() {
        var hex = diadem.get();
        return hex != null ? hex.getCardinality() : context.cardinality();
    }

    void clear() {
        joins.clear();
        //        context.clear();
        // Those that wait for the next view would wait for as long as their call may take
        pendingJoins.keySet().forEach(id -> {
            var waiting = pendingJoins.remove(id);
            if (waiting != null) {
                refuse(waiting, new StatusRuntimeException(Status.UNAVAILABLE.withDescription("The view is stopped")));
            }
        });
        resetBootstrapView();
    }

    private void refuse(PendingJoin waiting, StatusRuntimeException reason) {
        try {
            waiting.refused(reason);
        } catch (Throwable t) {
            log.debug("Cannot refuse a join on: {}", node.getId(), t);
        }
    }

    void clearVote() {
        vote.set(null);
        waiting.set(null);
        nextBallot.set(null);
    }

    /** Vote in the attempt. For the ballot, or for the changes known here if it is null */
    void voteAgain(int attempt, Ballot ballot) {
        vote.set(null);
        this.attempt.set(attempt);
        waiting.set(null);
        nextBallot.set(ballot);
    }

    /** @return the attempt of the next vote of this member */
    int nextAttempt() {
        return attempt.get();
    }

    /** @param last - what this member has said last, or null if it has not said anything yet in this group */
    void remember(CastVotes last) {
        remembered = last;
        silent = !knows();
    }

    /** @return whether this member knows what this run of it has said in the current view */
    private boolean knows() {
        final var last = remembered;
        if (last == null || height() > last.getHeight()) {
            return true; // it has said nothing in this one
        }
        // The gateways can be behind this member. What it has said in the views before the last one is not kept
        return height() == last.getHeight() && currentView().toDigeste().equals(last.getLink());
    }

    /** @return what this member has said in the current view before it started, or null if it has not */
    CastVotes saidBefore() {
        return remembered != null && height() == remembered.getHeight() && knows() ? remembered : null;
    }

    /** Go on after what this member has said in the current view before it started */
    void resume(List<ViewChange> said) {
        said.stream().filter(c -> !c.getConfirms()).max(Comparator.comparingInt(ViewChange::getAttempt)).ifPresent(last -> {
            vote.set(last);
            attempt.set(last.getAttempt() + 1);
        });
        final var confirmed = said.stream().filter(ViewChange::getConfirms).mapToInt(ViewChange::getAttempt).max();
        if (confirmed.isPresent() && confirmed.getAsInt() > votedIn()) {
            // Without a vote of its own in that attempt
            vote.set(null);
            attempt.set(confirmed.getAsInt());
        }
    }

    /** @return whether this member would vote for a change. Else it has no vote of its own, and confirms those of the others */
    boolean knowsOfChange() {
        return nextBallot.get() != null || !joins.isEmpty() || view.streamLeaving().findAny().isPresent()
        || listsAnew();
    }

    /**
     * An observer that has started again without what it has said, or whose keys are lost, is another run. It has no part in
     * a view change before a view lists that run, so this is a reason for one, though the members stay the same.
     */
    private boolean listsAnew() {
        final var now = view.currentRound();
        return hasOtherRun().anyMatch(id -> {
            final var last = listedAnew.get(id);
            return last == null || now - last >= LISTED_ANEW_ROUNDS;
        });
    }

    /** @return the observers whose note for the current view is of another run than the view lists */
    private Stream<Digest> hasOtherRun() {
        return chained.observers().stream().filter(listed -> {
            final var member = listed.id().equals(node.getId()) ? null : context.getMember(listed.id());
            final var note = member == null ? null : member.getNote();
            return note != null && note.currentView().equals(currentView()) && !runOf(listed.id()).isEmpty()
            && !runOf(listed.id()).equals(listed.run());
        }).map(Observing::id);
    }

    /** @return the ballot that this member votes for next, or null if it is free to choose */
    Ballot nextBallot() {
        return nextBallot.get();
    }

    /**
     * Only observers that are there can vote. One that this member has given up on, or that has to come back itself, may
     * never do so. And the votes of one that is another run than the view lists do not count.
     *
     * @return whether enough observers are left to vote for a view without the member
     */
    boolean canChangeWithout(Digest member) {
        final var others = hasOtherRun().collect(Collectors.toSet());
        if (isObserver() && !mayVote()) {
            others.add(node.getId());
        }
        return observers().stream()
                          .filter(id -> !id.equals(member) && !others.contains(id) && !view.isMissing(id))
                          .count() >= view.viewMajority();
    }

    /**
     * A view with fewer members than it takes votes to change it stays as it is for ever, and nobody can join it.
     *
     * @return whether the view that the ballot makes can change again
     */
    private boolean canChangeAfter(Ballot ballot) {
        final var size = context.size() - ballot.leaving().size() + ballot.joining().size();
        final var rings = context.ringsOf(size);
        return size >= View.viewMajority(rings, Context.minimalQuorum(rings, context.getBias()) - 1);
    }

    /** @return the attempt that the present vote of this member is in, or -1 if it has none */
    int votedIn() {
        return vote.get() == null ? -1 : vote.get().getAttempt();
    }

    boolean contains(Digest member) {
        // The crown answers for a few that are no members, so it is asked only while not all members are known
        return joined() ? context.isMember(member) : diadem.get().contains(member);
    }

    /**
     * @return the place of the current view: of all the views of the group it is this one, whereas {@link #viewId()} is the
     * same whenever a view has the same members. The members name it in all that they say to each other
     */
    Digest currentView() {
        return chained.link();
    }

    /** @return the id of the current view, which follows from its members */
    Digest viewId() {
        return currentView.get();
    }

    void enjoin(Join join, Digest observer) {
        if (!observers.contains(node.getId()) || !observers.contains(observer)) {
            log.trace("Not observer, ignored enjoin from: {} on: {}", observer, node.getId());
            throw new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription("Not observer"));
        }
        var note = new NoteWrapper(join.getNote(), digestAlgo);
        final var from = note.getId();
        final var joinView = Digest.from(join.getView());
        if (!takesPart()) {
            log.trace("Not joined, ignored enjoin of view: {} from: {} on: {}", joinView, from, node.getId());
            throw new StatusRuntimeException(Status.OUT_OF_RANGE.withDescription(
            "Not joined, reseed to get joined observers: %s from: %s on: %s".formatted(joinView, from, node.getId())));
        }
        if (!view.validate(note.getIdentifier())) {
            log.debug("Ignored enjoin of view: {} from: {} invalid identifier on: {}", joinView, from, node.getId());
            throw new StatusRuntimeException(Status.INVALID_ARGUMENT.withDescription("Invalid identifier"));
        }
        view.meet(note, join.getKeys());
        if (!view.verify(note)) {
            log.debug("Ignored enjoin of view: {} from: {} invalid signature on: {}", joinView, from, node.getId());
            throw new StatusRuntimeException(Status.INVALID_ARGUMENT.withDescription("Invalid signature"));
        }
        view.stable(() -> {
            var thisView = currentView();
            log.debug("Enjoin requested from: {} view: {} context: {} cardinality: {} on: {}", from, thisView,
                      context.getId(), cardinality(), node.getId());
            if (contains(from)) {
                log.debug("Already a member: {} view: {}  context: {} cardinality: {} on: {}", from, thisView,
                          context.getId(), cardinality(), node.getId());
                return;
            }
            if (!observers.contains(node.getId())) {
                log.trace("Not observer, ignoring Join from: {}  observers: {} on: {}", from, observers, node.getId());
                throw new StatusRuntimeException(
                Status.FAILED_PRECONDITION.withDescription("Not observer, ignored join of view"));
            }
            if (!thisView.equals(joinView)) {
                throw new StatusRuntimeException(
                Status.OUT_OF_RANGE.withDescription("View: " + joinView + " does not match: " + thisView));
            }
            if (!thisView.equals(note.currentView())) {
                throw new StatusRuntimeException(Status.OUT_OF_RANGE.withDescription(
                "View of note: " + note.currentView() + " does not match: " + thisView));
            }
            if (!View.isValidMask(note.getMask(), context)) {
                log.debug("Ignored enjoin of view: {} from: {} invalid mask: {} on: {}", joinView, from, note.getMask(),
                          node.getId());
                throw new StatusRuntimeException(Status.INVALID_ARGUMENT.withDescription("Invalid mask"));
            }
            addJoin(note);
            log.debug("Member pending enjoin: {} via: {} view: {} context: {} on: {}", from, observer, currentView(),
                      context.getId(), node.getId());
        });
    }

    private void shunnedNow() {
        lastShunnedAt = System.nanoTime();
        lastShunnedRound.set(view.currentRound());
    }

    void gc(Participant member) {
        assert member != null;
        view.stable(() -> {
            // Track when ANY member is shunned for quiescence detection
            // This must happen unconditionally, not just for observers
            shunnedNow();

            final var lost = observers.contains(member.id);
            view.hasten(delayOf(SHUN_QUIESCENCE_ROUNDS));
            if (lost) {
                log.trace("Lost observer: {} view: {} on: {}", member.id, currentView.get(), node.getId());
                // The time for the others to hear of it and shun it too, so that the ballots do not differ
                // Only schedule if not already scheduled/ongoing - allows concurrent leaves to share same window
                if (!view.isViewChangeScheduledOrOngoing()) {
                    view.scheduleViewChange(delayOf(SHUN_QUIESCENCE_ROUNDS));
                }
            }
        });
    }

    /**
     * @param seed
     * @param p
     * @return the bloom filter containing the digests of known joins
     */
    BloomFilter<Digest> getJoinsBff(long seed, double p) {
        BloomFilter<Digest> bff = new BloomFilter.DigestBloomFilter(seed, Math.max(params.minimumBiffCardinality(),
                                                                                   joins.size() * 2), p);
        joins.values().forEach(note -> bff.add(note.getHash()));
        return bff;
    }

    /** @return twice what an accused member has to answer, as the timer counts it */
    private long roundsForAnswers() {
        return 2L * view.roundsToAnswer();
    }

    /**
     * @return the rounds that a vote is put off at most. It also takes twice the {@link Parameters#rebuttalTime()}, and
     * twice the {@link Parameters#quietTime()}. The last part is for one that was given up on just before the end
     */
    long mostRoundsToWait() {
        return roundsForAnswers() + JOIN_QUIESCENCE_ROUNDS + 2 * SHUN_QUIESCENCE_ROUNDS;
    }

    /** The delay to schedule for a number of rounds as {@link View#currentRound()} counts them: a timer's are longer */
    private int delayOf(long rounds) {
        return (int) Math.max(1, Math.ceilDiv(rounds, context.timeToLive()));
    }

    /**
     * Initiate the view change
     */
    void initiateViewChange() {
        view.viewChange(() -> {
            if (out) {
                return;
            }
            if (vote.get() != null) {
                log.trace("Vote already cast for: {} on: {}", currentView(), node.getId());
                if (!view.hasOngoingViewChange()) {
                    view.scheduleFinalizeViewChange();
                }
                return;
            }

            // Only a vote of its own has to wait, not what this member does about the votes of the others
            final var rounds = mayVote() && (knowsOfChange() || view.streamShunned().findAny().isPresent()) ? roundsToWait() : 0;
            if (rounds > 0) {
                view.scheduleViewChange(delayOf(rounds));
                return;
            }

            view.scheduleFinalizeViewChange();
            if (!mayVote()) {
                log.debug("Initiating (non observer) view change: {} joins: {} leaves: {} on: {}", currentView(),
                          joins.size(), view.streamLeaving().count(), node.getId());
                return;
            }
            if (!knowsOfChange()) {
                return; // It knows of no change but by the votes of the others, and has none of its own to vote for
            }
            final var after = attempt.get() == 0 ? null : view.confirmations(attempt.get() - 1);
            if (attempt.get() > 0 && after == null) {
                // Also after a restart, until the others have sent the confirmations again
                log.info("No majority has confirmed the attempt before: {} view: {} on: {}", attempt.get(),
                          currentView(), node.getId());
                return;
            }
            // What one has confirmed may be installed already
            final var again = after != null && after.ballot() != null ? after.ballot() : nextBallot.get();
            log.debug("Initiating (observer) view change vote: {} joins: {} leaves: {} observers: {} on: {}",
                      currentView(), joins.size(), view.streamLeaving().count(), observersList(), node.getId());
            // Sorted, as those of the ballot that is counted are
            final var ballot = again != null ? again : ballot(view.streamLeaving().sorted().toList(),
                                                              joins.keySet().stream().sorted().toList());
            if (again == null && !ballot.leaving().isEmpty() && !canChangeAfter(ballot)) {
                // Those that are missing can come back to this view, but could not join that one
                log.info("Too few would be left: {} of: {} view: {} on: {}", context.size() - ballot.leaving().size(),
                         context.size(), currentView(), node.getId());
                return;
            }
            final var builder = ViewChange.newBuilder()
                                          .setObserver(node.getId().toDigeste())
                                          .setCurrent(currentView().toDigeste())
                                          .setAttempt(attempt.get())
                                          .setRun(view.run())
                                          .addAllJoins(ballot.joining().stream().map(Digest::toDigeste).toList())
                                          .addAllLeaves(ballot.leaving().stream().map(Digest::toDigeste).toList())
                                          .addAllObservers(ballot.observers().stream().map(Observing::toProto).toList());
            if (after != null) {
                after.names().stream().map(Digest::toDigeste).forEach(builder::addNames);
            }
            ViewChange change = builder.build();
            var signature = node.signAsListed(change);
            final var viewChange = SignedViewChange.newBuilder()
                                                   .setChange(change)
                                                   .setSignature(signature.toSig())
                                                   .build();
            if (!view.initiate(viewChange)) {
                return; // tried again, as it still has to vote
            }
            vote.set(change);
            attempt.set(change.getAttempt() + 1);
            log.trace("View change vote: {} joins: {} leaves: {} on: {}", currentView(), change.getJoinsCount(),
                      change.getLeavesCount(), node.getId());
        });
    }

    /**
     * The members hear of a change at different times, and would vote for different ones if they voted at once. So the vote
     * waits for the accused to answer, and until no join and no shunning has come for a while. These can go on for ever: of
     * members that are accused again and again and answer in time, or of one new joiner after the other. So all this
     * together has an end. It is counted from the first time that the vote waited. That the time to answer is over shows
     * when this is asked next, and the quiet after it is counted from there. Who may answer still is not left out.
     * <p>
     * It is for a member that may vote and knows of a change. Any other one does not wait. If it may vote and hears of a
     * change, it waits from then on, and votes unless the view is installed before.
     *
     * @return the rounds until this is to be asked again, or 0 if the vote does not wait
     */
    private long roundsToWait() {
        final var wait = roundsToSettle();
        // Then the vote is on what there is. Not on a view without a change, nor without one that may be just coming back
        return wait > 0 || knowsOfChange() ? wait : view.roundsUntilLeaving();
    }

    private long roundsToSettle() {
        final long round = view.currentRound();
        final var now = System.nanoTime();
        final var joined = joins.isEmpty() ? 0 : lastJoinRound.get() + JOIN_QUIESCENCE_ROUNDS - round;
        final var shunned = view.streamShunned().findAny().isEmpty() ? 0
                            : Math.max(lastShunnedRound.get() + SHUN_QUIESCENCE_ROUNDS - round,
                                       now - lastShunnedAt < params.quietTime().toNanos() ? 1 : 0);
        final var quiet = Math.max(joined, shunned);
        final var rebuttals = view.hasPendingRebuttals();
        if (!rebuttals && quiet <= 0) {
            return 0;
        }

        final var rounds = roundsForAnswers();
        final var nanos = 2 * params.rebuttalTime().toNanos();
        var since = waiting.get();
        if (since == null) {
            since = new Wait(now, round, null);
        }
        if (since.answered == null && round - since.round >= rounds && now - since.nanos >= nanos) {
            since = new Wait(since.nanos, since.round, new Wait(now, round, null));
        }
        waiting.set(since);
        // Then as much as both the last join and the last shunning may take
        final var left = since.answered == null ? Math.max(1, since.round + rounds - round)
                                                : Math.max(since.answered.round + JOIN_QUIESCENCE_ROUNDS
                                                           + SHUN_QUIESCENCE_ROUNDS - round,
                                                           now - since.answered.nanos < params.quietTime().toNanos() ? 1 : 0);
        final var wait = rebuttals && since.answered == null ? 1 : Math.clamp(quiet, 0, Math.max(0, left));
        log.debug("The vote waits: {} for rebuttals: {} joins: {} shunned: {} at most: {} view: {} on: {}", wait,
                  rebuttals, joined, shunned, left, currentView(), node.getId());
        return wait;
    }

    /**
     * A joiner has a note for the view it is in only once it has heard of that view, and it may die before. Until then the
     * note that it joined with says where to reach it, and is what an accusation of it is about.
     *
     * @return whether the member has joined with this note, and has not been heard since
     */
    boolean isOfJoin(NoteWrapper note) {
        var as = admitted.get(note.getId());
        return as != null && as.from.equals(note.currentView()) && note.getMask().cardinality() == as.majority
        && note.getMask().length() <= as.rings;
    }

    /**
     * Atomically install the new view and capture result for post-lock completion.
     * This method must be called inside the write lock and performs all consensus-critical operations.
     * The returned InstallResult can then be passed to {@link #completeInstall(InstallResult)}
     * to execute post-lock work without holding the lock.
     *
     * @param ballot the view change ballot
     * @return InstallResult capturing state for post-lock completion
     */
    InstallResult installCore(Ballot ballot) {
        // Two-generation join tracking: members need TWO view change cycles to fully stabilize
        // before serving as observers. This prevents circular dependencies during rapid batch joins.
        //
        // Deterministic approach: derive join generations from ballot history so ALL nodes
        // (regardless of when they joined) have the same understanding of member stability.

        log.info("Before generational shift - recentJoins: {} previousRecentJoins: {} previousBallotJoining: {} on: {}",
                 recentJoins.size(), previousRecentJoins.size(), previousBallotJoining.size(), node.getId());

        // Generation N-2: Clear previousRecentJoins (had 2 cycles, now fully stable)
        previousRecentJoins.clear();
        // Generation N-1: Populate from saved previous ballot (had 1 cycle, needs 1 more)
        previousRecentJoins.addAll(previousBallotJoining);

        // Generation N: Populate recentJoins from current ballot (just joining now)
        recentJoins.clear();
        recentJoins.addAll(ballot.joining());

        // Save current ballot for next view change
        previousBallotJoining.clear();
        previousBallotJoining.addAll(ballot.joining());

        log.info("After generational shift - recentJoins: {} previousRecentJoins: {} ballot.joining: {} on: {}",
                 recentJoins.size(), previousRecentJoins.size(), ballot.joining().size(), node.getId());

        // The circle of life
        var previousView = currentView.get();
        final var previous = chained; // now, as stop() can reset it while the view is installed
        // Before the members and their notes change. If those stay the same, this view was made for the runs that differ,
        // whether it lists them or not. Else a run that this view does not list yet is a reason for the next one
        final var anew = ballot.leaving().isEmpty() && ballot.joining().isEmpty()
                         ? hasOtherRun().collect(Collectors.toCollection(HashSet::new)) : new HashSet<Digest>();
        ballot.observers()
              .stream()
              .filter(next -> previous.listed(next.id()) != null && !previous.listed(next.id()).run().equals(next.run()))
              .map(Observing::id)
              .forEach(anew::add);

        log.debug("View change: {}, pending: {} joining: {} leaving: {} local joins: {} leaving: {} on: {}",
                  previousView, pendingJoins.size(), ballot.joining.size(), ballot.leaving.size(), joins.size(),
                  context.offlineCount(), node.getId());
        ballot.leaving.forEach(view::remove);

        final var seedSet = context.sample(params.maximumTxfr(), Entropy.bitsStream(), node.getId())
                                   .stream()
                                   .filter(p -> p != null && p.note != null)
                                   .map(p -> p.note.getWrapped())
                                   .collect(Collectors.toSet());

        var unheard = new HashMap<Digest, Admitted>();
        admitted.forEach((id, as) -> {
            var member = context.getMember(id);
            if (member != null && (member.getNote() == null || isOfJoin(member.getNote()))) {
                unheard.put(id, as);
            }
        });
        ballot.joining().forEach(id -> unheard.put(id, new Admitted(previous.link(), context.getRingCount(), context.majority())));
        admitted = Map.copyOf(unheard);
        context.rebalance(context.size() + ballot.joining.size());
        var joining = new ArrayList<SelfAddressingIdentifier>();
        var pending = new ArrayList<PendingJoin>();
        for (var id : ballot.joining()) {
            // All that install the ballot install the same view, whether the note of the joiner has come here or not
            view.admit(id);
            joining.add(new SelfAddressingIdentifier(id));
            var note = joins.remove(id);
            if (note == null) {
                log.info("Joining without a note here yet: {} on: {}", id, node.getId());
            } else {
                view.addToView(note);
                // or one of them that is never heard of again would keep the others from knowing the view
                seedSet.add(note.getWrapped());
            }
            if (metrics != null) {
                metrics.recordJoin();
            }
            var waiting = pendingJoins.remove(id);
            if (waiting != null) {
                pending.add(waiting);
            }
        }
        // Those that are left came too late for the ballot. Their notes are of the view before: nobody takes them from
        // this member now, and a vote for them would not be that of the others. They ask again, with a note for this view
        joins.clear();
        var late = List.copyOf(pendingJoins.values());
        pendingJoins.clear();

        final var installed = HexBloom.construct(context.memberCount(), context.allMembers().map(Participant::getId),
                                                 view.bootstrapView(), params.crowns());
        // stop() resets the live identifier and link without the view lock, so what was installed is passed on, not re-read
        final var installedView = installed.compactWrapped();
        final var installedAs = previous.next(installedView, ballot.observers());
        chained = installedAs;
        installedAt = System.nanoTime();
        installedIn = view.currentRound();
        installedAfter = previous.link();
        setDiadem(installed);
        listedAnew.keySet().removeIf(id -> installedAs.listed(id) == null);
        anew.stream().filter(id -> installedAs.listed(id) != null).forEach(id -> listedAnew.put(id, view.currentRound()));
        final var listed = installedAs.listed(node.getId());
        node.keep(listed == null ? null : listed.seal());
        silent = !knows();
        attempt.set(0);
        if (view.streamShunned().findAny().isPresent()) {
            shunnedNow(); // this view keeps them, and their notes for it take a while
            view.keepShunned();
        }
        // After the view is set, as this makes the note of this member for it. The others ignore a note for another view,
        // and accuse the epoch of the last one they took. This member would not know that epoch, and could not rebut
        view.reset();

        // Announced here, under the lock, so that listeners see installs in order. Delivery is asynchronous
        if (!installedView.equals(previousView)) { // else it has the same members, and only lists its observers anew
            view.notifyListeners(installedView, joining, ballot.leaving);
        }

        return new InstallResult(previousView, installedView, installed, installedAs, joining,
                                 ballot.leaving, seedSet, pending, late);
    }

    /**
     * Complete the view installation by executing post-lock work.
     * This executes pending join callbacks outside the write lock. The listeners have already been notified, by
     * {@link #installCore(Ballot)}.
     *
     * @param result the InstallResult from {@link #installCore(Ballot)}
     */
    void completeInstall(InstallResult result) {
        // Complete all pending joins
        result.pendingCallbacks().forEach(r -> {
            try {
                r.joined(result.diadem(), result.chained(), result.seedSet());
            } catch (Throwable t) {
                log.error("Exception in pending join on: {}", node.getId(), t);
            }
        });
        view.installed(result.joining());
        result.refused().forEach(r -> refuse(r, new StatusRuntimeException(Status.OUT_OF_RANGE.withDescription(
        "View: %s is now: %s".formatted(result.previousView(), result.currentView())))));

        if (metrics != null) {
            metrics.recordViewChange();
        }

        log.info(
        "Installed view: {} -> {} crown: {} for context: {} cardinality: {} count: {} pending: {} leaving: {} joining: {} on: {}",
        result.previousView(), result.currentView(), result.diadem().compactWrapped(), context.getId(), cardinality(),
        context.allMembers().count(), result.pendingCallbacks().size(), result.leaving().size(), result.joining().size(), node.getId());
    }

    /**
     * Install the new view. This is a convenience method that calls {@link #installCore(Ballot)}
     * followed by {@link #completeInstall(InstallResult)} for backward compatibility.
     * The caller is responsible for ensuring installCore() is called inside the write lock.
     *
     * @param ballot the view change ballot
     */
    void install(Ballot ballot) {
        var result = installCore(ballot);
        completeInstall(result);
    }

    /** @return whether this member votes on the next view */
    boolean mayVote() {
        if (!isObserver() || silent) {
            return false;
        }
        final var listed = listed(node.getId());
        return listed != null && listed.run().equals(view.run()) && node.holds(listed.seal());
    }

    boolean isObserver(Digest observer) {
        return observers().contains(observer);
    }

    /**
     * Formally join the view. Calculate the HEX-BLOOM crown and view, fail and stop if it does not match currentView
     */
    void join() {
        joinLock.lock();
        try {
            assert context.size() == cardinality();
            if (joined()) {
                return;
            }
            var current = viewId();
            log.info("Joining view: {} cardinality: {} count: {} on: {}", current, cardinality(), context.size(),
                     node.getId());
            var calculated = computeDiademWithCache();

            if (!current.equals(calculated.compactWrapped())) {
                log.error("Crown: {} does not produce view: {} cardinality: {} count: {} on: {}",
                          calculated.compactWrapped(), current, cardinality(), context.size(), node.getId());
                view.stop();
                throw new IllegalStateException("Invalid crown");
            }
            setDiadem(calculated);
            view.notifyListeners(calculated.compactWrapped(), context.allMembers()
                                        .filter(java.util.Objects::nonNull)
                                        .map(Participant::getIdentifier)
                                        .toList(),
                                 Collections.emptyList());

            view.scheduleViewChange();

            if (metrics != null) {
                metrics.recordViewChange();
            }
            log.info("Joined view: {} cardinality: {} count: {} on: {}", current, cardinality(), context.size(),
                     node.getId());
            onJoined.complete(null);
        } finally {
            joinLock.unlock();
        }
    }

    void join(Join join, Digest from, StreamObserver<JoinResponse> responseObserver, long startNanos) {
        final var joinView = Digest.from(join.getView());
        log.info("ViewManagement.join() called from: {} joinView: {} joined: {} on: {}",
                 from, joinView, joined(), node.getId());

        if (!takesPart()) {
            log.warn("ViewManagement.join() NOT JOINED - rejecting from: {} on: {}", from, node.getId());
            responseObserver.onError(new StatusRuntimeException(Status.OUT_OF_RANGE.withDescription(
            "Not joined, reseed to get joined observers: %s from: %s on: %s".formatted(joinView, from, node.getId()))));
            return;
        }

        var note = new NoteWrapper(join.getNote(), digestAlgo);
        if (!from.equals(note.getId())) {
            log.warn("ViewManagement.join() NOTE ID MISMATCH - from: {} claiming: {} on: {}", from, note.getId(), node.getId());
            responseObserver.onError(
            new StatusRuntimeException(Status.INVALID_ARGUMENT.withDescription("Member does not match note")));
            return;
        }

        if (!view.validate(note.getIdentifier())) {
            log.warn("ViewManagement.join() INVALID IDENTIFIER - from: {} identifier: {} on: {}", from, note.getIdentifier(), node.getId());
            responseObserver.onError(
            new StatusRuntimeException(Status.INVALID_ARGUMENT.withDescription("Invalid identifier")));
            return;
        }

        // Without the lock, and again under it. While a view is installed this may refuse one that it is about to let in,
        // which then asks again
        if (!observers.contains(node.getId()) && !hasLetIn(from, joinView)) {
            log.warn("ViewManagement.join() NOT OBSERVER (early check) - redirecting from: {} on: {}", from, node.getId());
            responseObserver.onError(new StatusRuntimeException(
                Status.OUT_OF_RANGE.withDescription("Not observer, reseed to get current observers")));
            return;
        }

        try {
            view.meet(note, join.getKeys());
        } catch (StatusRuntimeException e) {
            responseObserver.onError(e);
            return;
        }
        if (!view.verify(note)) {
            log.warn("ViewManagement.join() INVALID SIGNATURE - rejecting from: {} on: {}", from, node.getId());
            responseObserver.onError(
            new StatusRuntimeException(Status.INVALID_ARGUMENT.withDescription("Invalid signature")));
            return;
        }

        log.info("ViewManagement.join() passed pre-checks, entering stable() from: {} on: {}", from, node.getId());
        try {
            view.stable(() -> {
                if (out) { // since the check above
                    responseObserver.onError(new StatusRuntimeException(
                    Status.OUT_OF_RANGE.withDescription("No member any more, reseed to get current observers")));
                    return;
                }
                var thisView = currentView();
                log.info("ViewManagement.join() inside stable() from: {} thisView: {} joinView: {} contains: {} isObserver: {} on: {}",
                         from, thisView, joinView, contains(from), observers.contains(node.getId()), node.getId());

                final var member = contains(from);
                if (member && !thisView.equals(joinView)
                && (!recentJoins.contains(from) || view.hasPassed(2, installedAt, installedIn))) {
                    // To the member, an answer for another view than the one it asked for says that it was let in there.
                    // Later on some may have said that it is to leave that one, and it has to ask for it
                    responseObserver.onError(new StatusRuntimeException(
                    Status.OUT_OF_RANGE.withDescription("View: " + joinView + " does not match: " + thisView)));
                    return;
                }
                if (!observers.contains(node.getId()) && !hasLetIn(from, joinView)) {
                    log.warn("ViewManagement.join() NOT OBSERVER (re-check) - rejecting from: {} on: {}", from, node.getId());
                    responseObserver.onError(new StatusRuntimeException(
                        Status.OUT_OF_RANGE.withDescription("Not observer, reseed to get current observers")));
                    return;
                }
                if (member && observers.contains(node.getId()) && !mayVote() && canChangeWithout(from)) {
                    // It may have said that the member is to leave
                    responseObserver.onError(new StatusRuntimeException(
                    Status.FAILED_PRECONDITION.withDescription("Does not know what it has voted for")));
                    return;
                }
                if (member && !view.takesBack(note, hasLetIn(from, joinView))) {
                    // Not one of the joins: a ballot would let it in and leave it out. The next view refuses the call, and
                    // then the member asks to join that one
                    log.info("ViewManagement.join() IS TO LEAVE - waits for the next view from: {} on: {}", from,
                             node.getId());
                    await(from, thisView, responseObserver, startNanos);
                    return;
                }
                if (contains(from)) {
                    log.info("ViewManagement.join() ALREADY MEMBER - returning current view from: {} on: {}", from, node.getId());

                    // Check for orphaned callback in pendingJoins
                    // Race: Node was added to view via ballot BEFORE its join() arrived
                    // Observer registered callback, view changed, node added, then join() arrived late
                    // Without this check, the callback would never fire, blocking tests waiting for join confirmation
                    var callback = pendingJoins.remove(from);
                    if (callback != null) {
                        log.info("ViewManagement.join() invoking orphaned callback for already-member: {} on: {}", from, node.getId());
                        try {
                            callback.joined(diadem.get(), chained, context.sample(params.maximumTxfr(), Entropy.bitsStream(), node.getId())
                                                  .stream()
                                                  .filter(p -> p != null && p.note != null)
                                                  .map(p -> p.note.getWrapped())
                                                  .toList());
                        } catch (Throwable t) {
                            log.debug("Failed to invoke orphaned callback for: {} on: {}", from, node.getId(), t);
                        }
                    }
                    // The one that asks now waits for an answer to this call
                    try {
                        joined(diadem.get(), chained, context.sample(params.maximumTxfr(), Entropy.bitsStream(), node.getId())
                                      .stream()
                                      .filter(p -> p != null && p.note != null)
                                      .map(p -> p.note.getWrapped())
                                      .toList(), from, responseObserver, startNanos);
                    } catch (Throwable t) {
                        // Race condition: member joined during view change, then retried join() before getting confirmation
                        // By the time retry enters stable(), member is already in new view
                        // responseObserver may already be closed/completed/timed out - log and investigate
                        log.warn("CRITICAL: Could not send already-member Gateway to: {} on: {} - exception:", from, node.getId(), t);
                    }
                    return;
                }

                if (!thisView.equals(joinView)) {
                    log.warn("ViewManagement.join() VIEW MISMATCH - expected: {} got: {} from: {} on: {}",
                             thisView, joinView, from, node.getId());
                    responseObserver.onError(new StatusRuntimeException(
                    Status.OUT_OF_RANGE.withDescription("View: " + joinView + " does not match: " + thisView)));
                    return;
                }
                // The others take a join only with a note for this view. If they could not hold the note of one that the
                // observers admit, they would install another view
                if (!thisView.equals(note.currentView())) {
                    log.warn("ViewManagement.join() NOTE OF ANOTHER VIEW - expected: {} got: {} from: {} on: {}",
                             thisView, note.currentView(), from, node.getId());
                    responseObserver.onError(new StatusRuntimeException(Status.OUT_OF_RANGE.withDescription(
                    "View of note: " + note.currentView() + " does not match: " + thisView)));
                    return;
                }
                if (!View.isValidMask(note.getMask(), context)) {
                    log.warn(
                    "Invalid join mask: {} majority: {} from member: {} view: {}  context: {} cardinality: {} on: {}",
                    note.getMask(), context.majority(), from, thisView, context.getId(), cardinality(), node.getId());
                    responseObserver.onError(
                    new StatusRuntimeException(Status.INVALID_ARGUMENT.withDescription("Invalid mask")));
                    return;
                }
            if (!await(from, thisView, responseObserver, startNanos)) {
                return;
            }
            addJoin(note);
            log.info("ViewManagement.join() member pending, broadcasting enjoin from: {} on: {}", from, node.getId());

            // Broadcast enjoin to all observers with majority acknowledgment
            // The view change is scheduled AFTER majority acknowledgment to ensure
            // join propagation before ballot creation, preventing ballot divergence
            var observerMembers = observers.stream()
                                           .map(context::getMember)
                                           .filter(m -> m != null && context.isActive(m))
                                           .toList();
            int majority = (observerMembers.size() / 2) + 1;
            log.info("ViewManagement.join() broadcasting enjoin from: {} to {} observers (majority: {}) on: {}",
                     from, observerMembers.size(), majority, node.getId());

            // Stabilization window for join synchronization:
            // - Need enough time for gossip to propagate ALL concurrent joins across observers
            // - Multiple gossip exchanges ensure Bloom filter reconciliation of joins map

            var enjoining = new SliceIterator<>("Enjoining[%s:%s]".formatted(currentView(), from), node,
                                                observerMembers, view.comm, scheduler, majority);
            enjoining.iterate(
                // onMajority: Schedule view change only AFTER majority of observers have acknowledged the join
                // Use stabilization window to allow gossip to synchronize ALL pending joins before ballot creation
                () -> {
                    log.info("ViewManagement.join() majority acknowledgment received for: {} on: {}", from, node.getId());
                    if (!view.isViewChangeScheduledOrOngoing()) {
                        view.scheduleViewChange(delayOf(JOIN_QUIESCENCE_ROUNDS));
                    }
                },
                t -> {
                    t.enjoin(join);
                    return Boolean.TRUE; // enjoin returns nothing, so report that the call was made
                },
                (result, tally, _, _) -> {
                    // Count successful enjoin calls (no exception = success)
                    if (result.isPresent()) {
                        tally.incrementAndGet();
                    }
                    return true; // Continue iteration
                },
                () -> log.trace("ViewManagement.join() enjoin broadcast completed for: {} on: {}", from, node.getId()),
                Duration.ofMillis(1),
                () -> {
                    // failedMajority: Still schedule view change with same stabilization window
                    log.warn("ViewManagement.join() failed to get majority acknowledgment for: {} on: {}", from, node.getId());
                    if (!view.isViewChangeScheduledOrOngoing()) {
                        view.scheduleViewChange(delayOf(JOIN_QUIESCENCE_ROUNDS));
                    }
                }
            );
            log.info("ViewManagement.join() enjoin broadcast started for: {} on: {}", from, node.getId());
        });
        } catch (Throwable t) {
            log.error("ViewManagement.join() EXCEPTION in stable() from: {} on: {}", from, node.getId(), t);
            throw t;
        }
    }

    /**
     * Keep the call until the next view answers or refuses it
     *
     * @return false if it was refused at once
     */
    private boolean await(Digest from, Digest thisView, StreamObserver<JoinResponse> responseObserver, long startNanos) {
        if (pendingJoins.size() >= params.maxPending() && !pendingJoins.containsKey(from)) { // it has a place already
            log.warn("ViewManagement.join() QUEUE FULL - pendingJoins: {} max: {} from: {} on: {}",
                     pendingJoins.size(), params.maxPending(), from, node.getId());
            responseObserver.onError(
            new StatusRuntimeException(Status.RESOURCE_EXHAUSTED.withDescription("No room at the inn")));
            return false;
        }

        // Phase 1: Send immediate acknowledgment (best-effort, not critical)
        var ack = JoinAcknowledgment.newBuilder()
                                    .setView(thisView.toDigeste())
                                    .setEstimatedWaitTimeMs(estimateViewChangeTime())
                                    .setJoinSequenceNumber(pendingJoins.size())
                                    .build();
        try {
            log.info("ViewManagement.join() sending acknowledgment to: {} on: {}", from, node.getId());
            responseObserver.onNext(JoinResponse.newBuilder().setAck(ack).build());
            log.info("ViewManagement.join() acknowledgment sent to: {} queue position: {} on: {}",
                     from, ack.getJoinSequenceNumber(), node.getId());
        } catch (Throwable t) {
            // Log but don't abort - acknowledgment is optional, Gateway delivery is critical
            log.warn("ViewManagement.join() could not send acknowledgment to: {} on: {} (continuing)", from, node.getId(), t);
        }

        // Phase 2: Register Gateway callback
        log.info("ViewManagement.join() registering Gateway callback for: {} on: {}", from, node.getId());
        // The last call is the one that the member still waits for
        var pending = new PendingJoin() {
            @Override
            public void joined(HexBloom installedDiadem, Chained chained, Collection<SignedNote> seeds) {
                log.info("Gateway established for: {} view: {}  context: {} cardinality: {} on: {}", from,
                         installedDiadem.compactWrapped(), context.getId(), cardinality(), node.getId());
                ViewManagement.this.joined(installedDiadem, chained, seeds, from, responseObserver, startNanos);
            }

            @Override
            public void refused(StatusRuntimeException reason) {
                responseObserver.onError(reason);
            }
        };
        var before = pendingJoins.put(from, pending);
        if (before != null) {
            refuse(before, new StatusRuntimeException(Status.ABORTED.withDescription("The member has asked again")));
        }
        if (!view.started.get() && pendingJoins.remove(from, pending)) {
            refuse(pending, new StatusRuntimeException(Status.UNAVAILABLE.withDescription("The view is stopped")));
            return false;
        }
        return true;
    }

    BiConsumer<? super Bound, ? super Throwable> join(Duration duration, long startNanos) {
        return (bound, t) -> {
            if (t != null) {
                log.error("Failed to join view on: {}", node.getId(), t);
                view.stop();
                return;
            }
            Threads.start(scheduler, Utils.wrapped(() -> {
                view.viewChange(() -> {
                    if (!view.started.get()) {
                        return;
                    }
                    final var hex = bound.view();
                    var oldView = currentView.get();

                    log.info("GATEWAY VIEW CHANGE: {} -> {} cardinality: {} (join) context: {} on: {}",
                             oldView, hex.compact(), hex.getCardinality(), context.getId(), node.getId());
                    log.debug("Rebalancing to cardinality: {} (join) for: {} context: {} on: {}", hex.getCardinality(),
                              hex.compact(), context.getId(), node.getId());
                    context.rebalance(hex.getCardinality());
                    context.activate(node);
                    diadem.set(hex);
                    currentView.set(hex.compact());
                    chained = bound.chained();
                    view.recall();

                    bound.successors().forEach(view::addToView);
                    bound.initialSeedSet().forEach(view::addToView);

                    view.reset();

                    context.allMembers().forEach(view::stopRebuttalTimer);

                    view.schedule(duration);

                    if (metrics != null && startNanos > 0) {
                        metrics.recordJoinDuration(System.nanoTime() - startNanos);
                    }

                    view.introduced();
                    log.debug("Currently joining view: {} seeds: {} cardinality: {} count: {} on: {}",
                              currentView.get(), bound.successors().size(), cardinality(), context.size(),
                              node.getId());
                    if (context.size() == cardinality()) {
                        join();
                    } else {
                        //                        populate(new ArrayList<>(context.activeMembers()));
                    }
                });
                if (!view.started.get()) {
                    return;
                }
                view.keep(Stream.concat(bound.successors().stream(), bound.initialSeedSet().stream())
                                .map(NoteWrapper::getIdentifier)
                                .collect(Collectors.toSet()));
            }, log));
        };
    }

    void joinUpdatesFor(BloomFilter<Digest> joinBff, Builder builder) {
        joins.values()
             .stream()
             .filter(note -> !joinBff.contains(note.getHash()))
             .forEach(note -> builder.addJoins(note.getWrapped()));
    }

    /** @return the ids of those that asked to join the current view */
    Set<Digest> joins() {
        return Set.copyOf(joins.keySet());
    }

    Digest origin() {
        return chained.origin();
    }

    long height() {
        return chained.height();
    }

    /** @return how the current view lists the observer, or null if it is none */
    Observing listed(Digest observer) {
        return chained.listed(observer);
    }

    /** @return the ballot for these changes, with the observers of the view that they make as this member knows them */
    Ballot ballot(List<Digest> leaving, List<Digest> joining) {
        return ballot(leaving, joining, id -> null);
    }

    /** @param agreed - how others list an observer, or null if they do not say */
    private Ballot ballot(List<Digest> leaving, List<Digest> joining, Function<Digest, Observing> agreed) {
        final var next = observersOf(leaving, joining).stream().sorted().map(id -> {
            var others = agreed.apply(id);
            var seal = others == null || others.seal() == null ? lastOf(id) : others.seal();
            return new Observing(id, seal, others == null ? runOf(id) : others.run());
        }).toList();
        return new Ballot(currentView(), leaving, joining, next, digestAlgo);
    }

    /**
     * The ballot for these changes, that all make who have the same votes. For each observer it has the last keys that
     * more of the voters know than can be faulty, so one of them holds that event, and what is listed is no key that all
     * know to be replaced, nor one that the present view has replaced.
     * A run has to be named by more than can be faulty too, or one liar could list runs that do not exist. If there is no
     * such run, but a majority lists the observer, then the most named one is taken: the observer has given each another
     * one, and all have to come to the same. Else few have voted for a view with this observer, and the member takes the
     * run that it knows
     */
    Ballot agreed(List<Digest> leaving, List<Digest> joining, List<Said> votes) {
        return ballot(leaving, joining, id -> {
            var seals = new HashMap<EstablishmentSeal, Set<Digest>>();
            var runs = new HashMap<ByteString, Set<Digest>>();
            var listing = new HashSet<Digest>();
            votes.forEach(vote -> vote.ballot().observers().stream().filter(o -> o.id().equals(id)).forEach(o -> {
                if (o.seal() != null) {
                    seals.computeIfAbsent(o.seal(), _ -> new HashSet<>()).add(vote.observer);
                }
                listing.add(vote.observer);
                if (!o.run().isEmpty()) {
                    runs.computeIfAbsent(o.run(), _ -> new HashSet<>()).add(vote.observer);
                }
            }));
            final var present = listed(id);
            var last = seals.keySet()
                            .stream()
                            .filter(seal -> present == null || present.seal() == null
                            || seal.sequenceNumber() >= present.seal().sequenceNumber())
                            .filter(seal -> seals.entrySet()
                                                 .stream()
                                                 .filter(e -> follows(id, e.getKey(), seal))
                                                 .flatMap(e -> e.getValue().stream())
                                                 .distinct()
                                                 .count() > context.toleranceLevel())
                            .max(Comparator.comparingLong(EstablishmentSeal::sequenceNumber)
                                           .thenComparing(EstablishmentSeal::digest))
                            .orElse(null);
            var backed = runs.values().stream().anyMatch(by -> by.size() > context.toleranceLevel());
            if (!backed && listing.size() < view.viewMajority()) {
                return new Observing(id, last, runOf(id));
            }
            var run = runs.entrySet()
                          .stream()
                          .max(Comparator.<Map.Entry<ByteString, Set<Digest>>>comparingInt(e -> e.getValue().size())
                                         .thenComparing(Map.Entry::getKey, ByteString.unsignedLexicographicalComparator()))
                          .map(Map.Entry::getKey)
                          .orElse(ByteString.EMPTY);
            return new Observing(id, last, run);
        });
    }

    /** @return whether the event is the other one, or a later one of the same log */
    private boolean follows(Digest member, EstablishmentSeal event, EstablishmentSeal other) {
        return event.equals(other)
        || event.sequenceNumber() > other.sequenceNumber() && view.event(member, event) != null
        && view.event(member, other) != null;
    }

    /** @return the last event with keys of the member that is known here, and not one before that of the current view */
    private EstablishmentSeal lastOf(Digest member) {
        final var last = view.lastEstablishment(member);
        final var listed = listed(member);
        return listed != null && listed.seal() != null
        && (last == null || last.sequenceNumber() < listed.seal().sequenceNumber()) ? listed.seal() : last;
    }

    /** @return the run of the member by its last note, or an empty one if there is none here */
    private ByteString runOf(Digest member) {
        if (member.equals(node.getId())) {
            return view.run();
        }
        final var joining = joins.get(member);
        final var present = context.getMember(member);
        final var note = present != null && present.getNote() != null ? present.getNote() : joining;
        return note == null || note.getRun().size() > ViewVotes.MAX_RUN ? ByteString.EMPTY : note.getRun();
    }

    /** @return the observers of the view that these changes make, as {@link #resetObservers()} finds them */
    private Collection<Digest> observersOf(List<Digest> leaving, List<Digest> joining) {
        final var next = context.allMembers().map(Participant::getId).collect(Collectors.toCollection(HashSet::new));
        leaving.forEach(next::remove);
        next.addAll(joining);
        final var hex = HexBloom.construct(next.size(), next.stream(), view.bootstrapView(), params.crowns());
        final var of = context.bftSubsetOf(next, hex.compact());
        return of.isEmpty() ? Set.of(node.getId()) : of;
    }

    /** @return whether the vote is on the current view, and not on another one that has the same members */
    boolean isOnCurrentView(ViewChange change) {
        return currentView().toDigeste().equals(change.getCurrent());
    }

    /**
     * The next view is without this member. It does not install that, as the view would have this member in it here and not
     * at the others. It stays in the view it is in and says nothing more, as if it had not heard of the votes. To come
     * back it has to join with a new {@link View}, and its application is told so.
     */
    void leave() {
        if (out) {
            return;
        }
        out = true;
        log.warn("Voted out of: {} on: {}", currentView(), node.getId());
        vote.set(null);
        nextBallot.set(null);
        joins.clear();
        pendingJoins.keySet().forEach(id -> {
            var waiting = pendingJoins.remove(id);
            if (waiting != null) {
                refuse(waiting, new StatusRuntimeException(Status.OUT_OF_RANGE.withDescription("No member any more")));
            }
        });
        view.tellVotedOut();
    }

    /**
     * The observers that a member has asked may have had no place for it, and yet it came in by one that had. When it asks
     * again, whoever has installed the view with it answers, observer or not: those of this view may all have joined with
     * it, and wait for the same answers. In a view that it names itself only the observers know whether they have voted to
     * leave it out.
     *
     * @return whether the member came in with the present view, and names the one before, that it asked to join
     */
    private boolean hasLetIn(Digest member, Digest asked) {
        return recentJoins.contains(member) && asked.equals(installedAfter);
    }

    /** @return whether this member has joined, and has not been voted out since */
    boolean takesPart() {
        return joined() && !out;
    }

    boolean joined() {
        return onJoined.isDone() && !onJoined.isCompletedExceptionally();
    }

    /**
     * The votes can come before the join they are for. Those that have installed the view do not gossip with this member
     * any more, so it may never hear of the join, and goes by the votes
     *
     * @return whether this member knows of something that the next view would change, or that a majority has voted for one
     */
    boolean awaitsChange() {
        return context.offlineCount() > 0 || !joins.isEmpty() || nextBallot.get() != null || listsAnew()
        || view.hasMajorityObservations(false);
    }

    /**
     * start a view change if there are any offline members or joining members
     */
    void maybeViewChange() {
        // Remove the timer that triggered this call from View's timers map
        // This allows isViewChangeScheduledOrOngoing() to correctly return false
        // when checking if we should schedule another view change
        view.removeTimer("Scheduled View Change");
        log.trace("maybeViewChange() called: joined={} bootstrap={} contextSize={} joinsSize={} offlineCount={} isObserver={} on: {}",
                  joined(), bootstrap, context.size(), joins.size(), context.offlineCount(), isObserver(), node.getId());
        if (!takesPart()) {
            return;
        }
        if (bootstrap && context.size() == 1 && joins.size() < context.getRingCount() - 1) {
            log.trace("Cannot form cluster: {} with: {} members, required >= {}} on: {}", currentView(),
                      joins.size() + context.size(), context.getRingCount(), node.getId());
            if (!view.isViewChangeScheduledOrOngoing()) {
                view.scheduleViewChange();
            }
            return;
        } else if (!bootstrap) {
            // Finalizing takes this many votes (see View.finalizeViewChange). A view that has shrunk below its ring
            // count still changes while it holds that many, as any two such sets of its members overlap.
            final var quorum = View.viewMajority(context.getRingCount(), context.toleranceLevel());
            if (context.size() < quorum) {
                log.trace("Cannot initiate view change: {} with: {} members, required >= {}} on: {}", currentView(),
                          joins.size() + context.size(), quorum, node.getId());
                if (!view.isViewChangeScheduledOrOngoing()) {
                    view.scheduleViewChange();
                }
                return;
            }
        }
        var change = awaitsChange();
        if (!change) {
            waiting.set(null);
        }
        // Non-observers with pending changes should also initiate view change
        // They schedule finalizeViewChange() and wait for observations from observers
        // hasAnyObservations = non-observer has received at least one observation
        var hasAnyObservations = !view.isObservationsEmpty();
        var shouldChange = isObserver() || view.hasMajorityObservations(bootstrap) ||
                           (change && hasAnyObservations);
        log.trace("maybeViewChange decision: change={} shouldChange={} hasMajorityObs={} hasAnyObs={} isObs={} view={} on: {}",
                  change, shouldChange, view.hasMajorityObservations(bootstrap), hasAnyObservations, isObserver(), currentView(), node.getId());
        if (change && shouldChange) {
            initiateViewChange();
        } else {
            view.awaitVoters(change);
            if (!view.isViewChangeScheduledOrOngoing()) {
                view.scheduleViewChange();
            }
        }
    }

    Set<Digest> observers() {
        return observers;
    }

    List<Digest> observersList() {
        return observers().stream().toList();
    }

    /**
     * Returns the current observer version. Version increments each time
     * the observer set is recalculated (via resetObservers).
     * Used for stale snapshot detection in lock-free read paths.
     *
     * @return monotonically increasing version number
     */
    long getObserverVersion() {
        return observerVersion.get();
    }

    JoinGossip.Builder processJoins(BloomFilter<Digest> bff) {
        JoinGossip.Builder builder = JoinGossip.newBuilder();

        // Add all updates that this view has that aren't reflected in the inbound bff
        offeredJoins().filter(note -> !bff.contains(note.getHash())).forEach(n -> builder.addUpdates(n.getWrapped()));
        return builder;
    }

    Stream<NoteWrapper> offeredJoins() {
        return joins.values().stream();
    }

    /**
     * Process the inbound joins from the gossip. Reconcile the differences between the view's state and the digests of
     * the gossip. Update the reply with the list of digests the view requires, as well as proposed updates based on the
     * inbound digests that the view has more recent information
     *
     * @param bff
     * @param p
     */
    JoinGossip processJoins(BloomFilter<Digest> bff, double p) {
        JoinGossip.Builder builder = processJoins(bff);
        builder.setBff(getJoinsBff(Entropy.nextSecureLong(), p).toBff());
        JoinGossip gossip = builder.build();
        if (builder.getUpdatesCount() != 0) {
            log.trace("process joins produced updates: {} on: {}", builder.getUpdatesCount(), node.getId());
        }
        return gossip;
    }

    HexBloom resetBootstrapView() {
        final var hex = new HexBloom(view.bootstrapView(), params.crowns());
        chained = new Chained(digestAlgo.getOrigin(), 0, digestAlgo.getOrigin(), List.of());
        setDiadem(hex);
        return hex;
    }

    Redirect seed(Registration registration, Digest from) {
        final var requestView = Digest.from(registration.getView());
        log.info("ViewManagement.seed() called from: {} requestView: {} joined: {} on: {}",
                 from, requestView, joined(), node.getId());

        if (!takesPart()) {
            log.info("Seed request from: {} rejected — not yet joined on: {}", from, node.getId());
            throw new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription(out ? "No member any more" : "Not yet joined"));
        }
        if (!bootstrapView.equals(requestView)) {
            log.warn("ViewManagement.seed() INVALID BOOTSTRAP VIEW - expected: {} got: {} from: {} on: {}",
                     bootstrapView, requestView, from, node.getId());
            return Redirect.getDefaultInstance();
        }
        var note = new NoteWrapper(registration.getNote(), digestAlgo);
        if (!from.equals(note.getId())) {
            log.warn("ViewManagement.seed() INVALID NOTE ID - from: {} claiming: {} on: {}",
                     from, note.getId(), node.getId());
            return Redirect.getDefaultInstance();
        }
        if (!view.validate(note.getIdentifier())) {
            log.warn("ViewManagement.seed() INVALID IDENTIFIER - from: {} identifier: {} on: {}",
                     from, note.getIdentifier(), node.getId());
            return Redirect.getDefaultInstance();
        }
        log.info("ViewManagement.seed() passed all checks, entering stable() from: {} on: {}", from, node.getId());
        return view.stable(() -> {
            var newMember = view.new Participant(note.getId());

            // Multi-tier stability filtering for introductions:
            // Tier 1 (most stable): Exclude both current AND previous generation joins
            // Tier 2 (moderately stable): Exclude only current generation joins
            // Tier 3 (conditional fallback): Use batch members ONLY if safe (bootstrap or small batch)
            // Reject with RESOURCE_EXHAUSTED if large batch with no stable observers (prevents circular dependency).

            var candidateObservers = observers
                                              .stream()
                                              .filter(id -> !id.equals(newMember.getId()))
                                              .filter(id -> {
                                                  var observer = context.getMember(id);
                                                  // A member has to hear also from those that may want it to leave
                                                  return observer != null && observer.getNote() != null
                                                  && (context.isActive(observer)
                                                  || context.isMember(from) && view.isSilent(id));
                                              })
                                              .collect(Collectors.toList());
            // Not the same few each time: a joiner that asks again is to be introduced to others
            Entropy.secureShuffle(candidateObservers);

            // Tier 1: Most stable - exclude both generations
            var tier1 = candidateObservers.stream()
                                          .filter(id -> !recentJoins.contains(id) && !previousRecentJoins.contains(id))
                                          .toList();

            // Tier 2: Moderately stable - exclude only current generation
            var tier2 = candidateObservers.stream()
                                          .filter(id -> !recentJoins.contains(id))
                                          .toList();

            // Three-tier observer selection with conditional batch fallback
            // Use batch members only if batch is small or mixed with stable observers
            // Reject large batches with no stable observers to prevent circular dependency deadlock
            // A joiner needs a quorum of them to answer, so one for each ring lets a minority fail
            final int TARGET_INTRODUCTIONS = Math.max(3, context.getRingCount());
            List<Digest> selectedObservers = new ArrayList<>();
            String tierUsed;

            // Tier 1: Fully stable (excludes both generations)
            selectedObservers.addAll(tier1);

            // Tier 2: Moderately stable (excludes current generation, includes previous)
            if (selectedObservers.size() < TARGET_INTRODUCTIONS && !tier2.isEmpty()) {
                tier2.stream()
                     .filter(id -> !selectedObservers.contains(id))
                     .limit(TARGET_INTRODUCTIONS - selectedObservers.size())
                     .forEach(selectedObservers::add);
            }

            // Tier 2.5: Carefully add from recentJoins if we don't have enough introductions
            // This is safe because:
            // 1. We're only adding 1-2 batch members to mix with stable observers
            // 2. Joining node will contact multiple observers, not rely solely on batch members
            // 3. Prevents single point of failure when tier1+tier2 has < TARGET_INTRODUCTIONS
            if (selectedObservers.size() < TARGET_INTRODUCTIONS) {
                int needed = TARGET_INTRODUCTIONS - selectedObservers.size();
                candidateObservers.stream()
                                 .filter(id -> recentJoins.contains(id))  // Only from recentJoins
                                 .filter(id -> !selectedObservers.contains(id))  // Not already selected
                                 .limit(needed)
                                 .forEach(selectedObservers::add);
                log.debug("ViewManagement.seed() tier 2.5: added {} from recentJoins to reach target from: {} on: {}",
                          Math.min(needed, recentJoins.size()), from, node.getId());
            }

            // Tier 3: Batch members (recentJoins) - conditional fallback
            // Only use batch members if either:
            // 1. Batch is small (bootstrap scenario - early batch members safe to use)
            // 2. At least SOME stable observers exist (mixed with batch is OK)
            //
            // Reject if ALL of these are true (deadlock risk):
            // - No stable observers (tier1 + tier2 empty)
            // - Batch is large (> 50% of total observers)
            // - Multiple observers exist (not bootstrap)
            if (selectedObservers.isEmpty()) {
                int totalObservers = candidateObservers.size();
                int batchSize = recentJoins.size();
                boolean isBootstrap = totalObservers <= 3;
                boolean batchIsMajority = batchSize > totalObservers / 2;

                if (!isBootstrap && batchIsMajority) {
                    // Dangerous: Large batch with no stable observers = circular dependency deadlock
                    log.warn("ViewManagement.seed() CIRCULAR DEADLOCK RISK - rejecting from: {} tier1: {} tier2: {} batch: {}/{} observers on: {}",
                             from, tier1.size(), tier2.size(), batchSize, totalObservers, node.getId());
                    throw new StatusRuntimeException(Status.RESOURCE_EXHAUSTED.withDescription(
                        "Batch too large without stable observers, circular dependency risk, retry after view stabilizes"));
                }

                // Safe: Bootstrap or small batch - use batch members as fallback
                candidateObservers.stream()
                                 .limit(Math.min(TARGET_INTRODUCTIONS, candidateObservers.size()))
                                 .forEach(selectedObservers::add);
                log.info("ViewManagement.seed() using batch fallback (bootstrap or small batch) from: {} batch: {}/{} on: {}",
                         from, batchSize, totalObservers, node.getId());
            }

            // Format tier description
            if (selectedObservers.isEmpty()) {
                tierUsed = "empty (rejected)";
            } else if (tier1.size() == selectedObservers.size()) {
                tierUsed = "tier1 (%d fully stable)".formatted(tier1.size());
            } else if (selectedObservers.stream().noneMatch(recentJoins::contains)) {
                tierUsed = "tier1+tier2 (%d stable + %d previous-gen)".formatted(
                    tier1.size(), selectedObservers.size() - tier1.size());
            } else {
                long batchCount = selectedObservers.stream().filter(recentJoins::contains).count();
                tierUsed = "mixed (%d stable + %d batch)".formatted(
                    selectedObservers.size() - batchCount, batchCount);
            }

            final var introductions = selectedObservers.stream()
                                                       .map(context::getMember)
                                                       .toList();

            log.info("Member seeding: {} view: {} context: {} introductions: [{}] tier: {} on: {}", newMember.getId(),
                     currentView(), context.getId(), introductions.stream().map(p -> p.getId()).toList(), tierUsed, node.getId());
            return Redirect.newBuilder()
                           .setView(currentView().toDigeste())
                           .addAllIntroductions(introductions.stream()
                                                             .filter(p -> p != null && p.note != null)
                                                             .map(Participant::getSignedNote)
                                                             .toList())
                           .setCardinality(cardinality())
                           .setBootstrap(bootstrap)
                           .setRings(context.getRingCount())
                           .build();
        });
    }

    /** The view has stopped: if it had not joined, it never will */
    void stopped() {
        final var current = onJoined;
        if (current != null) {
            current.completeExceptionally(new CancellationException("View stopped before it joined: " + node.getId()));
        }
    }

    void start(CompletableFuture<Void> onJoin, boolean bootstrap) {
        this.onJoined = onJoin;
        this.bootstrap = bootstrap;
    }

    /**
     * @return true if the receiver is part of the BFT Observers of this group
     */
    private long estimateViewChangeTime() {
        // Estimate based on view change rounds and typical round time
        // viewChangeRounds + finalizeViewRounds, approximately 1.5s per round under load
        var totalRounds = params.viewChangeRounds() + params.finalizeViewRounds();
        return (long) (totalRounds * 1500); // milliseconds
    }

    boolean isObserver() {
        return observers.contains(node.getId());
    }

    private void joined(HexBloom installedDiadem, Chained chained, Collection<SignedNote> seedSet, Digest from,
                        StreamObserver<JoinResponse> responseObserver,
                        long startNanos) {
        var unique = new HashSet<>(seedSet);
        final var initialSeeds = new ArrayList<>(seedSet);
        initialSeeds.add(node.getSignedNote());
        final var successors = new HashSet<SignedNote>();

        context.successors(from, context::isActive)
               .stream()
               .filter(p -> p != null && p.note != null)
               .forEach(p -> {
                   var sn = p.getNote().getWrapped();
                   if (unique.add(sn)) {
                       initialSeeds.add(sn);
                   }
                   successors.add(sn);
               });
        log.info("CREATING GATEWAY: installedDiadem: {} currentView: {} currentDiadem: {} for: {} on: {}",
                 installedDiadem.compactWrapped(), currentView(), diadem.get().compactWrapped(), from, node.getId());
        var gateway = Gateway.newBuilder()
                             .addAllInitialSeedSet(initialSeeds)
                             .addAllKeys(keysOf(successors, initialSeeds))
                             .setTrust(BootstrapTrust.newBuilder()
                                                     .addAllSuccessors(successors)
                                                     .setDiadem(installedDiadem.toHexBloome())
                                                     .setOrigin(chained.origin().toDigeste())
                                                     .setLink(chained.history().toDigeste())
                                                     .setHeight(chained.height())
                                                     .addAllObservers(chained.observers()
                                                                             .stream()
                                                                             .map(Observing::toProto)
                                                                             .toList()))
                             .build();
        log.info("Gateway initial seeding: {} successors: {} for: {} on: {}", gateway.getInitialSeedSetCount(),
                 successors.size(), from, node.getId());
        try {
            responseObserver.onNext(JoinResponse.newBuilder().setGateway(gateway).build());
            responseObserver.onCompleted();
        } catch (RejectedExecutionException e) {
            log.trace("In shutdown on: {}", node.getId());
        } catch (Throwable t) {
            log.error("Error responding to join: {} on: {}", t, node.getId());
        }
        if (metrics != null && startNanos > 0) {
            var serializedSize = gateway.getSerializedSize();
            metrics.recordOutboundBandwidth(serializedSize);
            metrics.recordOutboundGatewaySize(serializedSize);
            metrics.recordInboundJoinDuration(System.nanoTime() - startNanos);
        }
    }

    /** The logs of the successors come first, as the joining member can do without the others */
    private List<KERL_> keysOf(Collection<SignedNote> successors, Collection<SignedNote> seeds) {
        return view.keysOf(Stream.concat(successors.stream(), seeds.stream())
                                 .map(sn -> Identifier.from(sn.getNote().getIdentifier()))
                                 .distinct()
                                 .toList(), MAX_KEYS_SIZE);
    }

    private Set<Digest> idsOf(Collection<Participant> members) {
        return members.stream()
                      .map(Member::getId)
                      .collect(Collectors.collectingAndThen(Collectors.toCollection(TreeSet::new),
                                                            Collections::unmodifiableSet));
    }

    /**
     * The observers of a view follow from its members, and stay the same as long as it does, whoever is shunned. Members
     * shun at different times, and if each replaced an observer when it does, a vote of the one that is replaced would
     * count for some and that of its replacement for others, and they could install different views. A shunned observer is
     * one that is silent, and what it has said counts. If more are silent than the vote can do without, the view stays.
     */
    private synchronized void resetObservers() {
        var of = idsOf(context.bftSubset(diadem.get().compact()));
        observers = of.isEmpty() ? Set.of(node.getId()) // bootstrap case
                                 : of;
        if (observers.size() > 1 && observers.size() < context.getRingCount()) {
            log.debug("Incomplete observers: {} cardinality: {} view: {} context: {} on: {}", observers.size(),
                      context.cardinality(), currentView(), context.getId(), node.getId());
        }
        // Increment version AFTER observers are stable - enables stale snapshot detection
        // Tracks changes of the set of observers
        var newVersion = observerVersion.incrementAndGet();
        log.trace("Reset observers: {} version: {} cardinality: {} view: {} context: {} on: {}", observers.size(),
                  newVersion, context.cardinality(), currentView(), context.getId(), node.getId());
    }

    void setDiadem(final HexBloom hex) {
        assert hex.getCardinality() <= 0
        || context.size() == hex.getCardinality() : "Context: %s does not equal Hex: %s".formatted(context.size(),
                                                                                                   hex.getCardinality());
        var oldView = currentView.get();
        diadem.set(hex);
        currentView.set(diadem.get().compactWrapped());
        resetObservers();
        // Invalidate cached diadem on membership change
        cachedDiademVersion.set(-1L);
        log.info("VIEW CHANGE: {} -> {} cardinality: {} diadem: {} context: {} size: {} on: {}",
                 oldView, diadem.get().compactWrapped(), diadem.get().getCardinality(),
                 diadem.get().compactWrapped(), context.getId(), context.size(), node.getId());
        log.trace("View: {} set diadem: {} cardinality: {} observers: {} view: {} context: {} size: {} on: {}",
                  context.getId(), diadem.get().compactWrapped(), diadem.get().getCardinality(),
                  observers.stream().toList(), currentView(), context.getId(), context.size(), node.getId());
    }

    /**
     * Compute HexBloom crown with caching based on observer version.
     * Avoids redundant computation if membership hasn't changed since last calculation.
     */
    private HexBloom computeDiademWithCache() {
        long currentVersion = observerVersion.get();
        long cachedVersion = cachedDiademVersion.get();

        if (currentVersion == cachedVersion) {
            var cached = cachedDiadem.get();
            if (cached != null) {
                return cached;
            }
        }

        // Compute new HexBloom crown
        var computed = HexBloom.construct(context.size(), context.allMembers().map(Participant::getId),
                                         view.bootstrapView(), params.crowns());

        // Cache the result
        cachedDiadem.set(computed);
        cachedDiademVersion.set(currentVersion);

        return computed;
    }

    /** @param observers - of the view that the changes make, sorted by id */
    record Ballot(Digest view, List<Digest> leaving, List<Digest> joining, List<Observing> observers, int hash) {

        Ballot(Digest view, List<Digest> leaving, List<Digest> joining, List<Observing> observers, DigestAlgorithm algo) {
            this(view, leaving, joining, observers, Objects.hash(view, joining, leaving, observers));
        }

        /** @return what the vote is for: each member once, in order */
        static Ballot of(ViewChange vote, DigestAlgorithm algo) {
            return new Ballot(Digest.from(vote.getCurrent()),
                              vote.getLeavesList().stream().map(Digest::from).distinct().sorted().toList(),
                              vote.getJoinsList().stream().map(Digest::from).distinct().sorted().toList(),
                              Observing.of(vote.getObserversList()), algo);
        }

        @Override
        public boolean equals(Object obj) {
            if (obj instanceof Ballot b) {
                return Objects.equals(view, b.view) && Objects.equals(leaving, b.leaving) && Objects.equals(joining,
                                                                                                            b.joining)
                && Objects.equals(observers, b.observers);
            }
            return false;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public String toString() {
            return String.format("{v: %s, h: %s, j: %s, l: %s}", view, hash, joining.size(), leaving.size());
        }
    }

    /**
     * @param from  - the view that the member has asked to join
     * @param rings - of that view, and the majority, which the mask of its note is made for
     */
    private record Admitted(Digest from, int rings, int majority) {
    }
}
