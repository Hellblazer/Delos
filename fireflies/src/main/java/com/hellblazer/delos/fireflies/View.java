/*
 * Copyright (c) 2019, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.fireflies;

import com.google.common.collect.HashMultiset;
import com.google.common.collect.Multiset;
import com.google.common.collect.Multiset.Entry;
import com.google.common.collect.Ordering;
import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.ssl.UnprovenException;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.Router.ServiceRouting;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.context.DynamicContextImpl;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.*;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.cryptography.proto.Biff;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.fireflies.Binding.Bound;
import com.hellblazer.delos.fireflies.ViewManagement.Ballot;
import com.hellblazer.delos.fireflies.ViewVotes.Quorum;
import com.hellblazer.delos.fireflies.ViewVotes.Said;
import com.hellblazer.delos.fireflies.comm.entrance.Entrance;
import com.hellblazer.delos.fireflies.comm.entrance.EntranceClient;
import com.hellblazer.delos.fireflies.comm.entrance.EntranceServer;
import com.hellblazer.delos.fireflies.comm.entrance.EntranceService;
import com.hellblazer.delos.fireflies.comm.gossip.FFService;
import com.hellblazer.delos.fireflies.comm.gossip.FfServer;
import com.hellblazer.delos.fireflies.comm.gossip.Fireflies;
import com.hellblazer.delos.fireflies.proto.*;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.ReservoirSampler;
import com.hellblazer.delos.membership.RoundScheduler;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EstablishmentSeal;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.EventValidation;
import com.hellblazer.delos.stereotomy.FirstSight;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.proto.KeyState_;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.utils.BbBackedInputStream;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.security.PublicKey;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.hellblazer.delos.fireflies.comm.gossip.FfClient.getCreate;

/**
 * The View is the active representation view of all members - failed and live - known. The View interacts with other
 * members on behalf of its Node and monitors other members, issuing Accusations against failed members that this View
 * is monitoring. Accusations may be rebutted. Then there's discovery and garbage collection. It's all very complicated.
 * These complications and many others are detailed in the wonderful
 * <a href= "https://ymsir.com/papers/fireflies-tocs.pdf">Fireflies paper</a>.
 * <p>
 * This implementation differs significantly from the original Fireflies implementation. This version incorporates the
 * <a href= "https://www.usenix.org/system/files/conference/atc18/atc18-suresh.pdf">Rapid</a> notion of a stable,
 * virtually synchronous membership view, as well as relevant ideas from <a href=
 * "https://www.cs.huji.ac.il/~dolev/pubs/opodis07-DHR-fulltext.pdf">Stable-Fireflies</a>.
 * <p>
 * This implementation is also very closely linked with the KERI Stereotomy implementation of Delos as the View
 * explicitly uses teh Controlled Identifier form of membership.
 *
 * @author hal.hildebrand
 * @since 220
 */
public class View {
    /** Rounds of the timers to wait for the votes that are missing, when they may decide the view change */
    static final int MAX_UNDECIDED = 10;
    /** An accused member has at most so many times the time to live of a message to answer, in rounds */
    private static final int MAX_ANSWER_TIMES = 10;
    /** The observers of a view agree on the next one if fewer than one in three of them are faulty */
    public static final int MINIMUM_BIAS = 3;
    /** The bytes of votes that one message carries. A server takes 4 MiB in all by default */
    static final int MAX_VOTE_BYTES = 1 << 20;
    /** One exchange in so many compares all, whatever the offers would say */
    static final int FULL_EXCHANGE = 32;

    /**
     * A listener with more than this many notifications not yet delivered is logged as falling behind
     */
    static final int BACKLOG_WARNING = 100;

    /** The most key events in one answer. A member that lacks more asks again */
    static final int MAX_KEY_EVENTS = 100;
    /** A member asks one that it has shunned every so many rounds, and makes no more than one note in as many to come back */
    static final int RECONCILE_ROUNDS = 10;
    /** How many logs of strangers are asked of one member at a time. Each may take megabytes */
    private static final int MAX_STRANGERS = 4;

    static final String         FINALIZE_VIEW_CHANGE  = "Finalize View Change";
    private static final Logger log                   = LoggerFactory.getLogger(View.class);
    static final String         SCHEDULED_VIEW_CHANGE = "Scheduled View Change";
    private static final String CLEAR_OBSERVATIONS    = "Clear Observations";
    private static final String KEEP_KEYS             = "Keep Keys";

    final            CommonCommunications<Fireflies, Service>    comm;
    final            AtomicBoolean                               started             = new AtomicBoolean();
    private final    CommonCommunications<Entrance, Service>     approaches;
    private final    DynamicContext<Participant>                 context;
    private final    DigestAlgorithm                             digestAlgo;
    private final    AtomicBoolean                               introduced          = new AtomicBoolean();
    private final    Map<String, Subscription>                   viewChangeListeners = new ConcurrentHashMap<>();
    final            Object                                      announcements       = new Object();
    private          boolean                                     stopped; // guarded by announcements
    private final    FireflyMetrics                              metrics;
    private final    Executor                                    delivery;
    private final    Node                                        node;
    /** What the observers have said on the next view. All is kept until it is installed, for those that are behind */
    final            ViewVotes                                   votes;
    /** What this node has said itself on the present view, by level */
    private final    Map<Integer, Said>                          cast                = new ConcurrentHashMap<>();
    private final    VoteStore                                   voteStore;
    /** Of this run of the member. Another one has another, unless it knows what this one has said */
    private volatile ByteString                                  run;
    /** The first views of the groups that this run was in before the present one */
    private volatile List<Digeste>                               left = List.of();
    /** What has installed the present view, for those that are still in the one before */
    private volatile HandedOn                                    handedOn;
    /** Whether the next vote waits for longer than it usually does, as many attempts have failed */
    private volatile boolean                                     holdingBack         = false;
    private final    Parameters                                  params;
    private final    ConcurrentMap<Digest, RoundScheduler.Timer> pendingRebuttals    = new ConcurrentSkipListMap<>();
    private final    RoundScheduler                              roundTimers;
    /** How often in a row the end of the view change waited for votes that may decide it. Under the view change lock */
    private          int                                         undecided = 0;
    /** What the change of the view waits for, or null. Under the view change lock */
    private          Awaited                                     awaited;
    private final    Object                                      missingVotersLock   = new Object();
    private volatile Set<Digest>                                 missingVoters       = Set.of();
    /** Those given up on. Changed under the monitor of the member */
    private final    NavigableSet<Digest>                        shunned             = new ConcurrentSkipListSet<>();
    /** Those of them that were shunned for what they did. No later note of theirs counts */
    private final    Set<Digest>                                 banned              = new ConcurrentSkipListSet<>();
    /** Since when they are shunned */
    private final    Map<Digest, GivenUp>                        givenUp             = new ConcurrentHashMap<>();
    /** The member of the shunned that was asked last */
    private volatile Digest                                      asked;
    /** The members that have asked to join the view that they are in, and are not back yet. Under the monitor of each */
    private final    Map<Digest, Rejoin>                         rejoining           = new ConcurrentHashMap<>();
    /** The members whose process answers that it has no such view, since they first did */
    private final    Map<Digest, NoView>                         withoutView         = new ConcurrentHashMap<>();
    private final    MemberLogs                                  memberLogs;
    // Written by gossip, scheduler and join threads, under the view change read lock, the write lock or neither
    final            Map<String, RoundScheduler.Timer>           timers              = new ConcurrentHashMap<>();
    /** Members whose key event logs could not be stored yet */
    private final    Set<Identifier>                             unkept              = ConcurrentHashMap.newKeySet();
    private final    ReadWriteLock                               viewChange;
    final            ViewManagement                              viewManagement;
    private final    EventValidation                             validation;
    private final    Verifiers                                   verifiers;
    private final    Threads                                     threads             = new Threads();
    /** The requests to join that have no answer yet */
    final            Set<Future<?>>                              unanswered          = ConcurrentHashMap.newKeySet();
    private final    ScheduledExecutorService                    scheduler;
    private volatile ScheduledFuture<?>                          futureGossip;
    private final Asides asides = new Asides();
    private final    Map<Exchange, CompletableFuture<Void>>      exchanges           = new ConcurrentHashMap<>();
    private volatile Digest                                      announcedViewId;
    private final    CompletableFuture<Digest>                   votedOut            = new CompletableFuture<>();

    /** @throws IllegalArgumentException if the bias of the context is less than {@link #MINIMUM_BIAS} */
    public View(DynamicContext<Participant> context, ControlledIdentifierMember member, String endpoint,
                EventValidation validation, Verifiers verifiers, Router communications, Parameters params,
                DigestAlgorithm digestAlgo, FireflyMetrics metrics) {
        this(context, member, endpoint, validation, verifiers, communications, params, communications, digestAlgo,
             metrics);
    }

    /** @throws IllegalArgumentException if the bias of the context is less than {@link #MINIMUM_BIAS} */
    public View(DynamicContext<Participant> context, ControlledIdentifierMember member, String endpoint,
                EventValidation validation, Verifiers verifiers, Router communications, Parameters params,
                Router gateway, DigestAlgorithm digestAlgo, FireflyMetrics metrics) {
        // CRITICAL: Must use static timeToLive() for safety-critical timers (accusations, rebuttals, view changes)
        // dynamicTimeToLive() can cause timing violations during network growth - see Delos-8b7
        this(context, member, endpoint, validation, verifiers, communications, params, gateway, digestAlgo, metrics,
             VoteStore.NONE);
    }

    /**
     * @param voteStore - keeps what this member votes. It is for this member in this context alone. If it starts again in
     *                  the same view it goes on from there, and without it says nothing until the next one
     * @throws IllegalArgumentException if the bias of the context is less than {@link #MINIMUM_BIAS}
     */
    public View(DynamicContext<Participant> context, ControlledIdentifierMember member, String endpoint,
                EventValidation validation, Verifiers verifiers, Router communications, Parameters params,
                Router gateway, DigestAlgorithm digestAlgo, FireflyMetrics metrics, VoteStore voteStore) {
        this(context, member, endpoint, validation, verifiers, communications, params, gateway, digestAlgo, metrics,
             voteStore, null, new RoundScheduler(String.format("Timers for: %s", context.getId()), context.timeToLive()));
    }

    /**
     * As the public constructor, with the scheduler of the view's round timers supplied, and the executor that view
     * changes are delivered to listeners on. If that is null, it is the threads of this View
     */
    View(DynamicContext<Participant> context, ControlledIdentifierMember member, String endpoint,
         EventValidation validation, Verifiers verifiers, Router communications, Parameters params, Router gateway,
         DigestAlgorithm digestAlgo, FireflyMetrics metrics, VoteStore voteStore, Executor delivery,
         RoundScheduler roundTimers) {
        if (context.getBias() < MINIMUM_BIAS) {
            throw new IllegalArgumentException(
            "The bias of the context of a View must be at least %s: %s".formatted(MINIMUM_BIAS, context.getBias()));
        }
        this.voteStore = Objects.requireNonNull(voteStore, "voteStore");
        run = runOf(voteStore, digestAlgo); // the first note names it
        this.delivery = delivery == null ? threads : delivery;
        scheduler = threads.scheduler();
        // What waits for its time is not to run once this has stopped, and nothing should have to wait for it
        ((ScheduledThreadPoolExecutor) scheduler).setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        this.metrics = metrics;
        this.params = params;
        this.digestAlgo = digestAlgo;
        this.context = context;
        this.roundTimers = roundTimers;
        this.verifiers = verifiers; // the node makes its first note with it
        this.memberLogs = new MemberLogs(digestAlgo);
        this.node = new Node(member, endpoint);
        viewManagement = new ViewManagement(this, context, params, metrics, node, digestAlgo, scheduler);
        votes = new ViewVotes(this::viewMajority, () -> Math.max(4, viewManagement.observers().size()));
        announcedViewId = viewManagement.viewId();
        var service = new Service();
        this.comm = communications.create(node, context.getId(), service,
                                          r -> new FfServer(communications.getClientIdentityProvider(), r, metrics),
                                          getCreate(metrics, params.callTimeout()), Fireflies.getLocalLoopback(node));
        this.approaches = gateway.create(node, context.getId(), service,
                                         service.getClass().getCanonicalName() + ":approach",
                                         r -> new EntranceServer(gateway.getClientIdentityProvider(), r, metrics),
                                         EntranceClient.getCreate(metrics), Entrance.getLocalLoopback(node, service));
        this.validation = validation;
        viewChange = new ReentrantReadWriteLock(true);
    }

    /**
     * Check the validity of a mask. A mask is valid if the following conditions are satisfied:
     *
     * <pre>
     * - The mask is of length bias*t+1
     * - the mask has exactly t + 1 enabled elements.
     * </pre>
     *
     * @param mask
     * @return
     */
    public static boolean isValidMask(BitSet mask, DynamicContext<?> context) {
        if (mask.cardinality() == context.majority()) {
            if (mask.length() <= context.getRingCount()) {
                return true;
            } else {
                log.debug("invalid length: {} required: {}", mask.length(), context.getRingCount());
            }
        } else {
            log.debug("invalid cardinality: {} required: {}", mask.cardinality(), context.majority());
        }
        return false;
    }

    /**
     * Deregister the listener, under every key it is registered with. A notification whose delivery has not begun when
     * this returns is dropped; one being delivered at that moment runs to completion.
     */
    public void deregister(Consumer<ViewChange> listener) {
        viewChangeListeners.values().removeIf(subscription -> subscription.listener.equals(listener));
    }

    /**
     * @return the context of the view
     */
    public DynamicContext<Participant> getContext() {
        return context;
    }

    /**
     * Answer the identifier of the current view as announced to view change listeners: the
     * {@link ViewChange#diadem()} of the most recent notification this View has issued, whether or not any listener is
     * registered. Safe to call from any thread.
     * <p>
     * Before the first view this is the bootstrap identifier. It is never null, it is derived from the context id and
     * the crown count (so it is the same on every member of the context), and it is not the identifier of an installed
     * view. {@link #stop()} leaves it at the identifier last announced: nothing is announced once stop has returned.
     * <p>
     * Consistency with listeners: while the View is started this is the most recently installed view, published before
     * any listener is notified of it. A caller may therefore see a new identifier before its listener has run, and a listener with notifications
     * still queued is being given older views than the one answered here. A running listener reads the identifier of its
     * own notification or a later one, never an earlier one. While a view is being installed or joined, the protocol
     * may already be working in a view that is not yet announced here.
     *
     * @return the identifier of the current view
     */
    public Digest getCurrentViewId() {
        return announcedViewId;
    }

    /**
     * @return the Digest ID of the Node of this View
     */
    public Digest getNodeId() {
        return node.getId();
    }

    /**
     * Register the listener to receive view changes, replacing any listener registered under the same key. A listener
     * registered before the View is started receives the first view.
     * Registering the same listener again under its key changes nothing.
     * <p>
     * Each registration is notified of the views installed after it was made, one at a time and in the order they were
     * installed. Delivery is on virtual threads, separately for each registration: a listener that is slow or throws
     * affects only itself, so different listeners may run concurrently. Notifications wait, without bound, behind a slow
     * listener. A listener may run before the members whose join this view admits have been answered.
     *
     * @throws NullPointerException if key or listener is null
     */
    public void register(String key, Consumer<ViewChange> listener) {
        Objects.requireNonNull(listener, "listener must not be null");
        viewChangeListeners.compute(key,
                                    (_, current) -> current != null && current.listener == listener ? current
                                                                                                   : new Subscription(
                                                                                                   listener));
    }

    /**
     * Start the View. This does nothing if the View is already started.
     *
     * @param onJoin completed when the member has joined, or exceptionally if the View stops before that. The View stops
     *               itself when it cannot join.
     * @throws IllegalStateException    if the View has been stopped
     * @throws IllegalArgumentException if there are no seeds, so that this member is the first, and it has fewer places
     *                                  ({@link Parameters#maxPending()}) than it waits for members
     */
    public void start(CompletableFuture<Void> onJoin, Duration d, List<Seed> seedpods) {
        Objects.requireNonNull(onJoin, "Join completion must not be null");
        synchronized (announcements) {
            if (stopped) {
                throw new IllegalStateException("A stopped View cannot be started again: " + node.getId());
            }
            final var others = context.ringsOf(1) - 1; // in its first view, see ViewManagement.maybeViewChange
            if (seedpods.isEmpty() && params.maxPending() < others && !started.get()) {
                throw new IllegalArgumentException(
                "The first member waits for %s others, and maxPending is %s".formatted(others, params.maxPending()));
            }
            if (!started.compareAndSet(false, true)) {
                return;
            }
        }
        var seeds = new ArrayList<>(seedpods);
        Entropy.secureShuffle(seeds);
        viewManagement.start(onJoin, seeds.isEmpty());

        log.info("Starting: {} cardinality: {} tolerance: {} seeds: {} on: {}", context.getId(),
                 viewManagement.cardinality(), context.toleranceLevel(), seeds.size(), node.getId());
        viewManagement.clear();
        roundTimers.reset();
        context.clear();
        node.reset();

        threads.start(Utils.wrapped(
              () -> new Binding(this, seeds, d, context, approaches, node, params, metrics, digestAlgo,
                                scheduler).seeding(), log));

        log.info("{} started on: {}", context.getId(), node.getId());
    }

    /**
     * Start the View. This does nothing if the View is already started.
     *
     * @param onJoin run when the member has joined, and not at all if the View stops before that
     * @throws IllegalStateException    if the View has been stopped
     * @throws IllegalArgumentException as {@link #start(CompletableFuture, Duration, List)}
     */
    public void start(Runnable onJoin, Duration d, List<Seed> seedpods) {
        final var futureSailor = new CompletableFuture<Void>();
        futureSailor.whenComplete((_, t) -> {
            if (t == null) {
                onJoin.run();
            } else {
                log.warn("Did not join: {} on: {}", context.getId(), node.getId(), t);
            }
        });
        start(futureSailor, d, seedpods);
    }

    /**
     * Stop the view from performing gossip and monitoring rounds. Stopping is final: a View that has been stopped
     * cannot be started again, because stop removes it from its communications router and shuts down its scheduler.
     * Create a new View to rejoin. Stopping a View that was never started does nothing.
     * <p>
     * Once stop has returned nothing further is announced, {@link #getCurrentViewId()} no longer changes, and queued
     * notifications are dropped. Listeners stay registered. A listener whose delivery had already begun may still be
     * running, and stop does not wait for it, see {@link #awaitTermination(Duration)}.
     */
    public void stop() {
        // Under the announcement monitor: an announcement in progress finishes first, and none is made afterwards
        synchronized (announcements) {
            if (!started.compareAndSet(true, false)) {
                voteStore.close(); // it is loaded when the view is made
                return;
            }
            stopped = true;
        }
        roundTimers.reset();
        comm.deregister(context.getId());
        pendingRebuttals.clear();
        rejoining.clear();
        withoutView.clear();
        context.active().forEach(context::offline);
        scheduler.shutdown();
        unanswered.forEach(call -> call.cancel(true));
        final var current = futureGossip;
        futureGossip = null;
        if (current != null) {
            current.cancel(true);
        }
        synchronized (cast) { // what is about to be stored goes with all that was said before. Nothing is said after this
            clearObservations();
        }
        cancelTimers();
        viewManagement.clear();
        viewManagement.stopped();
        synchronized (cast) {
            voteStore.close();
        }
    }

    /**
     * Completes when this member finds that the others have voted it out of the view, with the identifier of the view
     * that it stays in, see {@link #getCurrentViewId()}. This is final: the member takes no more part, its listeners are
     * told of no more views, and it comes back only by joining with a new View, once this one is stopped. Stopping it is
     * left to the application.
     * <p>
     * The others tell the member when it gossips with them, until their view has changed once more. It never completes if
     * the member does not reach them in that time, or stops before. What depends on it is run on a virtual thread, or by
     * the caller if it has completed already, and as a listener it may stop this View but not await its termination. Each
     * call answers another future, so that no caller can complete that of the others.
     */
    public CompletableFuture<Digest> votedOut() {
        return votedOut.copy();
    }

    /** The caller holds the view change lock, which what the application does then must not wait for */
    void tellVotedOut() {
        final var last = announcedViewId;
        delivery.execute(() -> {
            if (started.get()) {
                votedOut.complete(last);
            }
        });
    }

    /** Whether this has been started, and not stopped since */
    boolean isStarted() {
        return started.get();
    }

    /**
     * Wait, after {@link #stop()}, until nothing that this View has started is still at work, listeners of view changes
     * included. The keys of this member and the stores that its verifiers read may be closed then. The calls of other
     * members are answered by the threads of the router: close that first. A listener that calls this waits for all but
     * itself.
     *
     * @return false if something is still at work after this time, or this has not been stopped
     */
    public boolean awaitTermination(Duration timeout) throws InterruptedException {
        return threads.awaitTermination(timeout);
    }

    @Override
    public String toString() {
        return "View[" + node.getId() + "]";
    }

    /**
     * Accuse the member on the ring
     *
     * @param member - any instance with the id of the member. The connection cache may hold one from before it joined
     * @param ring
     */
    void accuse(Participant member, int ring, Throwable e) {
        if (member.getId().equals(node.getId())) {
            // A member alone in its view is its own successor, and fails to reach itself once its router is closed
            return;
        }
        stable(() -> {
            var accused = context.getMember(member.getId());
            if (accused == null || shunned.contains(accused.getId())) {
                return; // An exchange can fail after its member is gone
            }
            synchronized (accused) {
                if (accused.getNote() == null) {
                    return; // Nothing says where to reach it, and an accusation names the epoch of the note
                }
                if (accused.isAccusedOn(ring) || accused.isDisabled(ring)) {
                    return; // Don't issue multiple accusations
                }
                if (!hold(node.accuse(accused, ring), accused)) {
                    return;
                }
            }
            log.info("Accuse: {} on ring: {} view: {} context: {} (timer started): {} on: {}", accused.getId(), ring,
                     currentView(), context.getId(), e.getMessage(), node.getId());
        });
    }

    private void unavailable(Participant member, int ring, Digest view, StatusRuntimeException e) {
        if (UnprovenException.isCauseOf(e)) {
            // It is there. This node is asking for its key event log
            log.debug("Not proven yet: {} view: {} on: {}", member.getId(), currentView(), node.getId());
        } else {
            failed(member, ring, view, e);
        }
    }

    /**
     * An exchange with the member failed. This says nothing of the member once the view has changed: this node may not be
     * the one to accuse it there, and the others would not take its accusation. The same goes for a member that is not the
     * successor of this node on the ring any more.
     *
     * @param view - the view the exchange began in
     */
    void failed(Participant member, int ring, Digest view, Throwable e) {
        stable(() -> {
            if (!started.get() || !view.equals(currentView())) {
                return;
            }
            // Another member can have come between, or come back, since the exchange began
            var successor = context.successor(ring, node, context::isActive);
            if (successor != null && successor.getId().equals(member.getId())) {
                accuse(member, ring, e);
            }
        });
    }

    /**
     * The process of the member answers, and has no such view. That is so for a moment while the member starts or binds its
     * services again, and for good once its view has stopped. It has as long as a silent member has to answer an accusation,
     * and is accused after that.
     */
    private void hasNoView(Participant member, int ring, Digest view, StatusRuntimeException e) {
        final var over = stable(() -> {
            final var held = context.getMember(member.getId());
            if (!started.get() || !view.equals(currentView()) || held == null || held.getNote() == null) {
                return false;
            }
            final var note = held.getNote().getHash();
            final var first = withoutView.compute(held.getId(), (_, since) -> since != null && since.note.equals(note)
            ? since : new NoView(note, System.nanoTime(), currentRound()));
            return hasPassed(1, first.since, first.round);
        });
        if (over) {
            failed(member, ring, view, e);
        }
    }

    /** The view of the member answered, or the member said something new */
    private void hasView(Digest member) {
        withoutView.remove(member);
    }

    /**
     * Hold the accusation against the member, and give it the time to rebut. The accusation and the timer are set and
     * cleared as one: a timer without its accusation would shun a member that has rebut, or cut its next rebuttal short.
     *
     * @return false if the accusation is not for the present note of the member
     */
    private boolean hold(AccusationWrapper accusation, Participant accused) {
        synchronized (accused) {
            accused.addAccusation(accusation);
            if (accused.getAccusation(accusation.getRingNumber()) != accusation) {
                return false;
            }
            if (shunned.contains(accused.getId())) {
                return true; // it had its time
            }
            pendingRebuttals.computeIfAbsent(accused.getId(), _ -> {
                var own = new AtomicReference<RoundScheduler.Timer>();
                var since = System.nanoTime();
                own.set(roundTimers.schedule(() -> notRebut(accused, own, since),
                                             answerTimes(context.timeToLive())));
                return own.get();
            });
            return true;
        }
    }

    /**
     * Drop those accusations of the member that are not signed with the current keys of the accuser. The accused does not
     * take them, so it would be shunned for not answering them.
     */
    private void dropReplaced(Participant accused, Predicate<AccusationWrapper> which) {
        if (shunned.contains(accused.getId())) {
            return;
        }
        synchronized (accused) {
            var replaced = accused.getAccusations().filter(which).filter(a -> !isSigned(a)).toList();
            if (replaced.isEmpty()) {
                return;
            }
            replaced.forEach(a -> {
                log.info("Dropped, the keys were replaced of: {} that accused: {} ring: {} on: {}", a.getAccuser(),
                         accused.getId(), a.getRingNumber(), node.getId());
                accused.invalidateAccusationOnRing(a.getRingNumber());
            });
            if (accused.isAccused()) {
                return;
            }
            stopRebuttalTimer(accused);
        }
        recover(accused);
        checkInvalidations(accused);
    }

    /** @return whether it is signed with the current keys of the accuser */
    private boolean isSigned(AccusationWrapper accusation) {
        return verify(new SelfAddressingIdentifier(accusation.getAccuser()), accusation.getSignature(),
                      accusation.getWrapped().getAccusation().toByteString());
    }

    /**
     * Whether the message is from the run that the view lists of its observer, and signed with the keys that it lists. If
     * the event with these keys is not here it is asked for, and the message comes again by gossip
     */
    private boolean isAsListed(Said said) {
        final var listed = viewManagement.listed(said.observer);
        final var change = said.signed.getChange();
        if (listed == null || listed.run().isEmpty() || !listed.run().equals(change.getRun())) {
            return false;
        }
        final var identifier = new SelfAddressingIdentifier(said.observer);
        final var signature = JohnHancock.from(said.signed.getSignature());
        if (!verifiers.keepsLogs()) {
            return verify(identifier, signature, change.toByteString());
        }
        if (listed.seal() == null) {
            return false;
        }
        final var event = event(said.observer, listed.seal());
        if (event == null) {
            // Of one that holds it: the observer, or any other one, as more of them have named it than can be faulty
            final var others = viewManagement.observers()
                                             .stream()
                                             .filter(id -> !id.equals(node.getId()))
                                             .collect(Collectors.toCollection(ArrayList::new));
            Collections.shuffle(others);
            Stream.concat(Stream.of(said.observer), others.stream().limit(2)).distinct().forEach(from -> {
                askForKeys(identifier, said.observer, from, () -> {
                });
            });
            return false;
        }
        return new DefaultVerifier(event.getKeys()).verify(event.getSigningThreshold(), signature,
                                                           change.toByteString());
    }

    /** @return the event of the log of the member, or null if it is not here */
    EstablishmentEvent event(Digest member, EstablishmentSeal seal) {
        return verifiers.establishmentEvent(new SelfAddressingIdentifier(member), seal.sequenceNumber())
                        .filter(event -> EstablishmentSeal.of(event, digestAlgo).equals(seal))
                        .orElse(null);
    }

    /** @return the last event with keys of the member that is here, or null if there is none or no logs are kept */
    EstablishmentSeal lastEstablishment(Digest member) {
        return verifiers.keepsLogs() ? verifiers.lastEstablishment(new SelfAddressingIdentifier(member)).orElse(null)
                                     : null;
    }

    /** @return the run that the stored votes are of, or a new one */
    private static ByteString runOf(VoteStore voteStore, DigestAlgorithm algorithm) {
        try {
            final var stored = voteStore.load().map(CastVotes::getRun).filter(id -> !id.isEmpty());
            if (stored.isPresent()) {
                return stored.get();
            }
        } catch (RuntimeException e) {
            log.error("Cannot read the stored votes. This member is a new run", e);
        }
        return newRun(voteStore, algorithm);
    }

    private static ByteString newRun(VoteStore voteStore, DigestAlgorithm algorithm) {
        final var next = algorithm.random().toDigeste().toByteString();
        try {
            voteStore.store(CastVotes.newBuilder().setRun(next).build());
        } catch (RuntimeException e) {
            log.error("Cannot store the run of this member, so that it cannot vote", e);
        }
        return next;
    }

    /**
     * The keys of this node were replaced, so what it signed before does not count any more with those that know. It signs
     * again its accusations, which get their time anew. For its votes the keys count that the view lists.
     */
    private void signAgain() {
        stable(() -> {
            context.allMembers().forEach(accused -> {
                synchronized (accused) {
                    var own = accused.getAccusations()
                                     .filter(a -> a.getAccuser().equals(node.getId()))
                                     .filter(a -> !isSigned(a))
                                     .map(node::signAgain)
                                     .toList();
                    if (own.isEmpty()) {
                        return;
                    }
                    if (shunned.contains(accused.getId())) {
                        own.forEach(accused::addAccusation);
                        return;
                    }
                    var timer = pendingRebuttals.remove(accused.getId());
                    if (timer != null) {
                        timer.cancel();
                    }
                    own.forEach(a -> hold(a, accused));
                }
            });
        });
    }

    /**
     * The rounds that the member has to rebut are over. It also has {@link Parameters#rebuttalTime()}
     *
     * @param timer - the one that ran out, set under the monitor of the member
     * @param since - when its time began
     */
    private void notRebut(Participant accused, AtomicReference<RoundScheduler.Timer> timer, long since) {
        stable(() -> {
            if (context.getMember(accused.getId()) != accused) {
                return;
            }
            synchronized (accused) {
                if (pendingRebuttals.get(accused.getId()) != timer.get()) {
                    return;
                }
                if (System.nanoTime() - since < params.rebuttalTime().toNanos()) {
                    timer.set(roundTimers.schedule(() -> notRebut(accused, timer, since), 1));
                    pendingRebuttals.put(accused.getId(), timer.get());
                    return;
                }
            }
            // The accused may know of keys replaced since, and then has nothing to rebut
            dropReplaced(accused, _ -> true);
            NoteWrapper about;
            synchronized (accused) {
                if (pendingRebuttals.get(accused.getId()) != timer.get()) {
                    return; // it has rebut meanwhile, and has its time for any accusation since
                }
                if (!accused.isAccused()) {
                    pendingRebuttals.remove(accused.getId());
                    return;
                }
                about = accused.getNote();
            }
            gc(accused, about);
        });
    }

    /** @return true if the time of the member to rebut is running */
    boolean awaitsRebuttal(Participant member) {
        return pendingRebuttals.containsKey(member.getId());
    }

    /**
     * Take the member into the view, by its id. Its note may come later, by gossip. Until then this member cannot reach it,
     * and does not accuse it for that. Those that have the note do
     */
    void admit(Digest id) {
        var member = context.getMember(id);
        if (member == null) {
            member = new Participant(id);
            context.add(member);
        }
        recover(member);
    }

    boolean addToView(NoteWrapper note) {
        if (node.getId().equals(note.getId())) {
            return node.outrun(note);
        }
        NoteWrapper current = null;

        Participant m = context.getMember(note.getId());
        if (m == null) {
            if (!verify(note)) {
                log.trace("invalid participant note from: {} on: {}", note.getId(), node.getId());
                if (metrics != null) {
                    metrics.recordFilteredNote();
                }
                return false;
            }
            m = new Participant(note);
            context.add(m);
        } else {
            current = m.getNote();
            if (current != null && !replaces(note, current)) {
                if (metrics != null) {
                    metrics.recordFilteredNote();
                }
                return false;
            }
        }

        if (metrics != null) {
            metrics.recordNote();
        }

        var member = m;
        return stable(() -> {
            if (!verify(note)) {
                log.trace("Note signature invalid: {} on: {}", note.getId(), node.getId());
                if (metrics != null) {
                    metrics.recordFilteredNote();
                }
                return false;
            }
            boolean accused;
            boolean kept;
            int rebuttals = 0;
            NoteWrapper held;
            Set<Digest> accusers = Set.of();
            synchronized (member) {
                held = member.getNote();
                if (held != note && held != null && !replaces(note, held)) {
                    return false; // a later one came meanwhile
                }
                accused = member.isAccused();
                if (shunned.contains(member.getId())) {
                    member.rebuttals = 0; // it did not answer in time
                } else if (accused) {
                    rebuttals = member.countRebuttal();
                    accusers = member.getAccusations().map(AccusationWrapper::getAccuser).collect(Collectors.toSet());
                }
                stopRebuttalTimer(member);
                kept = isBack(note) && takeOff(member.getId());
                member.setNote(note);
                final var asking = rejoining.get(member.getId());
                if (asking != null && asking.isOver(note)) {
                    isIn(member);
                }
            }
            recover(member);
            if (kept) {
                log.info("Taken back: {} view: {} on: {}", member.getId(), currentView(), node.getId());
            }
            if (rebuttals > 0) {
                rebut(member, rebuttals, accusers);
            }
            if (accused || kept) {
                checkInvalidations(member);
            }
            if (held != null && !held.getEstablishment().equals(note.getEstablishment())) {
                // Its votes stay until it has signed them again. One that is behind may need them to follow the others
                context.allMembers()
                       .toList()
                       .forEach(p -> dropReplaced(p, a -> a.getAccuser().equals(member.getId())));
            }
            if (!viewManagement.joined() && context.size() == viewManagement.cardinality()) {
                assert context.size() == viewManagement.cardinality();
                viewManagement.join();
            } else {
                // This assertion needs to accommodate invalid diadem cardinality during view installation, as the diadem
                // is from the previous view until all joining member have... joined.
                assert context.size() <= Math.max(viewManagement.cardinality(), context.cardinality()) : "total: "
                + context.size() + " card: " + viewManagement.cardinality();
            }
            return true;
        });
    }

    /**
     * Name a member that has to answer more often than is to be expected of a correct one. It may be faulty, or cannot be
     * called and can still send its notes, or its accusers are faulty. Nobody here can tell, so nothing follows from it.
     * {@link #shun(Digest)} is for a person to call.
     *
     * @param times - how often in a row
     */
    private void rebut(Participant member, int times, Set<Digest> accusers) {
        if (metrics != null) {
            metrics.recordRebuttal();
        }
        final var expected = Math.max(1, context.toleranceLevel());
        // not each time, as it can go on for long
        if (times > expected && (times == expected + 1 || Integer.bitCount(times) == 1)) {
            log.warn("Accused and has answered: {} times in a row: {} now by: {} view: {} on: {}", times, member.getId(),
                     accusers, currentView(), node.getId());
        }
    }

    void bootstrap(NoteWrapper nw, Duration dur) {
        viewManagement.bootstrap(nw, dur);
    }

    Digest bootstrapView() {
        return context.getId().prefix(digestAlgo.getOrigin());
    }

    /** @return the place of the current view, see {@link ViewManagement#currentView()} */
    Digest currentView() {
        return viewManagement.currentView();
    }

    /** A view change that fails is given up, and the next one scheduled. Otherwise there would never be another */
    private void recovering(Runnable finalization) {
        final var changing = currentView();
        try {
            finalization.run();
        } catch (RuntimeException | AssertionError e) {
            log.error("Unable to finalize the change of view: {} on: {}", currentView(), node.getId(), e);
            if (!changing.equals(currentView())) {
                viewManagement.clearVote();
                clearObservations();
                resume();
            } // else the votes stand, and are counted again
            scheduleViewChange();
        }
    }

    /** @return the last vote of the observer on the next view, or null if there is none here */
    SignedViewChange observation(Digest observer) {
        return votes.lastVoteOf(observer);
    }

    /** @return the votes held of the attempt at the next view */
    private List<Said> votesOf(int attempt) {
        return votes.at(ViewVotes.levelOf(attempt, false));
    }

    private void clearObservations() {
        votes.clear();
        cast.clear();
        awaitNobody();
    }

    /** No change of the view waits for anyone here */
    private void awaitNobody() {
        awaited = null;
        setMissingVoters(Set.of());
    }

    /**
     * Called as long as the view does not change. If there is something to change, and no vote on it has come, the
     * observers may all be gone. If there is nothing, as a member that some have voted out is back, nobody owes a vote
     */
    void awaitVoters(boolean change) {
        viewChange(() -> {
            if (change) {
                lookForVoters();
            } else {
                awaitNobody();
            }
        });
    }

    /**
     * No view changes without a majority of the observers, and nobody else takes their place. Whether those that say nothing
     * are dead or only cut off cannot be known here, so a person has to be told. This is once what is missing has been
     * missing for longer than any observer may put off its vote, and again each time that it has lasted twice as long.
     */
    private void lookForVoters() {
        if (stopped) {
            return;
        }
        var level = 0;
        while (votes.observersAt(level) >= viewMajority()) {
            level++;
        }
        final var round = currentRound();
        if (awaited == null || awaited.level != level) {
            awaited = new Awaited(level, round, System.nanoTime(), 1);
            setMissingVoters(Set.of());
            return;
        }
        // The others may have begun to wait only as this one had voted, and after failed attempts they hold back longer
        final var attempt = level / 2;
        final var held = attempt == 0 ? 0L : (long) roundsAfter(attempt - 1) * context.timeToLive();
        final var rounds = 2 * (viewManagement.mostRoundsToWait() + held) * awaited.times;
        final var nanos = 4 * params.rebuttalTime().plus(params.quietTime()).toNanos() * awaited.times;
        final var since = System.nanoTime() - awaited.nanos;
        final var late = round - awaited.round >= rounds && since >= nanos;
        final var missing = new TreeSet<>(viewManagement.observers());
        votes.at(level).forEach(said -> missing.remove(said.observer));
        if (late || !missingVoters.isEmpty()) {
            setMissingVoters(missing);
        }
        if (late) {
            awaited = new Awaited(level, awaited.round, awaited.nanos, awaited.times * 2);
            log.warn(
            "The view cannot change, for: {} s. Heard: {} of the: {} observers that it takes, not: {} attempt: {} {} view: {} on: {}",
            TimeUnit.NANOSECONDS.toSeconds(since), votes.observersAt(level), viewMajority(), missing, attempt,
            level % 2 == 0 ? "votes" : "confirmations", currentView(), node.getId());
        }
    }

    private void setMissingVoters(Set<Digest> found) {
        // A stop clears them without the lock of the view change, and none may be set after that
        synchronized (missingVotersLock) {
            final Set<Digest> missing = stopped ? Set.of() : Set.copyOf(found);
            if (missing.isEmpty() && missingVoters.isEmpty()) {
                return;
            }
            if (missing.isEmpty() && !stopped) {
                log.info("No more observers are missing for a change of the view: {} on: {}", currentView(),
                         node.getId());
            }
            missingVoters = missing;
            if (metrics != null) {
                metrics.recordMissingVoters(missing.size());
            }
        }
    }

    /**
     * The view changes only while enough of its observers take part. If too few have been heard from for a long time this
     * has their ids, and is empty otherwise. They may be dead or only cut off: nobody inside the group can tell, and
     * the group needs a person.
     *
     * @return the observers that a change of the view waits for in vain, as far as this member knows
     */
    public Set<Digest> getMissingVoters() {
        return missingVoters;
    }

    /** @return the majority of the confirmations of the attempt that the vote of the next one follows, or null */
    Quorum confirmations(int attempt) {
        return votes.confirmations(attempt);
    }

    /** A faulty observer can have several votes in one attempt that count, and is one voter for each thing all the same */
    private static <T> HashMultiset<T> countedOnce(List<Said> votes, Function<Said, Stream<T>> what) {
        var voters = new HashMap<T, Set<Digest>>();
        votes.forEach(vote -> what.apply(vote)
                                  .forEach(it -> voters.computeIfAbsent(it, _ -> new HashSet<>()).add(vote.observer)));
        var counted = HashMultiset.<T>create();
        voters.forEach((it, by) -> counted.add(it, by.size()));
        return counted;
    }

    /** @return the ballot with the most votes, or null if there are none */
    private Entry<Ballot> leading(List<Said> votes) {
        return countedOnce(votes, vote -> Stream.of(vote.ballot())).entrySet()
                      .stream()
                      .max(Ordering.natural().onResultOf(Multiset.Entry::getCount))
                      .orElse(null);
    }

    /** @return the ballot for the changes that so many of the votes are for as install a view, or null if there are none */
    private Ballot agreed(List<Said> votes) {
        var leaving = countedOnce(votes, vote -> vote.ballot().leaving().stream());
        var joining = countedOnce(votes, vote -> vote.ballot().joining().stream());
        final var majority = viewMajority();
        leaving.entrySet().removeIf(e -> e.getCount() < majority);
        joining.entrySet().removeIf(e -> e.getCount() < majority);
        if (leaving.isEmpty() && joining.isEmpty() && votes.stream()
                                                           .filter(vote -> vote.ballot().leaving().isEmpty()
                                                           && vote.ballot().joining().isEmpty())
                                                           .map(vote -> vote.observer)
                                                           .distinct()
                                                           .count() < majority) {
            return null; // else they vote to list the observers anew, and only differ on that
        }
        return viewManagement.agreed(leaving.elementSet().stream().sorted().toList(),
                                     joining.elementSet().stream().sorted().toList(), votes);
    }

    /** @return how many equal votes of one attempt install a view */
    int viewMajority() {
        return context.size() == 1 ? 1 : viewMajority(context.getRingCount(), context.toleranceLevel());
    }

    /**
     * @return how many of the votes of that many observers install a view. Any two such sets share an honest observer, and
     * those that are not faulty are enough
     */
    static int viewMajority(int rings, int tolerated) {
        return Math.min(rings - tolerated, Math.max(rings * 3 / 4, (rings + tolerated) / 2 + 1));
    }

    /**
     * The first attempts can fail as the members have not heard of the same changes yet. If more of them do, another vote
     * at once would not help, and all votes are kept.
     *
     * @return the rounds to wait before the vote that follows the failed attempt
     */
    int roundsAfter(int attempt) {
        return params.viewChangeRounds() << Math.clamp(attempt - 2, 0, 4);
    }

    /** @return whether there is a vote of the attempt, or of a later one */
    boolean hasVotesFrom(int attempt) {
        return votes.hasFrom(attempt);
    }

    /**
     * @return the attempt that this member takes part in, or -1 if it does in none. An observer that knows of no change has
     * no vote, but once there is a majority without it, it confirms like the others
     */
    private int attemptIn() {
        final var next = viewManagement.nextAttempt();
        return viewManagement.votedIn() >= 0 || !viewManagement.mayVote() || viewManagement.knowsOfChange()
               || votes.votes(next) == null ? viewManagement.votedIn() : next;
    }

    private boolean hasConfirmed(int attempt) {
        return cast.containsKey(ViewVotes.levelOf(attempt, true));
    }

    /** @return how many of the observers have not voted in the attempt, or not confirmed, as far as known here */
    private int missing(int attempt, boolean confirms) {
        return viewManagement.observers().size() - votes.observersAt(ViewVotes.levelOf(attempt, confirms));
    }

    /**
     * What is missing here of the attempt may decide it, so this member waits for that. Not forever, as an observer that
     * is silent never says anything, and not if the others go on without it
     */
    private boolean awaits(int attempt, boolean confirms) {
        final var passed = confirms ? hasVotesFrom(attempt + 1) : votes.confirmations(attempt) != null;
        return missing(attempt, confirms) > 0 && !passed && ++undecided <= MAX_UNDECIDED;
    }

    /**
     * Confirm a majority of the votes of the attempt that this member takes part in, once in each. At once if they are all
     * for one ballot
     *
     * @return whether it did
     */
    private boolean confirm() {
        final var attempt = attemptIn();
        if (attempt < 0 || hasConfirmed(attempt)) {
            return false;
        }
        final var quorum = votes.votes(attempt);
        if (quorum == null || quorum.ballot() == null && awaits(attempt, false)) {
            return false;
        }
        undecided = 0;
        final var builder = com.hellblazer.delos.fireflies.proto.ViewChange.newBuilder()
                                      .setObserver(node.getId().toDigeste())
                                      .setCurrent(currentView().toDigeste())
                                      .setAttempt(attempt)
                                      .setRun(run)
                                      .setConfirms(true);
        quorum.names().stream().map(Digest::toDigeste).forEach(builder::addNames);
        final var change = builder.build();
        if (!initiate(SignedViewChange.newBuilder()
                                      .setChange(change)
                                      .setSignature(node.signAsListed(change).toSig())
                                      .build())) {
            return false;
        }
        log.debug("Confirmed: {} attempt: {} view: {} on: {}", quorum.ballot(), attempt, currentView(), node.getId());
        return true;
    }

    /**
     * Finalize the view change
     */
    void finalizeViewChange() {
        if (!started.get()) {
            return;
        }
        // Capture InstallResult from inside lock for post-lock completion
        var installResult = new AtomicReference<ViewManagement.InstallResult>();
        viewChange(() -> recovering(() -> {
            // The votes may have counted before it was time. Left to itself it would look for votes on the next view
            final var counting = timers.remove(FINALIZE_VIEW_CHANGE);
            if (counting != null) {
                counting.cancel();
            }
            var won = votes.won();
            while (won == null && confirm()) {
                won = votes.won();
            }
            if (won != null && won.ballot().leaving().contains(node.getId())) {
                viewManagement.leave();
                awaitNobody();
                return;
            }
            if (won != null) {
                log.info("View consensus successful: {} confirmed by: {} cardinality: {} for: {} on: {}", won.ballot(),
                         won.said().size(), viewManagement.cardinality(), currentView(), node.getId());
                undecided = 0;
                final var proof = new HandedOn(currentView(), votes.proofOf(won), Set.copyOf(won.ballot().leaving()));
                // Capture result from atomic consensus operation, complete outside lock
                installResult.set(viewManagement.installCore(won.ballot()));
                handedOn = proof;
                // Not before, or a member that failed to install the view could vote twice in one attempt
                viewManagement.clearVote();
                // These votes were on the view that is now installed
                clearObservations();
                resume();
                // Always schedule next view change after successful consensus
                // The old timer in the map is stale (it may have already fired)
                // so we must replace it to ensure maybeViewChange is called for the new view
                scheduleViewChange();
                return;
            }
            final var attempt = attemptIn();
            if (attempt < 0) {
                // This member has not voted, and waits for the votes of the others. It may yet have to vote, as an observer
                // since or for a change it did not know of
                if (viewManagement.mayVote() && !timers.containsKey(SCHEDULED_VIEW_CHANGE)) {
                    scheduleViewChange();
                } else if (holdingBack && hasVotesFrom(viewManagement.nextAttempt())) {
                    hasten(1); // the others are ahead
                }
                awaitVoters(viewManagement.awaitsChange());
                scheduleFinalizeViewChange(1);
                return;
            }
            if (!hasConfirmed(attempt) || votes.confirmations(attempt) == null || awaits(attempt, true)) {
                log.info("View consensus undecided, attempt: {} votes: {} confirmations: {} required: {} for: {} on: {}",
                         attempt, votes.observersAt(ViewVotes.levelOf(attempt, false)),
                         votes.observersAt(ViewVotes.levelOf(attempt, true)), viewMajority(), currentView(),
                         node.getId());
                awaitVoters(viewManagement.awaitsChange());
                scheduleFinalizeViewChange(1);
                return;
            }
            undecided = 0;
            final var said = votesOf(attempt);
            final var max = leading(said);
            log.info("View consensus failed: {}, attempt: {} required: {} cardinality: {} for: {} on: {}", max, attempt,
                     viewMajority(), viewManagement.cardinality(), currentView(), node.getId());
            // If a ballot was confirmed the next vote is for that one. Else any will do. Observers that have shunned
            // different members, and vote for all that they know each time, would never agree. So they vote for what may
            // have a majority with the votes that are missing here, or for the changes that enough of them know
            viewManagement.voteAgain(attempt + 1, max.getCount() + missing(attempt, false) >= viewMajority()
                                                  ? max.getElement() : agreed(said));
            if (hasVotesFrom(attempt + 1)) {
                scheduleViewChange(1); // the others are ahead
            } else if (!isViewChangeScheduledOrOngoing()) {
                final var rounds = roundsAfter(attempt);
                scheduleViewChange(rounds);
                if (rounds > params.viewChangeRounds()) {
                    holdingBack = true;
                    scheduleFinalizeViewChange(1); // the votes that come meanwhile are counted
                }
            }
        }));

        // Complete the installation outside the write lock
        // This allows join callbacks to execute without blocking consensus
        var result = installResult.get();
        if (result != null) {
            viewManagement.completeInstall(result);
        }
    }

    /**
     * Test accessible
     *
     * @return The member that represents this View
     */
    public Node getNode() {
        return node;
    }

    /**
     * Get the set of shunned member IDs.
     * <p>
     * Shunned members have been garbage collected. One that was silent recovers with its next note, unless a view has left
     * it out before that. One that was shunned with {@link #shun} does not.
     * This returns a snapshot copy for thread safety.
     * </p>
     *
     * @return Unmodifiable set of shunned member Digest IDs
     */
    public Set<Digest> getShunnedMembers() {
        return Set.copyOf(shunned);
    }

    /**
     * Those of {@link #getShunnedMembers()} that were shunned with {@link #shun}. The others were only silent, which is not
     * a sign of anything worse.
     *
     * @return a copy of their ids
     */
    public Set<Digest> getBannedMembers() {
        return Set.copyOf(banned);
    }

    /**
     * Get a stream of participants that have active accusations.
     * <p>
     * Accused participants have one or more accusations pending on gossip rings.
     * They may still be active but are under suspicion.
     * </p>
     *
     * @return Stream of accused participants (snapshot at time of call)
     */
    public Stream<Participant> getAccusedMembers() {
        return context.active().filter(p -> p.getAccusationCount() > 0);
    }

    /**
     * Shun a member, preventing further communication.
     * <p>
     * This is the public API for Byzantine response actions. The member will be
     * garbage collected and added to the shunned set, and stays there until a view leaves it out. This holds from now on
     * also for one that is shunned already, as it was silent. This operation is idempotent; the second time it returns
     * false and changes nothing.
     * </p>
     *
     * @param memberId The Digest ID of the member to shun
     * @return CompletableFuture completing with true if member was shunned, false if this was called for it before, it is
     * not found or this member itself
     */
    public CompletableFuture<Boolean> shun(Digest memberId) {
        if (node.getId().equals(memberId)) {
            log.warn("Not shunning itself on: {}", node.getId());
            return CompletableFuture.completedFuture(false);
        }
        return CompletableFuture.supplyAsync(() -> stable(() -> {
            var member = context.getMember(memberId);
            if (member == null) {
                log.debug("Member not found for shunning: {} on: {}", memberId, node.getId());
                return false;
            }
            boolean silent;
            synchronized (member) { // its note may be about to take it back
                if (!banned.add(memberId)) {
                    log.debug("Member already shunned: {} on: {}", memberId, node.getId());
                    return false;
                }
                silent = shunned.contains(memberId);
            }
            if (!silent) {
                gc(member);
            }
            log.info("Shunned member: {} on: {}", memberId, node.getId());
            return true;
        }), scheduler);
    }

    boolean hasMajorityObservations(boolean bootstrap) {
        // Votes of a later attempt are only here with a majority of the first
        return bootstrap && context.size() == 1 || votes.votes(0) != null;
    }

    boolean hasPendingRebuttals() {
        return !pendingRebuttals.isEmpty();
    }

    boolean hasOngoingViewChange() {
        return timers.containsKey(FINALIZE_VIEW_CHANGE);
    }

    boolean isObservationsEmpty() {
        return votes.isEmpty();
    }

    /**
     * Check if a view change is scheduled or ongoing.
     * Scheduled: timer exists in timers map
     * Ongoing: the votes are to be counted
     */
    boolean isViewChangeScheduledOrOngoing() {
        return timers.containsKey(SCHEDULED_VIEW_CHANGE) || hasOngoingViewChange();
    }

    ByteString run() {
        return run;
    }

    /**
     * Say it, once it is stored
     *
     * @return whether it is said
     */
    boolean initiate(SignedViewChange viewChange) {
        var said = new Said(viewChange, digestAlgo);
        synchronized (cast) {
            if (!started.get()) {
                return false;
            }
            try {
                voteStore.store(said(said));
            } catch (RuntimeException e) {
                log.error("Not said, as it cannot be stored: {} view: {} on: {}", said.level, currentView(),
                          node.getId(), e);
                return false;
            }
            cast.put(said.level, said);
            votes.put(said);
            return true;
        }
    }

    /**
     * The gateways have given the view that this member starts in. It may have been there before, or in a later one that
     * they have not come to yet, and have voted. If what is stored cannot be read it is silent in this group.
     */
    void recall() {
        synchronized (cast) {
            if (!started.get()) {
                return; // the store is closed
            }
            try {
                takeUp();
            } catch (RuntimeException e) {
                log.error("Silent, as the stored votes cannot be read on: {}", node.getId(), e);
                clearObservations();
                viewManagement.remember(CastVotes.newBuilder().setHeight(Long.MAX_VALUE).build());
            }
        }
    }

    private void takeUp() {
        final var listed = viewManagement.listed(node.getId());
        if (listed != null && listed.run().equals(run) && !node.holds(listed.seal())) {
            // Started again with other keys than the view lists. Nobody would know why this run is silent
            log.warn("Another run, as the keys of the one that is listed are gone: {} on: {}", currentView(), node.getId());
            run = newRun(voteStore, digestAlgo);
        }
        final var stored = voteStore.load().filter(votes -> votes.getRun().equals(run)).orElse(null);
        final var origin = viewManagement.origin().toDigeste();
        if (stored == null || !stored.hasLink() || stored.getOrigin().equals(origin)) {
            left = stored == null ? List.of() : stored.getLeftList();
            viewManagement.remember(stored != null && stored.hasLink() ? stored : null);
        } else if (stored.getLeftList().contains(origin)) {
            log.warn("Silent, as it is not known what was said in this group before: {} on: {}", currentView(),
                     node.getId());
            viewManagement.remember(stored.toBuilder().setHeight(Long.MAX_VALUE).build());
        } else {
            // The group was formed anew, and this member has said nothing in it
            left = Stream.concat(stored.getLeftList().stream(), Stream.of(stored.getOrigin())).toList();
            viewManagement.remember(null);
        }
        resume();
    }

    /** Take up what this member has said in the current view before it started */
    private void resume() {
        final var last = viewManagement.saidBefore();
        if (last == null) {
            return;
        }
        last.getFollowsList().stream().map(signed -> new Said(signed, digestAlgo)).forEach(votes::put);
        for (var signed : last.getSaidList()) {
            var said = new Said(signed, digestAlgo);
            cast.put(said.level, said);
            votes.put(said);
        }
        viewManagement.resume(last.getSaidList().stream().map(SignedViewChange::getChange).toList());
        log.info("Goes on after: {} votes and confirmations in: {} on: {}", last.getSaidCount(), currentView(),
                 node.getId());
    }

    private CastVotes said(Said next) {
        final var own = new ArrayList<>(cast.values());
        if (next != null) {
            own.add(next);
        }
        return CastVotes.newBuilder()
                        .setRun(run)
                        .setOrigin(viewManagement.origin().toDigeste())
                        .addAllLeft(left)
                        .setLink(currentView().toDigeste())
                        .setHeight(viewManagement.height())
                        .addAllSaid(own.stream().map(Said::signed).toList())
                        .addAllFollows(votes.proofOf(own)
                                            .stream()
                                            .filter(said -> !said.observer.equals(node.getId()))
                                            .map(Said::signed)
                                            .toList())
                        .build();
    }

    void introduced() {
        introduced.set(true);
    }

    BiConsumer<? super Bound, ? super Throwable> join(Duration duration, long startNanos) {
        return viewManagement.join(duration, startNanos);
    }

    /**
     * Announce the view just installed and queue the notification of it for every listener. The caller announces as its
     * view is installed, under the lock: in installCore, or in join() for a joiner's first view. So announcements are
     * made in install order and each carries the identifier and membership of its own install. Nothing is announced
     * unless the View is started. Never throws: the caller is part way through an install.
     *
     * @param installed the identifier of the view the caller installed; the live identifier may have been reset since
     * @return the pending delivery of this notification to each listener, empty if nothing was announced
     */
    List<CompletableFuture<Void>> notifyListeners(Digest installed, List<SelfAddressingIdentifier> joining,
                                                  List<Digest> leaving) {
        synchronized (announcements) {
            if (!started.get()) {
                return Collections.emptyList();
            }
            announcedViewId = installed; // published before any listener runs
            final var deliveries = new ArrayList<CompletableFuture<Void>>();
            try {
                final var viewChange = new ViewChange(context.asStatic(), installed, joining.stream()
                                                                                           .map(
                                                                                           SelfAddressingIdentifier::getDigest)
                                                                                           .toList(),
                                                      Collections.unmodifiableList(leaving));
                viewChangeListeners.forEach(
                (key, subscription) -> deliveries.add(queue(key, subscription, viewChange)));
            } catch (Throwable e) {
                log.error("Error notifying view change: {} on: {}", installed, node.getId(), e);
            }
            return deliveries;
        }
    }

    /**
     * Queue one notification behind those the listener has not yet been given. Called holding announcements
     */
    private CompletableFuture<Void> queue(String key, Subscription subscription, ViewChange viewChange) {
        if (subscription.pending.incrementAndGet() == BACKLOG_WARNING + 1) {
            log.warn("View change listener: {} is falling behind, more than: {} notifications pending on: {}", key,
                     BACKLOG_WARNING, node.getId());
        }
        // A delivery that could not be run must not fail the tail, which would stop the listener's queue
        subscription.tail = subscription.tail.thenRunAsync(() -> deliver(key, subscription, viewChange), delivery)
                                             .handle((_, failure) -> {
                                                 subscription.pending.decrementAndGet();
                                                 if (failure != null) {
                                                     log.error("View change: {} not delivered to: {} on: {}",
                                                               viewChange.diadem(), key, node.getId(), failure);
                                                 }
                                                 return null;
                                             });
        return subscription.tail;
    }

    /**
     * Deliver one notification. Never throws: a failed stage would stop the listener's queue
     */
    private void deliver(String key, Subscription subscription, ViewChange viewChange) {
        try {
            log.trace("Notifying: {} view change: {} cardinality: {} joins: {} leaves: {} on: {} ", key,
                      viewChange.diadem(), viewChange.context().size(), viewChange.joining().size(),
                      viewChange.leaving().size(), node.getId());
            if (!started.get() || viewChangeListeners.get(key) != subscription) {
                return; // Stopped, deregistered or replaced while this notification was queued
            }
            subscription.listener.accept(viewChange);
        } catch (Throwable e) {
            log.error("error in view change listener: {} on: {} ", key, node.getId(), e);
        }
    }

    /**
     * Process the updates of the supplied juicy gossip.
     *
     * @param gossip
     * @param from - the member that sent it
     */
    void processUpdates(Gossip gossip, Digest from) {
        processUpdates(gossip.getNotes().getUpdatesList(), gossip.getAccusations().getUpdatesList(),
                       gossip.getObservations().getUpdatesList(), gossip.getJoins().getUpdatesList(), from);
    }

    /**
     * Redirect the receiver to the correct ring, processing any new accusations
     *
     * @param member
     * @param gossip
     * @param ring
     */
    boolean redirect(Participant member, Gossip gossip, int ring) {
        if (gossip.getRedirect().equals(SignedNote.getDefaultInstance())) {
            log.warn("Redirect from: {} on ring: {} did not contain redirect member note on: {}", member.getId(), ring,
                     node.getId());
            return false;
        }
        final var redirect = new NoteWrapper(gossip.getRedirect(), digestAlgo);
        addToCurrentView(redirect, member.getId());
        processUpdates(gossip, member.getId());
        log.debug("Redirected from: {} to: {} on ring: {} on: {}", member.getId(), redirect.getId(), ring,
                  node.getId());
        return true;
    }

    /**
     * Remove the participant from the context
     *
     * @param digest
     */
    void remove(Digest digest) {
        var pending = pendingRebuttals.remove(digest);
        if (pending != null) {
            pending.cancel();
        }
        final var asking = rejoining.remove(digest);
        if (asking != null && asking.timer != null) {
            asking.timer.cancel();
        }
        log.info("Permanently removing {} member {} from context: {} view: {} on: {}",
                 context.isActive(digest) ? "active" : "failed", digest, context.getId(), currentView(), node.getId());
        context.remove(digest);
        withoutView.remove(digest);
        takeOff(digest);
        banned.remove(digest);
        if (metrics != null) {
            metrics.recordLeave();
        }
    }

    void cancelTimers() {
        timers.values().forEach(RoundScheduler.Timer::cancel);
        timers.clear();
    }

    void removeTimer(String timer) {
        timers.remove(timer);
    }

    void reset() {
        // CRITICAL: Must use static timeToLive() - see comment in constructor and Delos-8b7
        roundTimers.setRoundDuration(context.timeToLive());

        // Regenerate for new epoch
        node.nextNote();
    }

    void schedule(final Duration duration) {
        threads.start(Utils.wrapped(() -> gossip(duration), log));
    }

    /** Nothing calls this method, and CLEAR_OBSERVATIONS is used only here. */
    void scheduleClearObservations() {
        if (!started.get()) {
            return;
        }
        schedule(CLEAR_OBSERVATIONS, this::clearObservations, 1);
    }

    void scheduleFinalizeViewChange() {
        scheduleFinalizeViewChange(params.finalizeViewRounds());
    }

    void scheduleFinalizeViewChange(final int finalizeViewRounds) {
        //        log.trace("View change finalization scheduled: {} rounds for: {} joining: {} leaving: {} on: {}",
        //                  finalizeViewRounds, currentView(), joins.size(), context.getOffline().size(), node.getId());
        if (!started.get()) {
            return;
        }
        schedule(FINALIZE_VIEW_CHANGE, this::finalizeViewChange, finalizeViewRounds);
    }

    void scheduleViewChange() {
        scheduleViewChange(params.viewChangeRounds());
    }

    /**
     * Something has changed, so another vote may help. If the next one waits for longer than usual, it is to come after
     * these rounds at the latest
     */
    void hasten(int rounds) {
        final var next = timers.get(SCHEDULED_VIEW_CHANGE);
        if (holdingBack && next != null
        && next.getDeadline() - currentRound() > (long) rounds * context.timeToLive()) {
            scheduleViewChange(rounds);
            holdingBack = true; // something else may bring it still further forward
        }
    }

    void scheduleViewChange(final int viewChangeRounds) {
        holdingBack = false;
        log.trace("scheduleViewChange({}) for view: {} hasScheduled: {} on: {}",
                  viewChangeRounds, currentView(), timers.containsKey(SCHEDULED_VIEW_CHANGE), node.getId());
        if (!started.get()) {
            return;
        }
        schedule(SCHEDULED_VIEW_CHANGE, viewManagement::maybeViewChange, viewChangeRounds);
    }

    /**
     * Schedule the labelled timer and record it. Atomic per label, so the recorded timer is the one the round scheduler
     * will fire when two threads schedule at once
     */
    private void schedule(String label, Runnable action, int rounds) {
        timers.compute(label, (_, _) -> roundTimers.schedule(label, action, rounds));
    }

    <T> T stable(Callable<T> call) {
        final var lock = viewChange.readLock();
        lock.lock();
        try {
            return call.call();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            lock.unlock();
        }
    }

    void stable(Runnable r) {
        final var lock = viewChange.readLock();
        lock.lock();
        try {
            r.run();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Cancel the timer to track the accused member
     *
     * @param m
     */
    void stopRebuttalTimer(Participant m) {
        synchronized (m) {
            m.clearAccusations();
            var timer = pendingRebuttals.remove(m.getId());
            if (timer != null) {
                log.info("Cancelling accusation of: {} on: {}", m.getId(), node.getId());
                timer.cancel();
            }
        }
    }

    Stream<Digest> streamShunned() {
        return shunned.stream();
    }

    /**
     * Those of the shunned that a vote of this member leaves out. One that was only silent, and was given up on a moment
     * before, may have its answer on the way. The end of all waiting for a vote can come at just that moment.
     */
    Stream<Digest> streamLeaving() {
        return shunned.stream().filter(id -> banned.contains(id) || roundsUntilLeaving(id) == 0);
    }

    /** @return the rounds until the vote may leave out the first of those that are shunned, or 0 if there is one or none */
    long roundsUntilLeaving() {
        return shunned.stream().mapToLong(id -> banned.contains(id) ? 0 : roundsUntilLeaving(id)).min().orElse(0);
    }

    private long roundsUntilLeaving(Digest id) {
        final var since = givenUp.get(id);
        if (since == null) {
            return 1; // it is being taken back
        }
        final var young = ViewManagement.SHUN_QUIESCENCE_ROUNDS + (since.kept ? roundsToAnswer() : 0);
        final var nanos = params.quietTime().toNanos() + (since.kept ? params.rebuttalTime().toNanos() : 0);
        final var rounds = young - (currentRound() - since.round);
        return rounds > 0 ? rounds : System.nanoTime() - since.nanos < nanos ? 1 : 0;
    }

    /** A new view keeps those that are shunned. They have to hear of it and make a note for it, so their time begins anew */
    void keepShunned() {
        givenUp.replaceAll((_, _) -> new GivenUp(System.nanoTime(), currentRound(), true));
    }

    /** @return whether the member was shunned */
    private boolean takeOff(Digest id) {
        final var was = shunned.remove(id);
        givenUp.remove(id);
        return was;
    }

    /** @return the rounds that an accused member has to answer. It also has {@link Parameters#rebuttalTime()} */
    int roundsToAnswer() {
        return roundsToAnswer(context.timeToLive());
    }

    static int roundsToAnswer(int timeToLive) {
        return answerTimes(timeToLive) * timeToLive;
    }

    /**
     * Over a slow network the rounds go on while the calls are under way, and an answer can take dozens of them in a small
     * group too. So only large groups have less than the square of the time to live
     */
    private static int answerTimes(int timeToLive) {
        return Math.min(timeToLive, MAX_ANSWER_TIMES);
    }

    void tick() {
        roundTimers.tick();
        countArrived();
    }

    /**
     * Votes and confirmations count in the round in which they have come, if they decide something. The timer of
     * {@link #scheduleFinalizeViewChange()} is for all else: votes that differ, and those that do not come.
     */
    private void countArrived() {
        if (votes.takeArrived() && started.get() && stable(this::decides)) {
            finalizeViewChange();
        }
    }

    /** @return whether what is here installs a view, or is a majority of equal votes that this member has yet to confirm */
    private boolean decides() {
        if (!viewManagement.takesPart()) {
            return false;
        }
        if (votes.hasWon()) {
            return true;
        }
        final var attempt = attemptIn();
        if (attempt < 0 || hasConfirmed(attempt)) {
            return false;
        }
        final var quorum = votes.votes(attempt);
        return quorum != null && quorum.ballot() != null;
    }

    /**
     * @return the current round number from the round scheduler
     */
    int currentRound() {
        return roundTimers.get();
    }

    /** The ids of a view's members are combined into the id of the view, so they are all of its algorithm */
    boolean validate(SelfAddressingIdentifier identifier) {
        return identifier.getDigest().getAlgorithm() == digestAlgo && validation.validate(identifier);
    }

    void viewChange(Runnable r) {
        //        log.error("Enter view change on: {}", node.getId());
        final var lock = viewChange.writeLock();
        lock.lock();
        try {
            r.run();
            //            log.error("Exit view change on: {}", node.getId());
        } catch (Throwable t) {
            log.error("Error during view change on: {}", node.getId(), t);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Gossip with the member
     *
     * @param ring - the index of the gossip ring the gossip is originating from in this view
     * @param link - the outbound communications to the paired member
     * @param view - the view the exchange began in
     */
    protected Gossip gossip(Fireflies link, int ring, Digest view) {
        if (shunned.contains(link.getMember().getId())) {
            if (metrics != null) {
                metrics.recordShunnedGossip();
            }
            return null;
        }

        return ask(link, ring, view, Entropy.nextBitsStreamInt(FULL_EXCHANGE) == 0);
    }

    /**
     * Most of the time the other member has the same as this one, and to find that out takes one digest. Only if it has
     * not, or does not know offers yet, does it get the filters. It is the same member that gets them, and at once, as
     * another one may lack something else.
     *
     * @param full whether to send the filters without an offer first
     * @return the answer, or null if there is none
     */
    Gossip ask(Fireflies link, int ring, Digest view, boolean full) {
        if (!full && viewManagement.joined()) {
            final var answer = call(link, ring, view, stable(() -> asks(ring).setOffer(offer().toDigeste()).build()));
            if (answer == null || answer.getCompared() == Compared.SAME || answer.hasRedirect()) {
                return answer;
            }
        }
        return call(link, ring, view, stable(() -> asks(ring).setGossip(commonDigests()).build()));
    }

    /** @return the answer to the request, or null if there is none, which may be a reason to accuse the member */
    private Gossip call(Fireflies link, int ring, Digest view, SayWhat request) {
        final var p = (Participant) link.getMember();
        try {
            final var answer = link.gossip(request);
            hasView(p.getId());
            return answer;
        } catch (StatusRuntimeException sre) {
            if (request.hasOffer() && sre.getStatus().getCode() == Status.Code.INTERNAL) {
                // A release before the offers fails for want of the filters. That is no reason to accuse the member
                return Gossip.getDefaultInstance();
            }
            if (isAnswer(sre)) {
                hasView(p.getId());
            }
            switch (sre.getStatus().getCode()) {
            case PERMISSION_DENIED:
                log.trace("Rejected gossip: {} view: {} from: {} on: {}", sre.getStatus(), currentView(), p.getId(),
                          node.getId());
                failed(p, ring, view, sre);
                break;
            case FAILED_PRECONDITION:
                log.trace("Failed gossip: {} view: {} from: {} on: {}", sre.getStatus(), currentView(), p.getId(),
                          node.getId());
                break;
            case DEADLINE_EXCEEDED:
                throw sre; // see exchange
            case UNAUTHENTICATED:
                // The keys of this node were replaced since it connected. The next connection shows the new ones
                log.debug("Not the current keys for gossip view: {} from: {} on: {}", currentView(), p.getId(),
                          node.getId());
                break;
            case RESOURCE_EXHAUSTED:
                log.trace("Resource exhausted for gossip: {} view: {} from: {} on: {}", sre.getStatus(), currentView(),
                          p.getId(), node.getId());
                break;
            case CANCELLED:
                log.trace("Communication cancelled for gossip view: {} from: {} on: {}", currentView(), p.getId(),
                          node.getId());
                break;
            case NOT_FOUND:
                log.trace("Service not found for gossip view: {} from: {} on: {}", currentView(), p.getId(),
                          node.getId());
                hasNoView(p, ring, view, sre);
                break;
            case UNAVAILABLE:
                // All UNAVAILABLE errors indicate the target is unreachable and should be accused
                // Previously exempted "Could not find server" and "Channel shutdown" as temporary conditions,
                // but these are also permanent when a server is intentionally shut down
                log.trace("Communication unavailable for gossip view: {} from: {} on: {}", currentView(), p.getId(),
                          node.getId());
                unavailable(p, ring, view, sre);
                break;
            default:
                log.debug("Error gossiping: {} view: {} from: {} on: {}", sre.getStatus(), currentView(), p.getId(),
                          node.getId());
                failed(p, ring, view, sre);
                break;

            }
            return null;
        } catch (Throwable e) {
            log.debug("Exception gossiping joined: {} with: {} view: {} on: {}", viewManagement.joined(), p.getId(),
                      currentView(), node.getId(), e);
            failed(p, ring, view, e);
            return null;
        }

    }

    private SayWhat.Builder asks(int ring) {
        return SayWhat.newBuilder()
                      .setView(currentView().toDigeste())
                      .setNote(node.getNote().getWrapped())
                      .setRing(ring);
    }

    /**
     * Add an inbound accusation to the view.
     *
     * @param accusation
     */
    boolean add(AccusationWrapper accusation) {
        Participant accuser = context.getMember(accusation.getAccuser());
        Participant accused = context.getMember(accusation.getAccused());
        if (accuser == null || accused == null) {
            log.trace("Accusation discarded, accused: {} or accuser: {} do not exist in view on: {}",
                      accusation.getAccused(), accusation.getAccuser(), node.getId());
            return false;
        }
        if (accuser.equals(node)) {
            // Those that it makes are held as they are made. Whoever had its key can have made this one
            log.trace("Accusation discarded, of: {} in the name of this node: {}", accused.getId(), node.getId());
            return false;
        }
        if (!context.validRing(accusation.getRingNumber())) {
            log.trace("Accusation discarded, invalid ring: {} on: {}", accusation.getRingNumber(), node.getId());
            return false;
        }

        if (!currentView().equals(accusation.currentView())) {
            log.trace("Accusation discarded, view: {} != current: {} on: {}", accusation.currentView(), currentView(),
                      node.getId());
            return false;
        }

        if (accused.getNote() == null) {
            // Its epoch is not known here, so the accusation may be of a note that it has replaced. It comes again by gossip
            log.trace("Accusation discarded, no note of: {} on: {}", accused.getId(), node.getId());
            return false;
        }

        if (accused.getEpoch() != accusation.getEpoch()) {
            log.trace("Accusation discarded, epoch: {}  for: {} != epoch: {} on: {}", accusation.getEpoch(),
                      accused.getId(), accused.getEpoch(), node.getId());
            return false;
        }

        if (!accused.getNote().getEstablishment().equals(accusation.getEstablishment())) {
            log.trace("Accusation discarded, of a note with other keys of: {} on: {}", accused.getId(), node.getId());
            return false;
        }

        if (accused.isDisabled(accusation.getRingNumber())) {
            log.trace("Accusation discarded, Member: {} accused on disabled ring: {} by: {} on: {}", accused.getId(),
                      accusation.getRingNumber(), accuser.getId(), node.getId());
            return false;
        }

        if (changesNothing(accusation, accuser, accused)) {
            // Every partner sends it again, as it is not held. When many are accused at once, checking all these signatures
            // can take so long that members in good health are late to answer, and are accused as well
            log.trace("Accusation discarded, of: {} by: {} ring: {} changes nothing on: {}", accused.getId(),
                      accuser.getId(), accusation.getRingNumber(), node.getId());
            return false;
        }

        if (!verify(accuser.getIdentifier(), accusation.getSignature(),
                    accusation.getWrapped().getAccusation().toByteString())) {
            log.debug("Accusation discarded, accusation by: {} accused: {} signature invalid on: {}", accuser.getId(),
                      accused.getId(), node.getId());
            return false;
        }

        return add(accusation, accuser, accused);
    }

    /** @return whether the member is one that accuses those that follow it on a ring: neither accused nor given up on */
    private boolean isLive(Participant member) {
        return !member.isAccused() && !shunned.contains(member.getId());
    }

    /**
     * @return whether {@link #add(AccusationWrapper, Participant, Participant)} would discard the accusation, whoever
     * has signed it
     */
    private boolean changesNothing(AccusationWrapper accusation, Participant accuser, Participant accused) {
        if (node.equals(accused)) {
            return false; // to be rebutted
        }
        var ring = accusation.getRingNumber();
        var held = accused.getAccusation(ring);
        if (held != null) {
            var current = context.getMember(held.getAccuser());
            return current != null && (current.equals(accuser) || !context.isBetween(ring, current, accuser, accused));
        }
        return !shunned.contains(accused.getId()) && !accuser.equals(
        context.predecessor(ring, accused, m -> isLive(m) || m.equals(accuser)));
    }

    /**
     * Add an accusation into the view,
     *
     * @param accusation
     * @param accuser
     * @param accused
     */
    private boolean add(AccusationWrapper accusation, Participant accuser, Participant accused) {
        if (node.equals(accused)) {
            node.rebut(accusation);
            return false;
        }
        if (!context.validRing(accusation.getRingNumber())) {
            return false;
        }

        var acc = accused.getAccusation(accusation.getRingNumber());
        if (acc != null) {
            var currentAccuser = context.getMember(acc.getAccuser());
            if (currentAccuser == null || !currentAccuser.equals(accuser)) {
                if (currentAccuser == null || context.isBetween(accusation.getRingNumber(), currentAccuser, accuser,
                                                                accused)) {
                    if (!hold(accusation, accused)) {
                        return false;
                    }
                    log.info("{} accused by: {} on ring: {} (replacing: {}) on: {}", accused.getId(), accuser.getId(),
                             accusation.getRingNumber(), acc.getAccuser(), node.getId());
                    if (metrics != null) {
                        metrics.recordAccusation();
                    }
                    return true;
                } else {
                    log.debug("{} accused by: {} on ring: {} discarded as not closer than: {} on: {}", accused.getId(),
                              accuser.getId(), accusation.getRingNumber(), currentAccuser.getId(), node.getId());
                    return false;
                }
            } else {
                log.debug("{} accused by: {} on ring: {} discarded as redundant: {} on: {}", accused.getId(),
                          accuser.getId(), accusation.getRingNumber(), currentAccuser.getId(), node.getId());
                return false;
            }
        } else {
            boolean had;
            synchronized (accused) { // or its note takes it back, and this has no timer
                had = shunned.contains(accused.getId());
                if (had) {
                    accused.addAccusation(accusation);
                }
            }
            if (had) {
                if (metrics != null) {
                    metrics.recordAccusation();
                }
                return false;
            }
            var predecessor = context.predecessor(accusation.getRingNumber(), accused,
                                                  m -> isLive(m) || m.equals(accuser));
            if (accuser.equals(predecessor)) {
                if (!hold(accusation, accused)) {
                    return false;
                }
                log.info("{} accused by: {} on ring: {} (timer started) on: {}", accused.getId(), accuser.getId(),
                         accusation.getRingNumber(), node.getId());
                if (metrics != null) {
                    metrics.recordAccusation();
                }
                return true;
            } else {
                log.debug("{} accused by: {} on ring: {} discarded as not predecessor: {} on: {}", accused.getId(),
                          accuser.getId(), accusation.getRingNumber(), predecessor.getId(), node.getId());
                return false;
            }
        }
    }

    /**
     * A member that was given up on as it was silent is back once there is a note of it for the present view that comes
     * after the one held, see {@link #replaces(NoteWrapper, NoteWrapper)}. One that is dead makes none. One that was shunned
     * for what it did stays so, whatever it says.
     */
    private boolean isBack(NoteWrapper note) {
        return shunned.contains(note.getId()) && !banned.contains(note.getId()) && currentView().equals(note.currentView());
    }

    private boolean add(NoteWrapper note, Digest from) {
        if (shunned.contains(note.getId()) && !isBack(note)) {
            log.trace("Note: {} is shunned on: {}", note.getId(), node.getId());
            // The member that passed it on may still take the replaced keys
            otherKeys(note, from, () -> {
            });
            if (metrics != null) {
                metrics.recordFilteredNote();
            }
            return false;
        }
        if (!viewManagement.contains(note.getId())) {
            log.debug("Note: {} is not a member  on: {}", note.getId(), node.getId());
            if (metrics != null) {
                metrics.recordFilteredNote();
            }
            return false;
        }

        if (!viewManagement.isOfJoin(note) && !isValidMask(note.getMask(), context)) {
            log.debug("Invalid mask of: {} cardinality: {} on: {}", note.getId(), note.getMask().cardinality(),
                      node.getId());
            if (metrics != null) {
                metrics.recordFilteredNote();
            }
            return false;
        }

        if (otherKeys(note, from, () -> addToCurrentView(note, null))) {
            return false;
        }

        return addToView(note);
    }

    /**
     * One with later keys comes after all with the keys before, whatever their epochs: whoever has a replaced key can
     * choose the epoch. Where no logs are kept the place that a note names is not checked, and the epoch alone counts.
     * One whose keys are not those known here any more is followed by any that has them: the log of a stranger can give
     * way to another one.
     *
     * @return true if the note is later than the other one of the member
     */
    boolean follows(NoteWrapper note, NoteWrapper other) {
        if (standing(note) == Verifiers.Standing.CURRENT && standing(other) != Verifiers.Standing.CURRENT) {
            return true;
        }
        var keys = standing(note) == Verifiers.Standing.UNCHECKED ? 0 : Long.compareUnsigned(
        note.getEstablishment().sequenceNumber(), other.getEstablishment().sequenceNumber());
        return keys > 0 || keys == 0 && note.getEpoch() > other.getEpoch();
    }

    /**
     * What a member says in the present view replaces what it said before that, also if it has begun to count its epochs
     * again since.
     */
    private boolean replaces(NoteWrapper note, NoteWrapper held) {
        var view = currentView();
        return follows(note, held) || view.equals(note.currentView()) && !view.equals(held.currentView())
        && note.getEstablishment().equals(held.getEstablishment());
    }

    private Verifiers.Standing standing(NoteWrapper note) {
        return verifiers.standing(note.getIdentifier(), note.getEstablishment());
    }

    /**
     * Whether a note is signed with other keys than the current ones known here. If they came later, or none are known,
     * the member that passed it on is asked for the events, as it took the note itself. If they were replaced, it is
     * told so, as it may not know. The view is not held up by that.
     *
     * @param from  - the member that passed it on, or null to ask and tell nobody
     * @param again - takes the note, called in the view once the events are known
     */
    private boolean otherKeys(NoteWrapper note, Digest from, Runnable again) {
        var identifier = note.getIdentifier();
        return switch (standing(note)) {
            case CURRENT, UNCHECKED -> false;
            case UNKNOWN -> {
                aside(from, note.getId(), MAX_STRANGERS, link -> {
                    var log = KERL_.newBuilder();
                    var verdict = verifiers.meet(identifier, after -> {
                        var events = link.keyEvents(keyEventsAfter(identifier, after));
                        log.addAllEvents(events.getEventsList());
                        return events;
                    }, theirs -> verify(note, theirs));
                    if (verdict == FirstSight.Verdict.TAKE
                    || verdict == FirstSight.Verdict.RETRY && adopt(note, from, log.build())) {
                        stable(() -> {
                            if (viewManagement.contains(note.getId())) {
                                keep(List.of(identifier));
                            }
                            again.run();
                        });
                    }
                });
                yield true;
            }
            case LATER -> {
                askForKeys(identifier, note.getId(), from, again);
                yield true;
            }
            case REPLACED -> {
                verifiers.establishment(identifier).ifPresent(current -> aside(from, note.getId(), link -> link.rotated(
                Rotated.newBuilder().setIdentifier(identifier.toIdent()).setEstablishment(establishedBy(current)).build())));
                compareAgain(identifier, note.getId(), from);
                yield true;
            }
        };
    }

    /**
     * The note of a member names other keys than those of the log held. If no view has installed it, that log may be the
     * false one of the two. Once it is dropped the note is asked for again, as any that is not held.
     */
    private void compareAgain(Identifier identifier, Digest id, Digest from) {
        if (from != null && asides.begin(node.getId(), id, params.maximumTxfr())) {
            threads.start(Utils.wrapped(() -> {
                try {
                    verifiers.compareAgain(identifier);
                } finally {
                    asides.end(node.getId(), id);
                }
            }, log));
        }
    }

    /**
     * The view has installed the member, but its log could not be compared here
     *
     * @param from - the member that sent the log. Only the successors of this node count, as few enough of them are
     *             faulty
     * @return whether the keys are known now
     */
    private boolean adopt(NoteWrapper note, Digest from, KERL_ log) {
        var identifier = note.getIdentifier();
        if (!viewManagement.contains(note.getId()) || context.bftSubset(node.getId())
                                                             .stream()
                                                             .noneMatch(m -> m.getId().equals(from))
        || !memberLogs.agreed(currentView(), identifier, from, log, context.toleranceLevel())) {
            return false;
        }
        if (!verifiers.adopt(identifier, log)) {
            return false;
        }
        View.log.info("Taken as the view did, the keys of: {} on: {}", note.getId(), node.getId());
        return true;
    }

    GatewayLogs gatewayLogs(int majority) {
        return new GatewayLogs(verifiers, majority, digestAlgo);
    }

    /** @return the log of the identifier up to its current keys, empty if none is kept here */
    List<KERL_> keysOf(List<Identifier> identifiers, int max) {
        return GatewayLogs.of(identifiers, verifiers, max);
    }

    KERL_ keysOf(Identifier identifier) {
        return verifiers.eventsAfter(identifier, null, Integer.MAX_VALUE);
    }

    /**
     * A view has installed these. From now on their logs bind, so each is compared once more before that. One that cannot
     * be compared now is kept, as the view goes on with it.
     */
    void installed(Collection<? extends Identifier> identifiers) {
        for (var identifier : identifiers) {
            threads.start(Utils.wrapped(() -> {
                var dropped = false;
                try {
                    dropped = verifiers.compareAgain(identifier);
                } catch (RuntimeException e) {
                    log.warn("Cannot compare the log of: {} on: {}", identifier, node.getId(), e);
                }
                if (!dropped) {
                    keep(List.of(identifier));
                }
            }, log));
        }
    }

    /** These are members now. Those that cannot be stored are tried again until they are, or a restart forgets them */
    void keep(Collection<? extends Identifier> identifiers) {
        try {
            verifiers.keep(identifiers);
        } catch (RuntimeException e) {
            log.error("Cannot keep the keys of: {} on: {}", identifiers, node.getId(), e);
            unkept.addAll(identifiers);
            if (started.get()) {
                schedule(KEEP_KEYS, this::keepAgain, params.viewChangeRounds());
            }
        }
    }

    private void keepAgain() {
        timers.remove(KEEP_KEYS);
        var again = List.copyOf(unkept);
        again.forEach(unkept::remove);
        threads.start(Utils.wrapped(() -> keep(again), log)); // the store may be slow, and this is a round
    }

    /**
     * Take the log that comes with a request to join, so that the note can be verified. This may ask others, so it is
     * not called in the view.
     */
    void meet(NoteWrapper note, KERL_ keys) {
        switch (verifiers.meet(note.getIdentifier(), keys, theirs -> verify(note, theirs))) {
            case TAKE -> {
            }
            case REFUSE -> {
                log.warn("Refused the keys of: {} on: {}", note.getId(), node.getId());
                throw new StatusRuntimeException(Status.INVALID_ARGUMENT.withDescription("Invalid keys"));
            }
            case RETRY -> throw new StatusRuntimeException(
            Status.UNAVAILABLE.withDescription("Cannot compare the keys now"));
        }
    }

    /** @param again - called in the view if there are new keys */
    private void askForKeys(Identifier identifier, Digest id, Digest from, Runnable again) {
        aside(from, id, link -> {
            if (verifiers.learn(identifier, after -> link.keyEvents(keyEventsAfter(identifier, after)))) {
                log.debug("New keys of: {} from: {} on: {}", id, from, node.getId());
                stable(again);
            } else {
                verifiers.compareAgain(identifier); // the later keys may not go on from the log held
            }
        });
    }

    /**
     * Call a member about another one or itself, outside the view. There is one such call at a time for the two, and
     * no more to one member than it can send notes in a message.
     */
    private void aside(Digest to, Digest about, Consumer<Fireflies> call) {
        aside(to, about, params.maximumTxfr(), call);
    }

    /** @param limit - no call is made if there are that many to the member already */
    private void aside(Digest to, Digest about, int limit, Consumer<Fireflies> call) {
        var member = to == null ? null : context.getMember(to);
        if (member == null || member.equals(node)) {
            return;
        }
        if (!asides.begin(to, about, limit)) {
            return;
        }
        threads.start(Utils.wrapped(() -> {
            try (var link = comm.connect(member)) {
                if (link != null) {
                    call.accept(link);
                }
            } catch (StatusRuntimeException | IOException e) {
                log.debug("No answer about: {} from: {} : {} on: {}", about, to, e.toString(), node.getId());
            } finally {
                asides.end(to, about);
            }
        }, log));
    }

    private static EstablishedBy establishedBy(EstablishmentSeal seal) {
        return EstablishedBy.newBuilder()
                            .setSequenceNumber(seal.sequenceNumber())
                            .setDigest(seal.digest().toDigeste())
                            .build();
    }

    private KeyEventsAfter keyEventsAfter(Identifier identifier, Digest after) {
        var request = KeyEventsAfter.newBuilder().setIdentifier(identifier.toIdent());
        if (after != null) {
            request.setAfter(after.toDigeste());
        }
        return request.build();
    }

    /**
     * Add what an observer has said on the next view if it is for the current view.
     *
     * @see ViewVotes#takes(Said)
     */
    boolean add(SignedViewChange observation) {
        final Said said;
        final Digest inView;
        try {
            said = new Said(observation, digestAlgo);
            inView = Digest.from(observation.getChange().getCurrent());
        } catch (RuntimeException e) {
            log.debug("Unreadable vote on: {}", node.getId(), e);
            return false;
        }
        if (!viewManagement.isObserver(said.observer)) {
            log.trace("Invalid observer: {} current: {} on: {}", said.observer, currentView(), node.getId());
            return false;
        }
        if (!viewManagement.isOnCurrentView(observation.getChange())) {
            log.trace("Invalid view change: {} current: {} from {} on: {}", inView, currentView(), said.observer,
                      node.getId());
            return false;
        }
        if (!votes.takes(said) && !votes.isAnother(said)) {
            log.trace("Not taken, level: {} view: {} from: {} on: {}", said.level, inView, said.observer, node.getId());
            return false;
        }
        final var member = context.getMember(said.observer); // which may be shunned since it has voted
        if (member == null) {
            log.trace("Cannot validate view change: {} current: {} from: {} on: {}", inView, currentView(),
                      said.observer, node.getId());
            return false;
        }
        // The signature does not cover itself, so whoever passes it on could add to it
        if (!ViewVotes.isPlain(observation) || !namesMembers(observation.getChange())) {
            log.warn("Malformed view change: {} from: {} on: {}", inView, said.observer, node.getId());
            return false;
        }
        if (!isAsListed(said)) {
            return false;
        }
        log.trace("Observation, level: {} view change: {} from: {} on: {}", said.level, inView, said.observer,
                  node.getId());
        return votes.add(said);
    }

    boolean addJoin(SignedNote sn) {
        return addJoin(sn, null);
    }

    private boolean addJoin(SignedNote sn, Digest from) {
        final var note = new NoteWrapper(sn, digestAlgo);

        if (!currentView().equals(note.currentView())) {
            log.trace("Invalid join note view: {} current: {} from: {} on: {}", note.currentView(), currentView(),
                      note.getId(), node.getId());
            return false;
        }

        if (viewManagement.contains(note.getId())) {
            log.trace("Already a member, ignoring join note from: {} on: {}", note.currentView(), currentView(),
                      note.getId(), node.getId());
            return false;
        }

        if (!isValidMask(note.getMask(), context)) {
            log.warn("Invalid join note from: {} mask invalid: {} majority: {} on: {}", note.getId(), note.getMask(),
                     context.majority(), node.getId());
            return false;
        }

        if (!validate(note.getIdentifier())) {
            log.trace("Invalid join note from {} on: {}", note.getId(), node.getId());
            return false;
        }

        if (otherKeys(note, from, () -> addJoin(sn, null))) {
            return false;
        }

        if (!verify(note)) {
            log.debug("Invalid join note, signature invalid from: {} on: {}", note.getId(), node.getId());
            return false;
        }

        return viewManagement.addJoin(note);
    }

    /** Whether the member has joined with the note, and this node has none of it */
    private boolean isMissing(NoteWrapper note) {
        var member = context.getMember(note.getId());
        return (member == null || member.getNote() == null) && viewManagement.isOfJoin(note);
    }

    /**
     * add an inbound note to the view
     *
     * @param note
     */
    private boolean addToCurrentView(NoteWrapper note, Digest from) {
        if (!currentView().equals(note.currentView()) && !isMissing(note)) {
            log.trace("Ignoring note in invalid view: {} current: {} from {} on: {}", note.currentView(), currentView(),
                      note.getId(), node.getId());
            if (standing(note) == Verifiers.Standing.REPLACED) {
                // The member that passed it on may have none for this view, as those that know better hold theirs back
                otherKeys(note, from, () -> {
                });
            }
            if (metrics != null) {
                metrics.recordFilteredNote();
            }
            return false;
        }
        return add(note, from);
    }

    /**
     * If we monitor the target and haven't issued an alert, do so
     *
     * @param target
     */
    private void amplify(Participant target) {
        context.rings()
               .filter(
               ring -> !target.isDisabled(ring.getIndex()) && target.equals(ring.successor(node, context::isActive)))
               .forEach(ring -> {
                   log.trace("amplifying: {} ring: {} on: {}", target.getId(), ring.getIndex(), node.getId());
                   accuse(target, ring.getIndex(), new IllegalStateException("Amplifying accusation"));
               });
    }

    /**
     * <pre>
     * The member is live again: neither accused nor given up on.
     * As such, it may invalidate other accusations.
     * Let m_j be m's first live successor on ring r.
     * All accusations for members q between m and m_j:
     *   If m between accuser and q: invalidate accusation.
     *   If accused now is cleared, rerun for this member.
     * </pre>
     *
     * @param m
     */
    private void checkInvalidations(Participant m) {
        Deque<Participant> check = new ArrayDeque<>();
        check.add(m);
        while (!check.isEmpty()) {
            Participant checked = check.pop();
            if (!isLive(checked)) {
                continue; // accused again or given up on meanwhile, and what those before it say counts
            }
            context.rings().forEach(ring -> {
                for (Participant q : ring.successors(checked, this::isLive)) {
                    if (q.isAccusedOn(ring.getIndex())) {
                        invalidate(q, checked, ring, check);
                    }
                }
            });
        }
    }

    /**
     * @return the digests common for gossip with all neighbors
     */
    Digests commonDigests() {
        return Digests.newBuilder()
                      .setAccusationBff(getAccusationsBff(Entropy.nextSecureLong(), params.fpr()).toBff())
                      .setNoteBff(getNotesBff(Entropy.nextSecureLong(), params.fpr()).toBff())
                      .setJoinBiff(viewManagement.getJoinsBff(Entropy.nextSecureLong(), params.fpr()).toBff())
                      .setObservationBff(getObservationsBff(Entropy.nextSecureLong(), params.fpr()).toBff())
                      .build();
    }

    /**
     * All that this member would offer to one that has nothing, before the limits on the size of a message. If two would
     * offer the same, neither has anything for the other. What only one of them takes, such as a vote that the
     * other has refused or the note of a member that it has shunned, makes them differ for as long as that lasts. That
     * costs the filters, and hides nothing.
     *
     * @return the digest of it. It is made anew each time, as much changes it: the keys of others, who is shunned, the view
     */
    Digest offer() {
        return offer(digestAlgo, List.of(offeredNotes().map(NoteWrapper::getHash).toList(),
                                         offeredAccusations().map(AccusationWrapper::getHash).toList(),
                                         votes.toPassOn().stream().map(Said::hash).toList(),
                                         viewManagement.offeredJoins().map(NoteWrapper::getHash).toList()));
    }

    /**
     * A sum of the hashes would not do. A liar can make as many votes as it likes, and so two sets with the same sum.
     *
     * @param kinds the hashes of each kind of message, in any order
     */
    static Digest offer(DigestAlgorithm algorithm, List<List<Digest>> kinds) {
        final var hashes = kinds.stream().mapToInt(List::size).sum();
        final var all = ByteBuffer.allocate(kinds.size() * Integer.BYTES + hashes * algorithm.digestLength());
        for (var kind : kinds) {
            all.putInt(kind.size());
            final var sorted = kind.toArray(Digest[]::new);
            Arrays.sort(sorted);
            for (var hash : sorted) {
                for (long part : hash.getLongs()) {
                    all.putLong(part);
                }
            }
        }
        return algorithm.digest(all.array(), all.position());
    }

    private Stream<NoteWrapper> offeredNotes() {
        final var current = currentView();
        return context.active()
                      .filter(m -> !shunned.contains(m.getId()))
                      .map(Participant::getNote)
                      .filter(Objects::nonNull)
                      .filter(note -> current.equals(note.currentView()) || viewManagement.isOfJoin(note))
                      .filter(note -> standing(note) != Verifiers.Standing.REPLACED);
    }

    private Stream<AccusationWrapper> offeredAccusations() {
        final var current = currentView();
        return context.allMembers()
                      .flatMap(Participant::getAccusations)
                      .filter(accusation -> current.equals(accusation.currentView()));
    }

    /** Garbage collects the member, whatever it says meanwhile */
    void gc(Participant member) {
        gc(member, null);
    }

    /**
     * Garbage collects the member. It is now shunned, until it is back with a later note or a view leaves it out
     *
     * @param member
     * @param about - the note that it did not answer for. If it has another one by now it is not given up on. Null for any
     */
    void gc(Participant member, NoteWrapper about) {
        if (about != null && member.getNote() != about) {
            return;
        }
        if (context.isActive(member)) {
            amplify(member);
        }
        synchronized (member) {
            if (about != null && member.getNote() != about) {
                return;
            }
            givenUp.putIfAbsent(member.getId(), new GivenUp(System.nanoTime(), currentRound(), false));
            shunned.add(member.getId());
            // Only now, as this member's own accusation above gives it time as well, and the vote would wait for that
            var pending = pendingRebuttals.remove(member.getId());
            if (pending != null) {
                pending.cancel();
            }
        }
        log.debug("Garbage collecting: {} view: {} on: {}", member.getId(), viewManagement.currentView(), node.getId());
        // The locks of the context are not taken under that of the member. So this and recover() look again after it
        context.offline(member);
        if (!shunned.contains(member.getId())) {
            recover(member); // it is back meanwhile
        }
        viewManagement.gc(member);

        // Note: View change scheduling happens in viewManagement.gc() with stabilization window
        // ViewManagement.gc() calls scheduleViewChange(15) for event-driven leave handling
    }

    /**
     * @param seed
     * @param p
     * @return the bloom filter containing the digests of known accusations
     */
    private BloomFilter<Digest> getAccusationsBff(long seed, double p) {
        var n = Math.max(params.minimumBiffCardinality(), context.cardinality());
        BloomFilter<Digest> bff = new BloomFilter.DigestBloomFilter(seed, n, 1.0 / (double) n);
        context.allMembers()
               .flatMap(Participant::getAccusations)
               .filter(Objects::nonNull)
               .collect(Utils.toShuffledList())
               .forEach(m -> bff.add(m.getHash()));
        return bff;
    }

    /**
     * @param seed
     * @param p
     * @return the bloom filter containing the digests of known notes
     */
    private BloomFilter<Digest> getNotesBff(long seed, double p) {
        var n = Math.max(params.minimumBiffCardinality(), context.cardinality());
        BloomFilter<Digest> bff = new BloomFilter.DigestBloomFilter(seed, n, 1.0 / (double) n);
        // One with replaced keys is left out, so that whoever has it still offers it and is told of the rotation
        context.allMembers()
               .map(m -> m.getNote())
               .filter(e -> e != null)
               .filter(note -> standing(note) != Verifiers.Standing.REPLACED)
               .forEach(note -> bff.add(note.getHash()));
        return bff;
    }

    /**
     * @param seed
     * @param p
     * @return the bloom filter containing the digests of known observations
     */
    private BloomFilter<Digest> getObservationsBff(long seed, double p) {
        var hashes = votes.known().stream().collect(Utils.toShuffledList());
        var n = Math.max(params.minimumBiffCardinality(), hashes.size());
        BloomFilter<Digest> bff = new BloomFilter.DigestBloomFilter(seed, n, 1.0 / (double) n);
        hashes.forEach(bff::add);
        return bff;
    }

    /**
     * Gossip with the member on the ring, unless the last exchange with it there is still under way. If a call is not
     * answered in time, that may be due to the connection: it is replaced, and the exchange tried once more. The member
     * is accused if that is not answered either. One that refuses the connection has no process there, and is accused at
     * once.
     *
     * @return the exchange under way, complete when it has ended in whatever way
     */
    CompletableFuture<Void> exchange(Participant member, int ring) {
        if (member.getNote() == null) {
            return CompletableFuture.completedFuture(null); // Nothing says yet where it is
        }
        var key = new Exchange(member.getId(), ring);
        var ended = new CompletableFuture<Void>();
        var underWay = exchanges.putIfAbsent(key, ended);
        if (underWay != null) {
            return underWay;
        }
        var view = currentView();
        threads.start(Utils.wrapped(() -> {
            try {
                if (tryExchange(member, ring, view) != null && started.get() && view.equals(currentView())) {
                    var unanswered = tryExchange(member, ring, view);
                    if (unanswered != null) {
                        failed(member, ring, view, unanswered);
                    }
                }
            } finally {
                exchanges.remove(key);
                ended.complete(null);
            }
        }, log));
        return ended;
    }

    /** @return why, if a call was not answered in time, else null. The next try is on another connection then */
    private StatusRuntimeException tryExchange(Participant member, int ring, Digest view) {
        try (var link = comm.connect(member)) {
            if (link == null) {
                // Connection failed (router closed, network unavailable, etc.)
                // Accuse the member so failure detection proceeds
                log.debug("Connection failed to: {} on ring: {} on: {}", member.getId(), ring, node.getId());
                failed(member, ring, view, new IllegalStateException("Connection failed"));
                return null;
            }
            try {
                gossip(gossip(link, ring, view), member, link, ring, view);
            } catch (StatusRuntimeException e) {
                if (e.getStatus().getCode() != Status.Code.DEADLINE_EXCEEDED) {
                    throw e;
                }
                log.debug("Not answered in time by: {} on ring: {} view: {} on: {}: {}", member.getId(), ring, view,
                          node.getId(), e.getStatus().getDescription());
                link.retire();
                return e;
            }
        } catch (IOException e) {
            log.debug("Error closing link to: {} on: {}", member.getId(), node.getId(), e);
        }
        return null;
    }

    /**
     * Execute one round of gossip
     *
     * @param duration
     */
    private void gossip(Duration duration) {
        if (!started.get()) {
            return;
        }
        try {
            node.followKeys();
            var successors = context.successors(getNodeId(), context::isActive, getNode());
            // Filter out successors with null members to prevent gossip topology breaks
            var validSuccessors = new ArrayList<>(successors.stream()
                                                            .filter(s -> s.m() != null)
                                                            .toList());
            Collections.shuffle(validSuccessors);
            var underWay = new HashMap<Digest, List<CompletableFuture<Void>>>();
            for (var successor : validSuccessors) {
                if (!started.get()) {
                    return; // stopped during the pause
                }
                round();
                underWay.computeIfAbsent(successor.m().getId(), _ -> new ArrayList<>())
                        .add(exchange(successor.m(), successor.ring()));
                pause(duration);
            }
            if (validSuccessors.isEmpty()) {
                pause(duration); // or one that is alone would do nothing but rounds
            }
            awaitHalf(underWay.values());
        } catch (RuntimeException | Error e) {
            pause(duration); // or rounds that fail at once would follow each other without end
            throw e;
        } finally {
            // Tick MUST run on every gossip iteration to advance round timers, and the next one follows whatever happens
            try {
                round();
            } finally {
                schedule(duration);
            }
        }
    }

    private void round() {
        tick();
        if (currentRound() % RECONCILE_ROUNDS == 0) {
            askShunned();
        }
    }

    /**
     * Ask the next one of those that were silent whether it is back. Nobody else tells this member if all have given up on
     * each other. An answer that does not come accuses nobody.
     */
    void askShunned() {
        if (!started.get() || !viewManagement.takesPart()) {
            return;
        }
        final var last = asked;
        Stream.concat(last == null ? Stream.empty() : shunned.tailSet(last, false).stream(), shunned.stream())
              .filter(id -> !banned.contains(id))
              .findFirst()
              .ifPresent(id -> {
                  asked = id;
                  aside(id, id, link -> reconcile(id, link::reconcile));
              });
    }

    /** If the member has given up on this one too, it hears of the note made for that at once */
    void reconcile(Digest with, UnaryOperator<Estranged> call) {
        for (int i = 0; i < 2; i++) {
            final var request = stable(() -> estranged(with));
            if (request == null) {
                return;
            }
            final var answer = call.apply(request);
            if (!stable(() -> hear(answer, with, true))) {
                return;
            }
        }
    }

    /** @return what this member has to say to the other, or null if that is no member */
    private Estranged estranged(Digest to) {
        final var member = context.getMember(to);
        if (member == null) {
            return null;
        }
        final var builder = Estranged.newBuilder()
                                     .setView(currentView().toDigeste())
                                     .setNote(node.getNote().getWrapped())
                                     .setShunned(shunned.contains(to));
        final var held = member.getNote();
        return held == null ? builder.build() : builder.setHeld(held.getWrapped()).build();
    }

    /**
     * Take the note of the member itself, as any other. If it has given up on this one, that ends with a note after the one
     * that it holds.
     *
     * @param answers - whether it was asked just now. Otherwise the call may be one of the run before
     * @return true if this member has made one now
     */
    private boolean hear(Estranged said, Digest from, boolean answers) {
        if (!said.hasNote() || !currentView().equals(Digest.from(said.getView())) || banned.contains(from)
        || !viewManagement.takesPart()) {
            return false;
        }
        final var member = context.getMember(from);
        if (member == null) {
            return false;
        }
        final var note = new NoteWrapper(said.getNote(), digestAlgo);
        if (!from.equals(note.getId())) {
            log.debug("Not the note of: {} but of: {} on: {}", from, note.getId(), node.getId());
            return false;
        }
        if (answers || isOver(member, note)) {
            isIn(member);
        }
        addToCurrentView(note, from);
        return said.getShunned() && said.hasHeld() && node.comeBack(new NoteWrapper(said.getHeld(), digestAlgo));
    }

    /**
     * A member asks to join the view that it is in: its process has started again, or it never heard that it was let in. It
     * is there, so if it was silent that is over. But if this member has said that it is to leave, those that agree may
     * install a view without it at any time, and it would stay behind in this one. Then it has to wait for the next view.
     * <p>
     * The others may have said that, while this one knows of nothing. Then the member does not get enough answers, and
     * nobody accuses it, as it answers that it is not in yet. So it has the time that an accused member has. If it is not
     * back by then it is given up on, which is a reason to vote for a view without it. First it is asked: it may have been
     * in before its call was handled here, and then it has nothing more to say by itself. It counts from the first call, or one
     * that asks again and again would hold up the vote. In the second half of that time there is no answer any more: the
     * others have to hear of the member before it is over.
     * <p>
     * One that has only just come in with this view, and asks again for the one before, has no such time unless it is
     * accused or given up on: joiners ask again soon, and one that stalls then would be dropped sooner than any other
     * member. If it does not hear the answer either, it asks for this view later on, once a seed has told it of it.
     *
     * @param letIn - whether the member came in with this view and asks for the one before
     * @return whether it can go on as a member of this view
     */
    boolean takesBack(NoteWrapper note, boolean letIn) {
        final var id = note.getId();
        final var member = context.getMember(id);
        if (banned.contains(id)) {
            return false;
        }
        if (member == null) {
            return true;
        }
        // Else there will be no view without it, whatever this member has said, and it may be one that the others wait for
        final var leaves = viewManagement.canChangeWithout(id);
        if (leaves && hasSaidLeaves(id)) {
            synchronized (member) {
                // If this member has started again itself, it knows of its vote, but has no reason for another one
                final var asking = rejoining.get(id);
                if (!shunned.contains(id) && (asking == null || !asking.view.equals(currentView()))) {
                    isIn(member);
                    hasToComeBack(member, note);
                }
            }
            return false;
        }
        synchronized (member) {
            var asking = rejoining.get(id);
            if (asking != null && !asking.view.equals(currentView())) {
                isIn(member); // that was about another view
                asking = null;
            }
            if (asking != null && leaves) {
                if (asking.late ? shunned.contains(id)
                                : hasPassed(2, asking.since, asking.round)) {
                    return false;
                }
            }
            if (asking != null || !letIn) { // takeBack looks at whether it is accused or given up on
                hasToComeBack(member, note);
            }
        }
        takeBack(member, note);
        return true;
    }

    /**
     * Whether a part of the time has passed that a member has to answer an accusation: {@link Parameters#rebuttalTime()},
     * and the rounds
     *
     * @param part - 1 for all of it, 2 for half
     */
    boolean hasPassed(int part, long since, int round) {
        return currentRound() - round >= roundsToAnswer() / part
        && System.nanoTime() - since >= params.rebuttalTime().toNanos() / part;
    }

    private boolean isOver(Participant member, NoteWrapper note) {
        synchronized (member) {
            final var asking = rejoining.get(member.getId());
            return asking != null && asking.isOver(note);
        }
    }

    /** Under the monitor of the member. Its time begins, unless it is running already */
    private void hasToComeBack(Participant member, NoteWrapper note) {
        var asking = rejoining.get(member.getId());
        if (asking == null || asking.late) {
            asking = new Rejoin(currentView(), currentRound());
            rejoining.put(member.getId(), asking);
            await(member, asking, Math.ceilDiv(answerTimes(context.timeToLive()), 2));
        }
        asking.run = note.getRun();
        asking.epoch = note.getEpoch();
    }

    /** Under the monitor of the member */
    private void await(Participant member, Rejoin asking, int rounds) {
        asking.timer = roundTimers.schedule(() -> notIn(member, asking), rounds);
    }

    /** The member is in the view that it has asked to join, or not a member any more */
    private void isIn(Participant member) {
        if (!rejoining.containsKey(member.getId())) {
            return;
        }
        synchronized (member) {
            final var asking = rejoining.remove(member.getId());
            if (asking != null && asking.timer != null) {
                asking.timer.cancel();
            }
        }
    }

    /** Once half of the time has passed that the member has to come back, and again until all of it has */
    private void notIn(Participant member, Rejoin asking) {
        stable(() -> {
            final var id = member.getId();
            final var ask = !asking.asked && hasPassed(2, asking.since, asking.round);
            if (ask) {
                asking.asked = true;
                aside(id, id, link -> reconcile(id, link::reconcile));
            }
            final NoteWrapper about;
            synchronized (member) {
                if (rejoining.get(member.getId()) != asking) {
                    return;
                }
                if (!asking.view.equals(currentView())) {
                    rejoining.remove(member.getId());
                    return;
                }
                if (ask || !hasPassed(1, asking.since, asking.round)) {
                    await(member, asking, 1);
                    return;
                }
                asking.late = true;
                if (shunned.contains(member.getId())) {
                    return;
                }
                about = member.getNote();
            }
            log.info("Has not joined: {} view: {} on: {}", member.getId(), currentView(), node.getId());
            gc(member, about);
        });
    }

    /** @return whether this member has given up on the other one, or waits for it to come back */
    boolean isMissing(Digest id) {
        final var asking = rejoining.get(id);
        return shunned.contains(id) || asking != null && asking.view.equals(currentView());
    }

    /** @return whether this member has given up on the other one as it was silent */
    boolean isSilent(Digest id) {
        return shunned.contains(id) && !banned.contains(id);
    }

    /** It is the member itself that asks, so it need not have a note that comes after the one held */
    void takeBack(Participant member, NoteWrapper note) {
        hasView(member.getId());
        final var usable = currentView().equals(note.currentView()) && isValidMask(note.getMask(), context);
        if (usable && addToView(note)) {
            return;
        }
        final boolean accused;
        final boolean kept;
        synchronized (member) {
            if (banned.contains(member.getId())) {
                return;
            }
            accused = member.isAccused();
            if (accused || shunned.contains(member.getId())) {
                hasToComeBack(member, note);
            }
            stopRebuttalTimer(member); // and the accusations, or nobody could accuse it again
            kept = takeOff(member.getId());
            // Another run may count its epochs from the start. It makes a later note once it hears of the one from before
            if (usable && member.getNote() != null && !note.getRun().equals(member.getNote().getRun())) {
                member.setNote(note);
            }
        }
        recover(member);
        if (accused || kept) {
            checkInvalidations(member);
        }
    }

    /** @return whether this member has voted for a view without the other one, or confirmed it, or has to vote for it next */
    private boolean hasSaidLeaves(Digest id) {
        return Stream.concat(cast.values().stream().map(Said::ballot), Stream.ofNullable(viewManagement.nextBallot()))
                     .anyMatch(ballot -> ballot != null && ballot.leaving().contains(id));
    }

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Wait until half of the members have ended an exchange. The timers of the view count rounds, and members tell a slow
     * one from a dead one by them, so a round has to stand for progress: over a slow network a rebuttal takes longer,
     * and so must the rounds. The slower half is not waited for. If a silent member held up those that gossip with it,
     * they would count slower than the rest, and come to another verdict about it.
     *
     * @param underWay the exchanges, by member
     */
    private void awaitHalf(Collection<List<CompletableFuture<Void>>> underWay) {
        var half = new CountDownLatch(underWay.size() / 2);
        underWay.forEach(exchanges -> CompletableFuture.anyOf(exchanges.toArray(CompletableFuture[]::new))
                                                       .thenRun(half::countDown));
        try {
            // no longer than for one call, even if hardly any member answers
            half.await(params.callTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void gossip(Gossip gossip, Participant member, Fireflies link, int ring, Digest view) {
        if (gossip == null || !started.get()) {
            return;
        }
        try {
            if (!gossip.getRedirect().equals(SignedNote.getDefaultInstance())) {
                stable(() -> redirect(member, gossip, ring));
            } else if (viewManagement.joined()) {
                try {
                    Update update = stable(() -> response(gossip, member.getId()));
                    if (update != null && !update.equals(Update.getDefaultInstance())) {
                        log.trace("Update for: {} notes: {} accusations: {} joins: {} observations: {} on: {}",
                                  member.getId(), update.getNotesCount(), update.getAccusationsCount(),
                                  update.getJoinsCount(), update.getObservationsCount(), node.getId());
                        link.update(
                        State.newBuilder().setView(currentView().toDigeste()).setRing(ring).setUpdate(update).build());
                    }
                } catch (StatusRuntimeException e) {
                    if (e.getStatus().getCode() == Status.Code.DEADLINE_EXCEEDED) {
                        throw e; // see exchange
                    }
                    handleSRE("update", ring, member, view, e);
                }
            } else {
                stable(() -> processUpdates(gossip, member.getId()));
            }
        } catch (NoSuchElementException e) {
            if (!viewManagement.joined()) {
                log.debug("Null bootstrap gossiping with: {} view: {} on: {}", member.getId(), currentView(),
                          node.getId());
            } else {
                if (e.getCause() instanceof StatusRuntimeException sre) {
                    handleSRE("gossip", ring, member, view, sre);
                } else {
                    log.debug("Exception gossiping with: {} view: {} on: {}", member.getId(), currentView(),
                              node.getId(), e);
                    failed(member, ring, view, e);
                }
            }
        }
    }

    /** @return whether the view of the member said this. The limits and the keys of its process say nothing of its view */
    private static boolean isAnswer(StatusRuntimeException e) {
        final var code = e.getStatus().getCode();
        return code == Status.Code.PERMISSION_DENIED || code == Status.Code.FAILED_PRECONDITION;
    }

    void handleSRE(String type, int ring, final Participant member, Digest view, StatusRuntimeException sre) {
        if (isAnswer(sre)) {
            hasView(member.getId());
        }
        switch (sre.getStatus().getCode()) {
        case PERMISSION_DENIED:
            log.trace("Rejected: {}: {} view: {} from: {} on: {}", type, sre.getStatus(), currentView(), member.getId(),
                      node.getId());
            failed(member, ring, view, sre);
            break;
        case FAILED_PRECONDITION:
            log.trace("Failed: {}: {} view: {} from: {} on: {}", type, sre.getStatus(), currentView(), member.getId(),
                      node.getId());
            break;
        case UNAUTHENTICATED:
            // The keys of this node were replaced since it connected. The next connection shows the new ones
            log.debug("Not the current keys: {} view: {} from: {} on: {}", type, currentView(), member.getId(),
                      node.getId());
            break;
        case RESOURCE_EXHAUSTED:
            log.trace("Unavailable for: {}: {} view: {} from: {} on: {}", type, sre.getStatus(), currentView(),
                      member.getId(), node.getId());
            break;
        case CANCELLED:
            log.trace("Cancelled: {} view: {} from: {} on: {}", type, currentView(), member.getId(), node.getId());
            break;
        case NOT_FOUND:
            log.trace("Service not found: {} view: {} from: {} on: {}", type, currentView(), member.getId(),
                      node.getId());
            hasNoView(member, ring, view, sre);
            break;
        case UNAVAILABLE:
            // All UNAVAILABLE errors indicate the target is unreachable and should be accused
            // Previously exempted "Could not find server" and "Channel shutdown" as temporary conditions,
            // but these are also permanent when a server is intentionally shut down
            log.trace("Unavailable: {} view: {} from: {} on: {}", type, currentView(), member.getId(),
                      node.getId());
            unavailable(member, ring, view, sre);
            break;
        default:
            log.debug("Error {}: {} from: {} on: {}", type, sre.getStatus(), member.getId(), node.getId());
            failed(member, ring, view, sre);
            break;
        }
    }

    /**
     * Clear the accusation of q on the ring if m, which is not accused any more, is a closer predecessor than the accuser.
     * What m itself has said of q stands, and so does what one between the two has said. One that was given up on has
     * had its time, and stays accused until it is back.
     */
    private void invalidate(Participant q, Participant m, DynamicContextImpl.Ring<Participant> ring,
                            Deque<Participant> check) {
        AccusationWrapper qa = q.getAccusation(ring.getIndex());
        if (qa == null || shunned.contains(q.getId())) {
            return;
        }
        Participant accuser = context.getMember(qa.getAccuser());
        if (accuser == null || !accuser.equals(m) && ring.isBetween(accuser, m, q)) {
            boolean cleared;
            synchronized (q) {
                if (q.getAccusation(ring.getIndex()) != qa || shunned.contains(q.getId())) {
                    return; // another one meanwhile, made or taken with m not accused, or given up on
                }
                q.invalidateAccusationOnRing(ring.getIndex());
                cleared = !q.isAccused();
                if (cleared) {
                    stopRebuttalTimer(q);
                }
            }
            if (cleared) {
                if (context.isOffline(q)) {
                    recover(q);
                } else {
                    log.debug("Member: {} rebuts (accusation invalidated) ring: {} on: {}", q.getId(), ring.getIndex(),
                              node.getId());
                    check.add(q);
                }
            } else {
                log.debug("Invalidated accusation on ring: {} for member: {} on: {}", ring.getIndex(), q.getId(),
                          node.getId());
            }
        }
    }

    private AccusationGossip.Builder processAccusations(BloomFilter<Digest> bff) {
        AccusationGossip.Builder builder = AccusationGossip.newBuilder();
        // Add all updates that this view has that aren't reflected in the inbound
        // bff
        offeredAccusations().filter(a -> !bff.contains(a.getHash()))
                            .collect(Utils.toShuffledList())
                            .forEach(a -> builder.addUpdates(a.getWrapped()));
        return builder;
    }

    /**
     * Process the inbound accusations from the gossip. Reconcile the differences between the view's state and the
     * digests of the gossip. Update the reply with the list of digests the view requires, as well as proposed updates
     * based on the inbound digets that the view has more recent information. Do not forward accusations from crashed
     * members
     *
     * @param p
     * @param bff
     * @return
     */
    private AccusationGossip processAccusations(BloomFilter<Digest> bff, double p) {
        AccusationGossip.Builder builder = processAccusations(bff);
        builder.setBff(getAccusationsBff(Entropy.nextSecureLong(), p).toBff());
        if (builder.getUpdatesCount() != 0) {
            log.trace("process accusations produced updates: {} on: {}", builder.getUpdatesCount(), node.getId());
        }
        return builder.build();
    }

    private NoteGossip.Builder processNotes(BloomFilter<Digest> bff) {
        NoteGossip.Builder builder = NoteGossip.newBuilder();

        // Add all updates that this view has that aren't reflected in the inbound
        // bff
        offeredNotes().filter(note -> !bff.contains(note.getHash()))
                      .collect(new ReservoirSampler<>(params.maximumTxfr()))
                      .stream()
                      .filter(Objects::nonNull)
                      .forEach(n -> builder.addUpdates(n.getWrapped()));
        return builder;
    }

    /**
     * Process the inbound notes from the gossip. Reconcile the differences between the view's state and the digests of
     * the gossip. Update the reply with the list of digests the view requires, as well as proposed updates based on the
     * inbound digests that the view has more recent information
     */
    private NoteGossip processNotes(Digest from, BloomFilter<Digest> bff, double p) {
        NoteGossip.Builder builder = processNotes(bff);
        builder.setBff(getNotesBff(Entropy.nextSecureLong(), p).toBff());
        if (builder.getUpdatesCount() != 0) {
            log.trace("process notes produced updates: {} on: {}", builder.getUpdatesCount(), node.getId());
        }
        return builder.build();
    }

    private ViewChangeGossip.Builder processObservations(BloomFilter<Digest> bff) {
        ViewChangeGossip.Builder builder = ViewChangeGossip.newBuilder();

        // Add all updates that this view has that aren't reflected in the inbound bff
        within(MAX_VOTE_BYTES, lackedBy(bff, votes.toPassOn())).forEach(builder::addUpdates);
        return builder;
    }

    /**
     * Process the inbound observer from the gossip. Reconcile the differences between the view's state and the digests
     * of the gossip. Update the reply with the list of digests the view requires, as well as proposed updates based on
     * the inbound digests that the view has more recent information
     *
     * @param p
     * @param bff
     */
    private ViewChangeGossip processObservations(BloomFilter<Digest> bff, double p) {
        ViewChangeGossip.Builder builder = processObservations(bff);
        builder.setBff(getObservationsBff(Entropy.nextSecureLong(), p).toBff());
        if (builder.getUpdatesCount() != 0) {
            log.trace("process view change produced updates: {} on: {}", builder.getUpdatesCount(), node.getId());
        }
        return builder.build();
    }

    /**
     * Process the updates of the supplied juicy gossip.
     *
     * @param notes
     * @param accusations
     */
    private void processUpdates(List<SignedNote> notes, List<SignedAccusation> accusations,
                                List<SignedViewChange> observe, List<SignedNote> joins, Digest from) {
        var nCount = notes.stream()
                          .map(s -> new NoteWrapper(s, digestAlgo))
                          .filter(note -> addToCurrentView(note, from))
                          .count();
        var aCount = accusations.stream()
                                .map(s -> new AccusationWrapper(s, digestAlgo))
                                .filter(accusation -> add(accusation))
                                .count();
        var oCount = observe.stream().filter(observation -> add(observation)).count();
        var jCount = joins.stream().filter(j -> addJoin(j, from)).count();
        if (notes.size() + accusations.size() + observe.size() + joins.size() != 0) {
            log.trace("Updating, members: {} notes: {}:{} accusations: {}:{} observations: {}:{} joins: {}:{} on: {}",
                      context.size(), nCount, notes.size(), aCount, accusations.size(), oCount, observe.size(), jCount,
                      joins.size(), node.getId());
        }
    }

    /**
     * recover a member from the failed state
     *
     * @param member
     */
    private void recover(Participant member) {
        if (shunned.contains(member.id)) {
            log.debug("Not recovering shunned: {} on: {}", member.getId(), node.getId());
            return;
        }
        if (context.activate(member)) {
            log.trace("Recovering: {} cardinality: {} count: {} on: {}", member.getId(), viewManagement.cardinality(),
                      context.size(), node.getId());
        }
        if (shunned.contains(member.id)) {
            context.offline(member); // given up on meanwhile
        }
    }

    /**
     * Process the gossip response, providing the updates requested by the the other member and processing the updates
     * provided by the other member
     *
     * @param gossip
     * @return the Update based on the processing of the reply from the other member
     */
    private Update response(Gossip gossip, Digest from) {
        processUpdates(gossip, from);
        return updatesForDigests(gossip);
    }

    /**
     * Whether what joins and leaves can be the ids of members. The votes are counted together, where one that cannot be
     * read would void them all
     */
    private boolean namesMembers(com.hellblazer.delos.fireflies.proto.ViewChange change) {
        try {
            return Stream.concat(change.getJoinsList().stream(), change.getLeavesList().stream())
                         .map(Digest::from)
                         .allMatch(id -> id.getAlgorithm() == digestAlgo);
        } catch (RuntimeException e) {
            log.debug("Not the id of a member on: {}", node.getId(), e);
            return false;
        }
    }

    /** @return as many of the votes as fit, but one at least */
    static List<SignedViewChange> within(int bytes, Stream<SignedViewChange> votes) {
        var fitting = new ArrayList<SignedViewChange>();
        var left = bytes;
        for (var it = votes.iterator(); it.hasNext(); ) {
            var vote = it.next();
            left -= vote.getSerializedSize();
            if (left < 0 && !fitting.isEmpty()) {
                break;
            }
            fitting.add(vote);
        }
        return fitting;
    }

    private static Stream<SignedViewChange> lackedBy(BloomFilter<Digest> bff, List<Said> said) {
        return said.stream().filter(s -> !bff.contains(s.hash())).map(Said::signed);
    }

    /**
     * The member has not installed the present view yet, and those that have do not vote on the one before any more. It
     * gets what has installed it here. So does one that this has voted out, which would not hear of it otherwise: it is
     * refused in all else. One that was only silent, and that the present view has kept, may not have heard of it either, and
     * is back once it has.
     *
     * @return the reply, or null if the member is not one that is just behind
     */
    private Gossip handOn(Digest from, SayWhat request) {
        final var last = handedOn;
        if (last == null || !last.view.equals(Digest.from(request.getView())) || last.view.equals(currentView())
        || banned.contains(from) || !(context.isMember(from) || last.votedOut.contains(from))) {
            return null;
        }
        if (request.hasOffer()) {
            return Gossip.newBuilder().setCompared(Compared.DIFFERS).build(); // the filters say which votes it lacks
        }
        final var updates = within(MAX_VOTE_BYTES,
                                   lackedBy(BloomFilter.from(request.getGossip().getObservationBff()), last.proof));
        return updates.isEmpty() ? null : Gossip.newBuilder()
                                                .setObservations(ViewChangeGossip.newBuilder().addAllUpdates(updates))
                                                .build();
    }

    /**
     * Process the gossip reply. Return the gossip with the updates determined from the inbound digests.
     *
     * @param gossip
     * @return
     */
    Update updatesForDigests(Gossip gossip) {
        Update.Builder builder = Update.newBuilder();

        final var current = currentView();
        var biff = gossip.getNotes().getBff();
        if (!biff.equals(Biff.getDefaultInstance())) {
            BloomFilter<Digest> notesBff = BloomFilter.from(biff);
            context.activeMembers()
                   .stream()
                   .filter(m -> m.getNote() != null)
                   .filter(m -> current.equals(m.getNote().currentView()) || viewManagement.isOfJoin(m.getNote()))
                   .filter(m -> !notesBff.contains(m.getNote().getHash()))
                   .filter(m -> standing(m.getNote()) != Verifiers.Standing.REPLACED)
                   .map(m -> m.getNote().getWrapped())
                   .limit(params.maximumTxfr())
                   .forEach(builder::addNotes);
        }

        biff = gossip.getAccusations().getBff();
        if (!biff.equals(Biff.getDefaultInstance())) {
            BloomFilter<Digest> accBff = BloomFilter.from(biff);
            context.allMembers()
                   .flatMap(Participant::getAccusations)
                   .filter(a -> a.currentView().equals(current))
                   .filter(a -> !accBff.contains(a.getHash()))
                   .forEach(a -> builder.addAccusations(a.getWrapped()));
        }

        biff = gossip.getObservations().getBff();
        if (!biff.equals(Biff.getDefaultInstance())) {
            BloomFilter<Digest> obsvBff = BloomFilter.from(biff);
            // The first attempts first, as the member takes no other before. The rest follows with the next gossip
            within(MAX_VOTE_BYTES, lackedBy(obsvBff, votes.toPassOn())).forEach(builder::addObservations);
        }

        biff = gossip.getJoins().getBff();
        if (!biff.equals(Biff.getDefaultInstance())) {
            BloomFilter<Digest> joinBff = BloomFilter.from(biff);
            viewManagement.joinUpdatesFor(joinBff, builder);
        }

        return builder.build();
    }

    private void validate(Digest from, final int ring, Digest requestView, String type) {
        if (shunned.contains(from)) {
            log.trace("Member is shunned: {} cannot {} on: {}", type, from, node.getId());
            throw new StatusRuntimeException(Status.UNKNOWN.withDescription("Member is shunned"));
        }
        if (!started.get()) {
            log.trace("Currently offline, cannot {}, send unknown to: {} on: {}", type, from, node.getId());
            throw new StatusRuntimeException(Status.UNKNOWN.withDescription("Considered offline"));
        }
        if (!requestView.equals(currentView())) {
            log.debug("Invalid {}, view: {} current: {} ring: {} from: {} on: {}", type, requestView, currentView(),
                      ring, from, node.getId());
            throw new StatusRuntimeException(
            Status.FAILED_PRECONDITION.withDescription("Invalid view: " + requestView + " current: " + currentView()));
        }
    }

    private void validate(Digest from, NoteWrapper note, Digest requestView, final int ring) {
        if (!from.equals(note.getId())) {
            log.debug("Invalid {} note: {} from: {} ring: {} on: {}", "gossip", note.getId(), from, ring, node.getId());
            throw new StatusRuntimeException(Status.UNAUTHENTICATED.withDescription("Note member does not match"));
        }
        validate(from, ring, requestView, "gossip");
    }

    private void validate(Digest from, SayWhat request) {
        var valid = false;
        var note = new NoteWrapper(request.getNote(), digestAlgo);
        var requestView = Digest.from(request.getView());
        final int ring = request.getRing();
        try {
            validate(from, note, requestView, ring);
            valid = true;
        } finally {
            if (!valid && metrics != null) {
                metrics.recordShunnedGossip();
            }
        }
    }

    private void validate(Digest from, State request) {
        var valid = false;
        try {
            validate(from, request.getRing(), Digest.from(request.getView()), "update");
            valid = true;
        } finally {
            if (!valid && metrics != null) {
                metrics.recordShunnedGossip();
            }
        }
    }

    /**
     * @return true if the note is signed by the identifier it names, with the keys it names, and these are current
     */
    boolean verify(NoteWrapper note) {
        return verify(note, verifiers);
    }

    private static boolean verify(NoteWrapper note, Verifiers verifiers) {
        var standing = verifiers.standing(note.getIdentifier(), note.getEstablishment());
        // Nothing can follow the highest epoch
        return note.getEpoch() != Long.MAX_VALUE
        && (standing == Verifiers.Standing.CURRENT || standing == Verifiers.Standing.UNCHECKED)
        && verifiers.verifierFor(note.getIdentifier())
                    .map(v -> v.verify(note.getSignature(), note.getWrapped().getNote().toByteString()))
                    .orElse(false);
    }

    private boolean verify(SelfAddressingIdentifier identifier, JohnHancock signature, ByteString byteString) {
        return verify(identifier, signature, BbBackedInputStream.aggregate(byteString));
    }

    private boolean verify(SelfAddressingIdentifier id, JohnHancock signature, InputStream message) {
        return verifiers.verifierFor(id).map(value -> value.verify(signature, message)).orElse(false);
    }

    private boolean verify(SelfAddressingIdentifier id, SigningThreshold threshold, JohnHancock signature,
                           InputStream message) {
        return verifiers.verifierFor(id).map(value -> value.verify(threshold, signature, message)).orElse(false);
    }

    /**
     * When a member was shunned
     *
     * @param kept - whether that was in an earlier view, and this is when the present one was installed
     */
    private record GivenUp(long nanos, int round, boolean kept) {
    }

    /** Too few observers have said something on this level since then. Times is by how much the next warning is later */
    private record Awaited(int level, long round, long nanos, int times) {
    }

    /** What has installed a view, the view it was said on, and those that it has voted out */
    private record HandedOn(Digest view, List<Said> proof, Set<Digest> votedOut) {
    }

    public record Seed(SelfAddressingIdentifier identifier, String endpoint) {
    }

    public class Node extends Participant implements SigningMember {
        private final    String                     endpoint;
        private final    ControlledIdentifierMember wrapped;
        private final    AtomicBoolean              following = new AtomicBoolean();
        private volatile Keys                       keys;
        /** Of the events since the one that the view lists. In memory only, so a restart loses those that were replaced */
        private final    Map<EstablishmentSeal, Signer> signers = new ConcurrentHashMap<>();
        /** The last establishment event when this node signed again what it had said before */
        private volatile EventCoordinates           followed;
        /** The rings of the last accusations, the newest one first */
        private volatile List<Integer>              accusedOn = List.of();
        /** The round of the last note that was made for one that had given up on this member */
        private          Integer                    cameBack;

        public Node(ControlledIdentifierMember wrapped, String endpoint) {
            super(wrapped.getId());
            this.wrapped = wrapped;
            this.endpoint = endpoint;
            note = sign(noteOf(0));
            followed = isKnown(keys) ? keys.event : null;
            log.info("Endpoint: {} on: {}", endpoint, wrapped.getId());
        }

        /**
         * Create a mask of length DynamicContext.majority() randomly disabled rings
         *
         * @return the mask
         */
        public static BitSet createInitialMask(DynamicContext<?> context) {
            int nbits = context.getRingCount();
            BitSet mask = new BitSet(nbits);
            List<Boolean> random = new ArrayList<>();
            for (int i = 0; i < context.majority(); i++) {
                random.add(true);
            }
            for (int i = 0; i < context.toleranceLevel(); i++) {
                random.add(false);
            }
            Entropy.secureShuffle(random);
            for (int i = 0; i < nbits; i++) {
                if (random.get(i)) {
                    mask.set(i);
                }
            }
            return mask;
        }

        @Override
        public SignatureAlgorithm algorithm() {
            return wrapped.algorithm();
        }

        public SelfAddressingIdentifier getIdentifier() {
            return wrapped.getIdentifier().getIdentifier();
        }

        @Override
        public JohnHancock sign(InputStream message) {
            return wrapped.sign(message);
        }

        @Override
        public String toString() {
            return "Node[" + getId() + "]";
        }

        AccusationWrapper accuse(Participant m, int ringNumber) {
            var accusation = Accusation.newBuilder()
                                       .setEpoch(m.getEpoch())
                                       .setRingNumber(ringNumber)
                                       .setAccuser(getId().toDigeste())
                                       .setAccused(m.getId().toDigeste())
                                       .setCurrentView(currentView().toDigeste());
            var note = m.getNote();
            if (note != null) {
                accusation.setEstablishment(establishedBy(note.getEstablishment()));
            }
            return sign(accusation.build());
        }

        private AccusationWrapper signAgain(AccusationWrapper accusation) {
            return sign(accusation.getWrapped().getAccusation());
        }

        /** Sign with the keys that the view lists for this node, whatever keys it has since */
        JohnHancock signAsListed(com.hellblazer.delos.fireflies.proto.ViewChange change) {
            var listed = viewManagement.listed(getId());
            var signer = listed == null || listed.seal() == null ? null : signers.get(listed.seal());
            return signer == null ? wrapped.sign(change.toByteString()) : signer.sign(change.toByteString());
        }

        /** @return whether this node can sign with the keys of the event. A rotation deletes those before it */
        boolean holds(EstablishmentSeal seal) {
            if (seal == null) {
                return !verifiers.keepsLogs();
            }
            keys();
            return signers.containsKey(seal);
        }

        /** The view lists this node with the event, or not at all if it is null. No later one lists an event before it */
        void keep(EstablishmentSeal listed) {
            keys();
            if (listed != null) {
                signers.keySet().removeIf(seal -> seal.sequenceNumber() < listed.sequenceNumber());
            }
        }

        private AccusationWrapper sign(Accusation accusation) {
            return new AccusationWrapper(SignedAccusation.newBuilder()
                                                         .setAccusation(accusation)
                                                         .setSignature(wrapped.sign(accusation.toByteString()).toSig())
                                                         .build(), digestAlgo);
        }

        /**
         * @return a new mask, that disables the rings this member was last accused on. The rest of those to disable are
         * chosen at random
         */
        BitSet nextMask() {
            var rings = context.getRingCount();
            var random = IntStream.range(0, rings).boxed().collect(Collectors.toCollection(ArrayList::new));
            Entropy.secureShuffle(random);
            var mask = new BitSet(rings);
            mask.set(0, rings);
            Stream.concat(accusedOn.stream().filter(ring -> ring < rings), random.stream())
                  .distinct()
                  .limit(context.toleranceLevel())
                  .forEach(mask::clear);
            assert isValidMask(mask, context) : "Invalid mask: " + mask + " t: " + context.toleranceLevel()
            + " for node: " + getId();
            return mask;
        }

        /**
         * Generate a new note for the member based on any previous note and previous accusations. The new note has a
         * larger epoch number the the current note.
         */
        void nextNote() {
            nextNote(currentView());
        }

        /**
         * Answer an accusation with a new note, that disables the ring the accuser watches this member on. Those of the
         * accusers before stay disabled too, as many as a mask can disable. Otherwise, two faulty watchers could keep on
         * accusing this member in turn
         */
        synchronized void rebut(AccusationWrapper accusation) {
            var ring = accusation.getRingNumber();
            accusedOn = Stream.concat(Stream.of(ring), accusedOn.stream().filter(r -> r != ring))
                              .limit(Math.max(1, context.toleranceLevel()))
                              .toList();
            nextNote();
            clearAccusations();
        }

        /**
         * To join the view with. The same however often this member asks: the others tell each other its notes, and take a
         * later one for a sign that it is in
         */
        synchronized void noteToJoin(Digest view) {
            if (!note.currentView().equals(view) || !isValidMask(note.getMask(), context)
            || standing(note) == Verifiers.Standing.REPLACED) {
                nextNote(view);
            }
        }

        synchronized void nextNote(Digest view) {
            NoteWrapper current = note;
            nextNote(current == null ? 0 : current.getEpoch() + 1, view);
        }

        /**
         * Make a note that comes after one of this node that is around, from before a restart. Only its epoch is taken,
         * the rest is what is set here.
         *
         * @return true if there is a new note
         */
        synchronized boolean outrun(NoteWrapper other) {
            keys(); // so that they are known below
            if (renew()) {
                return true;
            }
            // The next one needs an epoch that the others take. The check is theirs: what they take has to be answered.
            // Of two with the same epoch they keep the one that they have, and with it the run that is over
            var sameEpoch = !other.getRun().equals(note.getRun()) && !follows(note, other);
            if (!follows(other, note) && !sameEpoch || other.getEpoch() >= Long.MAX_VALUE - 1 || !View.this.verify(other)) {
                return false;
            }
            nextNote(other.getEpoch() + 1, currentView());
            clearAccusations();
            recover(this);
            return true;
        }

        /**
         * Another member has given up on this one, and takes nothing of it before a note that comes after the one that it
         * holds. That can be the present one. Only one that this member has signed counts, so nobody can choose the epoch.
         * As a faulty one can say this of each new note, there is one in a while.
         *
         * @return true if there is a new note
         */
        synchronized boolean comeBack(NoteWrapper held) {
            keys(); // so that they are known below
            if (renew()) {
                return true;
            }
            var round = currentRound();
            if (!getId().equals(held.getId()) || replaces(note, held) || held.getEpoch() >= Long.MAX_VALUE - 1
            || cameBack != null && round - cameBack < RECONCILE_ROUNDS || !View.this.verify(held)) {
                return false;
            }
            cameBack = round;
            nextNote(Math.max(held.getEpoch(), note.getEpoch()) + 1, currentView());
            clearAccusations();
            recover(this);
            return true;
        }

        /**
         * Once this member has rotated its keys it needs a note that is signed with the new ones. The others would hear
         * of them only when it has something to say. Not in the round, as the log may be read from afar.
         */
        void followKeys() {
            var last = wrapped.getIdentifier().getLastEstablishmentEvent();
            if (last.equals(followed) || !following.compareAndSet(false, true)) {
                return;
            }
            threads.start(Utils.wrapped(() -> {
                try {
                    if (!isKnown(keys())) {
                        keys = null; // so that it is learned in the next round
                        return;
                    }
                    renew();
                    View.this.signAgain();
                    followed = last;
                } finally {
                    following.set(false);
                }
            }, log));
        }

        /** @return whether the verifiers here have the keys of this node. If its log could not be read, they have not */
        private boolean isKnown(Keys own) {
            return switch (verifiers.standing(getIdentifier(), own.establishment)) {
                case LATER, UNKNOWN -> false;
                case CURRENT, REPLACED, UNCHECKED -> true;
            };
        }

        /** The others have heard of new keys before there was a note with them. The one before is not passed on any more */
        synchronized boolean renew() {
            if (standing(note) != Verifiers.Standing.REPLACED) {
                return false;
            }
            nextNote();
            clearAccusations();
            recover(this);
            return true;
        }

        /**
         * Generate a new note using the new epoch, or the first one if the keys are new
         *
         * @param newEpoch
         */
        void nextNote(long newEpoch, Digest view) {
            note = sign(noteOf(newEpoch).setCurrentView(view.toDigeste()));
        }

        private Note.Builder noteOf(long epoch) {
            return Note.newBuilder()
                       .setEpoch(epoch)
                       .setEndpoint(endpoint)
                       .setRun(run)
                       .setIdentifier(getIdentifier().toIdent())
                       .setMask(ByteString.copyFrom(nextMask().toByteArray()));
        }

        /** Sign the note with the current keys and name them in it */
        private NoteWrapper sign(Note.Builder next) {
            var before = note;
            while (true) {
                var signing = keys();
                if (before != null && !before.getEstablishment().equals(signing.establishment)
                && verifiers.standing(getIdentifier(), signing.establishment) != Verifiers.Standing.UNCHECKED) {
                    next.setEpoch(0);
                }
                var n = next.setEstablishment(establishedBy(signing.establishment)).build();
                var signature = wrapped.sign(n.toByteString());
                if (signing.equals(keys())) { // else they were rotated meanwhile
                    return new NoteWrapper(
                    SignedNote.newBuilder().setNote(n).setSignature(signature.toSig()).build(), digestAlgo);
                }
            }
        }

        /** The keys that this node signs with. Its own log has to be known like those of the others */
        private Keys keys() {
            var known = keys;
            var last = wrapped.getIdentifier().getLastEstablishmentEvent();
            if (known == null || !known.event.equals(last)) {
                known = new Keys(last, EstablishmentSeal.of(wrapped.getEvent(), digestAlgo));
                var signer = wrapped.getIdentifier().getSigner();
                if (signer != null && last.equals(wrapped.getIdentifier().getLastEstablishmentEvent())) {
                    signers.put(known.establishment, signer); // else rotated meanwhile
                }
                verifiers.learn(getIdentifier(), wrapped.kerl());
                keys = known;
            }
            return known;
        }

        KeyState_ noteState() {
            return wrapped.getIdentifier().toKeyState_();
        }

        @Override
        void reset() {
            super.reset();
            note = sign(noteOf(0).setCurrentView(currentView().toDigeste()));
        }

        /** @param event - its coordinates, to see without a read that the keys are the same still */
        private record Keys(EventCoordinates event, EstablishmentSeal establishment) {
        }
    }

    /**
     * A registered listener and the end of its delivery queue
     */
    private static final class Subscription {
        private final Consumer<ViewChange>    listener;
        private final AtomicInteger           pending = new AtomicInteger(); // queued or being delivered
        private       CompletableFuture<Void> tail = CompletableFuture.completedFuture(null); // guarded by announcements

        private Subscription(Consumer<ViewChange> listener) {
            this.listener = listener;
        }
    }

    public class Participant implements Member {

        private static final Logger log = LoggerFactory.getLogger(Participant.class);

        protected final    Digest              id;
        protected volatile NoteWrapper         note;
        protected volatile AccusationWrapper[] validAccusations;
        private            int                 rebuttals;     // in a row, guarded by this
        private            int                 rebuttalRound; // of the last one, guarded by this
        private            long                rebuttalTime;  // of the last one, guarded by this

        public Participant(Digest identity) {
            assert identity != null;
            this.id = identity;
            validAccusations = new AccusationWrapper[context.getRingCount()];
        }

        public Participant(NoteWrapper nw) {
            this(nw.getId());
            note = nw;
        }

        @Override
        public int compareTo(Member o) {
            return id.compareTo(o.getId());
        }

        public String endpoint() {
            final var current = note;
            if (current == null) {
                return null;
            }
            return current.getEndpoint();
        }

        @Override
        public boolean equals(Object obj) {
            if (obj instanceof Member m) {
                return compareTo(m) == 0;
            }
            return false;
        }

        public int getAccusationCount() {
            var count = 0;
            for (var acc : validAccusations) {
                if (acc != null) {
                    count++;
                }
            }
            return count;
        }

        public Iterable<? extends SignedAccusation> getEncodedAccusations() {
            return getAccusations().map(AccusationWrapper::getWrapped).toList();
        }

        @Override
        public Digest getId() {
            return id;
        }

        @Override
        public List<PublicKey> getKeys() {
            return verifiers.verifierFor(getIdentifier()).map(Verifier::getKeys).orElse(List.of());
        }

        /** The id of a member is the digest of its identifier, so this is known without a note */
        public SelfAddressingIdentifier getIdentifier() {
            return new SelfAddressingIdentifier(id);
        }

        public SignedNote getSignedNote() {
            return note.getWrapped();
        }

        @Override
        public int hashCode() {
            return id.hashCode();
        }

        public boolean isDisabled(int ringNumber) {
            final var current = note;
            if (current != null) {
                return !current.getMask().get(ringNumber);
            }
            return false;
        }

        @Override
        public String toString() {
            return "Member[" + getId() + "]";
        }

        @Override
        public boolean isMadeWithKnownKeys(JohnHancock signature) {
            return verifiers.isMadeWithKnownKeys(getIdentifier(), signature);
        }

        @Override
        public boolean verify(JohnHancock signature, InputStream message) {
            return View.this.verify(getIdentifier(), signature, message);
        }

        @Override
        public boolean verify(SigningThreshold threshold, JohnHancock signature, InputStream message) {
            return View.this.verify(getIdentifier(), threshold, signature, message);
        }

        /**
         * Add an accusation to the member
         *
         * @param accusation
         */
        synchronized void addAccusation(AccusationWrapper accusation) {
            var ringNumber = accusation.getRingNumber();
            if (ringNumber < 0 || ringNumber >= context.getRingCount()) {
                return;
            }
            if (ringNumber >= validAccusations.length) { // a larger view has more rings
                validAccusations = Arrays.copyOf(validAccusations, context.getRingCount());
            }
            NoteWrapper n = getNote();
            if (n == null) {
                validAccusations[ringNumber] = accusation;
                return;
            }
            if (!n.getEstablishment().equals(accusation.getEstablishment())) {
                log.trace("Other keys, discarding accusation from: {} context: {} ring {} on: {}",
                          accusation.getAccuser(), getId(), ringNumber, node.getId());
                return;
            }
            if (n.getEpoch() != accusation.getEpoch()) {
                log.trace("Invalid epoch discarding accusation from: {} context: {} ring {} on: {}",
                          accusation.getAccuser(), getId(), ringNumber, node.getId());
                return;
            }
            if (n.getMask().get(ringNumber)) {
                validAccusations[ringNumber] = accusation;
                if (log.isDebugEnabled()) {
                    log.debug("Member: {} is accusing: {} context: {} ring: {} on: {}", accusation.getAccuser(),
                              accusation.getAccused(), getId(), ringNumber, node.getId());
                }
            }
        }

        /**
         * clear all accusations for the member
         */
        synchronized void clearAccusations() {
            for (var acc : validAccusations) {
                if (acc != null) {
                    log.trace("Clearing accusations for: {} context: {} on: {}", acc.getAccused(), getId(),
                              node.getId());
                    break;
                }
            }
            Arrays.fill(validAccusations, null);
        }

        AccusationWrapper getAccusation(int ring) {
            final var current = validAccusations;
            return ring < current.length ? current[ring] : null;
        }

        Stream<AccusationWrapper> getAccusations() {
            return Arrays.stream(validAccusations).filter(Objects::nonNull);
        }

        long getEpoch() {
            NoteWrapper current = note;
            if (current == null) {
                return -1;
            }
            return current.getEpoch();
        }

        NoteWrapper getNote() {
            final var current = note;
            return current;
        }

        synchronized void invalidateAccusationOnRing(int index) {
            if (index < validAccusations.length) {
                validAccusations[index] = null;
            }
            log.trace("Invalidating accusations context: {} ring: {} on: {}", getId(), index, node.getId());
        }

        boolean isAccused() {
            for (var acc : validAccusations) {
                if (acc != null) {
                    return true;
                }
            }
            return false;
        }

        boolean isAccusedOn(int index) {
            return getAccusation(index) != null;
        }

        /**
         * One that comes long after the one before begins a new row. Long is four times what a member has to answer, both
         * in rounds and by the clock
         *
         * @return how often in a row it was accused and has answered
         */
        synchronized int countRebuttal() {
            final var now = System.nanoTime();
            final var round = currentRound();
            if (round - rebuttalRound > 4 * roundsToAnswer()
            && now - rebuttalTime > 4 * params.rebuttalTime().toNanos()) {
                rebuttals = 0;
            }
            rebuttalRound = round;
            rebuttalTime = now;
            return ++rebuttals;
        }

        synchronized void reset() {
            note = null;
            validAccusations = new AccusationWrapper[context.getRingCount()];
        }

        boolean setNote(NoteWrapper next) {
            note = next;
            if (!shunned.contains(id)) {
                clearAccusations();
            }
            return true;
        }
    }

    public class Service implements EntranceService, FFService, ServiceRouting {

        public void enjoin(Join join, Digest from) {
            viewManagement.enjoin(join, from);
        }

        /**
         * Asynchronously add a member to the next view
         */
        @Override
        public void join(Join join, Digest from, StreamObserver<JoinResponse> responseObserver, long startNanos) {
            log.info("View.Service.join() called from: {} started: {} on: {}", from, started.get(), node.getId());
            if (!started.get()) {
                log.warn("View.Service.join() rejecting - not started from: {} on: {}", from, node.getId());
                responseObserver.onError(
                new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription("Not started")));
                return;
            }
            viewManagement.join(join, from, responseObserver, startNanos);
            log.info("View.Service.join() returned from viewManagement.join() from: {} on: {}", from, node.getId());
        }

        /** The log of an identifier proves itself, so any member can pass it on */
        @Override
        public KERL_ keyEvents(KeyEventsAfter request, Digest from) {
            if (context.getMember(from) == null) {
                throw new StatusRuntimeException(Status.PERMISSION_DENIED.withDescription("Not a member"));
            }
            var after = request.hasAfter() ? Digest.from(request.getAfter()) : null;
            return verifiers.eventsAfter(Identifier.from(request.getIdentifier()), after, MAX_KEY_EVENTS);
        }

        /** The sender has given up on this node, or this node on it. Nothing but their notes is said */
        @Override
        public Estranged reconcile(Estranged request, Digest from) {
            if (!introduced.get()) {
                throw new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription("Not introduced"));
            }
            return stable(() -> {
                if (!started.get() || !viewManagement.takesPart()) {
                    throw new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription("Not in a view"));
                }
                if (banned.contains(from)) {
                    throw new StatusRuntimeException(Status.UNKNOWN.withDescription("Member is shunned"));
                }
                if (!currentView().equals(Digest.from(request.getView()))) {
                    throw new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription("Invalid view"));
                }
                hear(request, from, false);
                final var answer = estranged(from);
                if (answer == null) {
                    throw new StatusRuntimeException(Status.PERMISSION_DENIED.withDescription("Not a member"));
                }
                return answer;
            });
        }

        /** The sender refused a statement that this node passed on */
        @Override
        public void rotated(Rotated notice, Digest from) {
            var identifier = Identifier.from(notice.getIdentifier());
            var named = notice.getEstablishment();
            var seal = new EstablishmentSeal(named.getSequenceNumber(), Digest.from(named.getDigest()));
            if (identifier instanceof SelfAddressingIdentifier id
            && verifiers.standing(id, seal) == Verifiers.Standing.LATER) {
                askForKeys(id, id.getDigest(), from, () -> {
                    if (id.equals(node.getIdentifier())) {
                        node.renew();
                    }
                });
            }
        }

        public void ping(Ping ping, Digest from) {
            final var ring = ping.getRing();
            if (!context.validRing(ring)) {
                log.debug("invalid Ping ring: {} current: {} from: {} on: {}", ring, currentView(), from, node.getId());
                throw new StatusRuntimeException(Status.INVALID_ARGUMENT.withDescription("Invalid ring"));
            }
            Participant member = context.getActiveMember(from);
            Participant successor = context.successor(ring, member, m -> context.isActive(m.getId()));
            if (successor == null || !successor.equals(node)) {
                log.debug("Not predecessor, invalid ping from: {} on ring: {} on: {}", from, ring, node.getId());
                throw new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription("Not predecessor"));
            }
            // perfectly fine ping
        }

        /**
         * The first message in the anti-entropy protocol. Process any digests from the inbound gossip digest. Respond
         * with the Gossip that represents the digests newer or not known in this view, as well as updates from this
         * node based on out-of-date information in the supplied digests.
         *
         * @param request - the Gossip from our partner
         * @return Teh response for Moar gossip - updates this node has which the sender is out of touch with, and
         * digests from the sender that this node would like updated.
         */
        @Override
        public Gossip rumors(SayWhat request, Digest from) {
            if (!introduced.get()) {
                //                log.trace("Not introduced; ring: {} from: {}, on: {}", request.getRing(), from, node.getId());
                throw new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription("Not introduced"));
            }
            return stable(() -> {
                final var ring = request.getRing();
                var cv = currentView();
                var ctx = context.getId();
                var requestView = Digest.from(request.getView());
                log.trace("GOSSIP RPC: from: {} ring: {} requestView: {} currentView: {} context: {} on: {}",
                         from, ring, requestView, cv, ctx, node.getId());
                if (!context.validRing(ring)) {
                    //                    log.debug("invalid gossip ring: {} from: {} on: {}", ring, from, node.getId());
                    throw new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription("invalid ring"));
                }
                final var behind = started.get() ? handOn(from, request) : null;
                if (behind != null) {
                    return behind;
                }
                validate(from, request);
                hasView(from);

                Participant member = context.getActiveMember(from);
                if (member != null && rejoining.containsKey(from)
                && isOver(member, new NoteWrapper(request.getNote(), digestAlgo))) {
                    isIn(member);
                }
                if (member == null || member.getNote() == null || !cv.equals(member.getNote().currentView())) {
                    addToCurrentView(new NoteWrapper(request.getNote(), digestAlgo), from);
                    member = context.getActiveMember(from);
                    if (member == null) {
                        log.debug("Not active member: {} on: {}", from, node.getId());
                        throw new StatusRuntimeException(Status.PERMISSION_DENIED.withDescription("Not active member"));
                    }
                }

                Participant successor = context.successor(ring, member, m -> context.isActive(m.getId()));
                if (successor == null) {
                    log.debug("No active successor on ring: {} from: {} on: {}", ring, from, node.getId());
                    throw new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription("No active successor"));
                }

                Gossip g;
                var builder = Gossip.newBuilder();
                final var digests = request.getGossip();
                if (!successor.equals(node)) {
                    var redirect = successor.getNote();
                    if (redirect == null) {
                        throw new StatusRuntimeException(
                        Status.FAILED_PRECONDITION.withDescription("No note of the successor"));
                    }
                    builder.setRedirect(redirect.getWrapped());
                    log.debug("Redirected: {} to: {} on: {}", member.getId(), successor.id, node.getId());
                    return builder.build();
                }
                if (request.hasOffer()) {
                    // After the note of the request is taken, as the other has it in its offer
                    final var same = offer().equals(Digest.from(request.getOffer()));
                    return builder.setCompared(same ? Compared.SAME : Compared.DIFFERS).build();
                }
                g = builder.setNotes(processNotes(from, BloomFilter.from(digests.getNoteBff()), params.fpr()))
                           .setAccusations(
                           processAccusations(BloomFilter.from(digests.getAccusationBff()), params.fpr()))
                           .setObservations(
                           processObservations(BloomFilter.from(digests.getObservationBff()), params.fpr()))
                           .setJoins(viewManagement.processJoins(BloomFilter.from(digests.getJoinBiff()), params.fpr()))
                           .build();
                if (g.getNotes().getUpdatesCount() + g.getAccusations().getUpdatesCount() + g.getObservations()
                                                                                             .getUpdatesCount()
                + g.getJoins().getUpdatesCount() != 0) {
                    log.trace("Gossip for: {} notes: {} accusations: {} joins: {} observations: {} on: {}", from,
                              g.getNotes().getUpdatesCount(), g.getAccusations().getUpdatesCount(),
                              g.getJoins().getUpdatesCount(), g.getObservations().getUpdatesCount(), node.getId());
                }
                return g;
            });
        }

        @Override
        public Redirect seed(Registration registration, Digest from) {
            log.info("View.Service.seed() called from: {} started: {} on: {}", from, started.get(), node.getId());
            if (!started.get()) {
                log.warn("View.Service.seed() rejecting - not started from: {} on: {}", from, node.getId());
                throw new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription("Not started"));
            }
            Redirect result = viewManagement.seed(registration, from);
            log.info("View.Service.seed() returning introductions: {} from: {} on: {}",
                     result.getIntroductionsCount(), from, node.getId());
            return result;
        }

        /**
         * The third and final message in the anti-entropy protocol. Process the inbound update from another member.
         *
         * @param request - update state
         * @param from
         */
        @Override
        public void update(State request, Digest from) {
            if (!introduced.get()) {
                log.trace("Currently still being introduced, send unknown to: {}  on: {}", from, node.getId());
                return;
            }
            stable(() -> {
                validate(from, request);
                final var ring = request.getRing();
                if (!context.validRing(ring)) {
                    log.debug("invalid ring: {} current: {} from: {} on: {}", ring, currentView(), from, node.getId());
                    throw new StatusRuntimeException(Status.INVALID_ARGUMENT.withDescription("Invalid ring"));
                }
                Participant member = context.getActiveMember(from);
                Participant successor = context.successor(ring, member, m -> context.isActive(m.getId()));
                if (successor == null) {
                    log.debug("No successor, invalid update from: {} on ring: {} on: {}", from, ring, node.getId());
                    throw new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription("No successor"));
                }
                if (!successor.equals(node)) {
                    return;
                }
                final var update = request.getUpdate();
                if (!update.equals(Update.getDefaultInstance())) {
                    processUpdates(update.getNotesList(), update.getAccusationsList(), update.getObservationsList(),
                                   update.getJoinsList(), from);
                }
            });
        }
    }

    /** A member has asked to join the view that it is in. Under the monitor of the member */
    private static final class Rejoin {
        private final Digest         view;
        private final long           since = System.nanoTime(); // of the first call
        private ByteString           run;   // of the last call, as is the epoch
        private long                 epoch;
        private RoundScheduler.Timer timer;
        private boolean              late;  // the time is over
        private boolean              asked; // whether it is in. By the timer alone
        private final int            round; // of the first call, too

        private Rejoin(Digest view, int round) {
            this.view = view;
            this.round = round;
        }

        /** Once it is in it makes a note after the one that it asked with. One of the run before may still be around */
        private boolean isOver(NoteWrapper note) {
            return note.getRun().equals(run) && note.getEpoch() > epoch;
        }
    }

    /** Since when the process of a member answers that it has no view, while this is its last note. It makes one in each view */
    private record NoView(Digest note, long since, int round) {
    }

    /** A gossip exchange under way: with the member, on the ring */
    private record Exchange(Digest member, int ring) {
    }
}
