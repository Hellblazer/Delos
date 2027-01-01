/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam;

import com.chiralbehaviors.tron.Fsm;
import com.google.common.base.Suppliers;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.comm.*;
import com.hellblazer.delos.choam.fsm.Combine;
import com.hellblazer.delos.choam.fsm.Combine.Mercantile;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.proto.SubmitResult.Result;
import com.hellblazer.delos.choam.support.*;
import com.hellblazer.delos.ring.SliceIterator;
import com.hellblazer.delos.choam.support.CheckpointManagerImpl;
import com.hellblazer.delos.choam.support.Bootstrapper.SynchronizedState;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock.NullBlock;
import com.hellblazer.delos.choam.validation.DefaultBFTValidator;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DelegatedContext;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.*;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.cryptography.proto.PubKey;
import com.hellblazer.delos.ethereal.Dag;
import com.hellblazer.delos.membership.GroupIterator;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.RoundScheduler;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.MessageAdapter;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.Msg;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.Verdict;
import com.hellblazer.delos.messaging.proto.AgedMessageOrBuilder;
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.utils.Utils;
import io.grpc.StatusRuntimeException;
import io.netty.util.concurrent.ImmediateExecutor;
import org.h2.mvstore.MVMap;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.security.KeyPair;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.hellblazer.delos.choam.Committee.validatorsOf;
import static com.hellblazer.delos.choam.support.HashedBlock.buildHeader;
import static com.hellblazer.delos.choam.support.HashedBlock.height;
import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static com.hellblazer.delos.cryptography.QualifiedBase64.digest;
import static io.grpc.Status.FAILED_PRECONDITION;
import static io.grpc.Status.INVALID_ARGUMENT;

/**
 * Combine Honnete Ober Advancer Mercantiles.
 *
 * @author hal.hildebrand
 */
public class CHOAM implements ConsensusEngine {
    private static final Logger log = LoggerFactory.getLogger(CHOAM.class);

    private final    CheckpointManager                                    checkpointManager;
    private final    BlockProcessor                                       blockProcessor;
    final            BoundedEpidemicGossip                                  combine;
    private final    CommonCommunications<Terminal, Concierge>             comm;
    private final    Parameters                                            params;
    private final    CheckedTransactions                                   checked;
    private final    RoundScheduler                                        roundScheduler;
    private final    Session                                               session;
    private final    AsyncOperationStateHolder                            asyncOperationState   = new AsyncOperationStateHolder();
    private final    BlockChainStateHolder                                blockChainState;
    private final    CommitteeStateHolder                                 committeeState        = new CommitteeStateHolder();
    private final    ControlStateHolder                                    controlState          = new ControlStateHolder();
    private final    ViewStateHolder                                      viewStateHolder;
    private static final Duration LOOK_FOR_COMMITTEE = Duration.ofMillis(100); // at most between one look and the next
    private static final int    RESUME_ATTEMPTS = 10; // while members of the committee are still to be heard of

    private final    ConsensusRecords                                      consensusRecords;
    // this member's part in forming the genesis, or null
    private volatile GenesisExchange                                       exchange;
    private final    AtomicInteger                                         resumeAttempts = new AtomicInteger();
    private final    Object                                                seating = new Object(); // held while a restarted member takes up its committee
    private final    BlockStore                                            store;
    private final    CommonCommunications<TxnSubmission, Submitter>        submissionComm;
    // the last block found to be certified that waits for others below it. Used by the thread that consumes blocks
    private volatile Digest                                                certifiedWaiting;
    // blocks after the head that are in the store already. Used by the thread that consumes blocks
    private volatile StoredAhead                                           storedAhead = StoredAhead.NONE;
    private volatile PresentView                                           presentView;
    private final    Combine.Transitions                                   transitions;
    private final    TransSubmission                                       txnSubmission         = new TransSubmission(this);
    private final    Threads                                               threads = new Threads();
    private final    ScheduledExecutorService                              scheduler;
    private final    com.chiralbehaviors.tron.Fsm<Combine, Combine.Transitions> fsm;
    private final    ByzantineDetectionMapper                             byzantineMapper;
    private final    StallDiagnostics                                     stallDiagnostics;
    private final    MissedBlocks                                         missedBlocks;
    private final    Map<StallCause, StallRecoveryStrategy>               recoveries            = new ConcurrentHashMap<>();
    private final    BlockConsumer                                        blockConsumer;
    private final    SynchronizedBlockValidator                          syncValidator;
    private final    Function<HashedCertifiedBlock, BlockProducer>       blockProducers; // by the block that began the view
    private final    RecoveryCoordinator                                 recoveryCoordinator;
    private final    BlockDispatcher                                     blockDispatcher;
    private final    StateRestorer                                       stateRestorer;
    private final    StoredChain                                         storedChain;
    private final    CheckpointBlockBuilder                              checkpointBlockBuilder;
    private final    ReconfigurationCoordinator                          reconfigCoordinator;
    private final    StateSnapshotCapture                                stateSnapshotCapture;
    public final     ReadWriteLock                                         headLock;
    public final     ReentrantLock                                         viewStateLock;
    private volatile HashedCertifiedBlock                                  lastHeard;

    public CHOAM(Parameters params) {
        scheduler = threads.scheduler();
        final var mvStore = params.mvBuilder().clone().build();
        try {
            this.store = new MVBlockStore(params.digestAlgorithm(), mvStore);
        } catch (RuntimeException e) {
            mvStore.closeImmediately(); // or its file stays locked
            throw e;
        }
        this.checkpointManager = new CheckpointManagerImpl(store, params);
        this.params = params;
        this.checked = new CheckedTransactions(params.digestAlgorithm());
        this.blockChainState = new BlockChainStateHolder(params.digestAlgorithm(), params.maxPendingBlocks(),
                                                         params.combine().maxBufferBytes());
        this.headLock = blockChainState.headLock;

        // Initialize ViewCoordinator and ViewStateHolder for two-phase reconfigure pattern
        var viewState = new ViewStateImpl(params.context().getId(), params.context().delegate());
        var coordinator = new ViewCoordinatorImpl(viewState, params.context().getId(), params.context().delegate());
        var initialPendingViews = ImmutablePendingViews.EMPTY.add(params.context().getId(), params.context().delegate());
        this.viewStateHolder = new ViewStateHolder(coordinator, initialPendingViews);
        this.viewStateLock = viewStateHolder.viewStateLock;

        this.blockProcessor = new BlockProcessorImpl(blockChainState.getPendingQueue(), controlState.getStartedRef(), params, blockChainState.getHeadRef(), this::consume);
        blockProcessor.setThreadFactory(threads.platform("Linear[%s on: %s]".formatted(params.context().getId(), params.member().getId())));
        // Register for stall detection events
        blockProcessor.setStallListener(this::handleStallDetected);
        blockProcessor.setIdleCheck(this::noBlockIsDue, this::idleAsLongAsAStall);
        blockProcessor.setReplay(this::nextHeld);
        blockProcessor.setGapListener(this::blockIsMissing);

        this.consensusRecords = new ConsensusRecords(params.mvBuilder().getFileName());
        var kept = store.getLastBlock() == null ? Optional.<NextView>empty() : consensusRecords.newest();
        // The key kept is one that the others may have been given for the next view
        kept.ifPresentOrElse(viewStateHolder::setNext, this::rotateViewKeys);
        var bContext = new DelegatedContext<>(params.context());
        combine = new BoundedEpidemicGossip(bContext, params.member(), params.combine(), params.communications(),
                                            params.metrics() == null ? null : params.metrics().getCombineMetrics(),
                                            gossipAdapter(params.digestAlgorithm(), this::judge),
                                            new AppliedHeight(blockChainState::getHead), new BlockMakers(this::isSeated));
        combine.registerHandler((_, messages) -> Threads.start(scheduler, () -> {
            if (!controlState.isStarted()) {
                return;
            }
            try {
                combine(messages);
            } catch (Throwable t) {
                log.error("Failed to combine messages on: {}", params.member().getId(), t);
            }
        }));
        blockChainState.setHead(new NullBlock(params.digestAlgorithm()));
        blockChainState.setView(new NullBlock(params.digestAlgorithm()));
        final var service = new ConciergeService(this, log);
        comm = params.communications()
                     .create(params.member(), params.context().getId(), service, service.getClass().getCanonicalName(),
                             r -> new TerminalServer(params.communications().getClientIdentityProvider(),
                                                     params.metrics(), r), TerminalClient.getCreate(params.metrics(),
                                                                                                  params.callTimeout()),
                             Terminal.getLocalLoopback(params.member(), service));
        missedBlocks = new MissedBlocks(params, this::newestMembership, blockChainState::getHead, committeeState::getCommittee, comm, scheduler,
                                        controlState::isStarted,
                                        this::onAnotherChain);
        submissionComm = params.communications()
                               .create(params.member(), params.context().getId(), txnSubmission,
                                       txnSubmission.getClass().getCanonicalName(),
                                       r -> new TxnSubmitServer(params.communications().getClientIdentityProvider(),
                                                                params.metrics(), r),
                                       TxnSubmitClient.getCreate(params.metrics(), params.callTimeout()),
                                       TxnSubmission.getLocalLoopback(params.member(), txnSubmission));

        // Initialize stall diagnostics for root cause analysis
        this.byzantineMapper = new ByzantineDetectionMapper();
        var diagnosticsMetrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();

        // Wrap concrete implementation with interface adapter
        var bftValidator = new DefaultBFTValidator(byzantineMapper);
        this.stallDiagnostics = new StallDiagnostics(params.context(), comm, bftValidator, combine::recentContacts,
                                                     diagnosticsMetrics);
        combine.setContactListener((with, answered) -> {
            if (answered) {
                stallDiagnostics.recordHeartbeatSuccess(with);
            } else {
                stallDiagnostics.recordHeartbeatFailure(with);
            }
        });

        this.fsm = Fsm.construct(new CombinerFSM(this, log), Combine.Transitions.class, Mercantile.INITIAL, true);
        fsm.setName("CHOAM%s on: %s".formatted(params.context().getId(), params.member().getId()));

        // Initialize state snapshot capture for validation
        this.stateSnapshotCapture = new StateSnapshotCapture(
            controlState,
            committeeState,
            blockChainState,
            viewStateHolder,
            asyncOperationState,
            fsm
        );

        // Conditionally wrap transitions with validation decorator
        var rawTransitions = fsm.getTransitions();
        if (com.hellblazer.delos.choam.FeatureFlags.STATE_VALIDATION.isEnabled()) {
            var matrix = com.hellblazer.delos.choam.support.StateTransitionMatrix.getInstance();
            // Use dedicated registry for validation metrics
            var validationMetrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
            var validator = new com.hellblazer.delos.choam.support.StateTransitionValidator(matrix, validationMetrics);
            this.transitions = new com.hellblazer.delos.choam.support.ValidatingCombineTransitions(
                rawTransitions,
                validator,
                stateSnapshotCapture::captureStateSnapshot
            );
            log.info("State machine validation ENABLED on: {}", params.member().getId());
        } else {
            this.transitions = rawTransitions;
        }
        this.blockConsumer = new BlockConsumer(blockChainState, committeeState, params.runtime(), transitions, log);
        this.syncValidator = new SynchronizedBlockValidator(controlState, blockChainState, committeeState, params.runtime(), transitions, log, params.digestAlgorithm());
        this.checkpointBlockBuilder = new CheckpointBlockBuilder(params.runtime(), blockChainState, checkpointManager, transitions, log, params.digestAlgorithm());

        // Wrap concrete BoundedEpidemicGossip with MembershipProvider adapter
        var membershipProvider = new com.hellblazer.delos.choam.membership.FirefliesMembershipProvider(
            combine, params.context(), params.gossipDuration());
        this.blockProducers = view -> new BlockProducerImpl(params, view, checkpointManager, membershipProvider,
                                                            transitions, log, checkpointBlockBuilder::createCheckpoint,
                                                            store);
        this.recoveryCoordinator = new RecoveryCoordinator(blockChainState, checkpointManager, store, params.runtime(), transitions, controlState, syncValidator, log, params.digestAlgorithm(), this::restoreFrom, threads);
        final var remover = threads.platform("Old blocks[%s on: %s]".formatted(params.context().getId(), params.member().getId()));
        final var oldBlocks = new OldBlocks(store, (CheckpointManagerImpl) checkpointManager,
                                            action -> remover.newThread(action).start(), controlState::isStarted,
                                            params.member().getId());
        this.blockDispatcher = new BlockDispatcher(committeeState, blockChainState, params.runtime(), checkpointManager, oldBlocks, log, this::cancelSynchronization, this::cancelBootstrap, this::genesisInitialization, this::reconfigure, this::execute, () -> transitions.fail());
        this.storedChain = new StoredChain(store, params.processor(), (CheckpointManagerImpl) checkpointManager, blockChainState, params.digestAlgorithm(), params.member().getId());
        this.stateRestorer = new StateRestorer(store, blockChainState, checkpointManager, committeeState, params.runtime(), log, params.digestAlgorithm(), (reconfigure, _) -> restoredCommitteeOf(reconfigure));
        roundScheduler = new RoundScheduler("CHOAM" + params.member().getId() + params.context().getId(),
                                            params.context().timeToLive());
        combine.register(_ -> roundScheduler.tick());
        session = new Session(params, service(), scheduler);
        this.reconfigCoordinator = new ReconfigurationCoordinator(
            viewStateHolder,
            viewStateLock,
            committeeState,
            blockChainState,
            controlState,
            session,
            params,
            transitions,
            new ReconfigurationCallbacks() {
                @Override
                public Committee createAssociate(HashedCertifiedBlock viewChange, Map<Member, Verifier> validators, NextView nextView) {
                    return seated(viewChange, validators, nextView);
                }

                @Override
                public Committee createClient(Map<Member, Verifier> validators, int seats, Digest viewId) {
                    keepConnections(List.of(), List.of());
                    return new Client(CHOAM.this, validators, seats, viewId);
                }

                @Override
                public void installed() {
                    present();
                }

                @Override
                public void entered(Digest viewId) {
                    store.sync(); // the log of the view before is needed until the block of this one is there to stay
                    consensusRecords.entered(viewId);
                }
            }
        );
    }

    /**
     * The committee makes a block only when there is something to put in it. Without one, a node that has joined, is in
     * contact with other members and waits for no transaction of its own has no sign that it is behind: a member that
     * has a later block would have gossiped it. A faulty member would not, and members that are cut off together have no
     * later block to gossip, so it takes contact with more members than can be faulty.
     * <p>
     * It can be behind all the same. A block is gossiped for a limited number of rounds, and a node that was out of
     * contact for these has missed it. When that is the block of a new view, those that have it go on to the next
     * committee, and those left can be too few to make it. So an idle node is not reported as stalled, and asks the
     * other members now and then whether there is a later block, see {@link MissedBlocks#askWhileIdle()}.
     * <p>
     * Any member of the context counts, and not only those on the committee. Every member passes blocks on, and the
     * neighbors that a node gossips with are picked without regard to the committee.
     */
    private boolean noBlockIsDue() {
        return blockChainState.getHead().height() != null && session.submitted() == 0 && combine.isHealthy()
        && combine.recentContacts().size() > params.context().toleranceLevel();
    }

    /** This node holds later blocks, so those who have the one it needs can be asked without waiting for a stall */
    private void blockIsMissing() {
        missedBlocks.askInContact();
    }

    private void idleAsLongAsAStall() {
        missedBlocks.askWhileIdle();
    }

    /**
     * Handle stall detection events from the block processor.
     * <p>
     * Invoked when the block processor detects a stall condition (MAX_EMPTY_POLLS
     * consecutive empty polls). Diagnoses the root cause using {@link StallDiagnostics}
     * and initiates appropriate recovery via {@link StallRecoveryStrategy}.
     * <p>
     * The diagnosis is PARTITION if gossip reaches too few members, and CONSENSUS_SLOW otherwise. Nothing supplies the
     * diagnostics with the rates of signature failures and timing anomalies yet, so it is never BYZANTINE.
     * <p>
     * Whatever the cause, a node that has state may have missed blocks, and asks the other members for them (see
     * {@link MissedBlocks}). The strategies are for a node without state, and only log that the stall is unresolved. Each
     * cause has one for the life of this node, so that ResyncRecovery counts its failures from one stall to the next:
     * <ul>
     *   <li><b>PARTITION</b> → {@link StallRecoveryStrategy.ReconnectRecovery}</li>
     *   <li><b>CONSENSUS_SLOW</b> → {@link StallRecoveryStrategy.ResyncRecovery}</li>
     *   <li><b>BYZANTINE</b> → {@link StallRecoveryStrategy.ViewChangeRecovery}</li>
     * </ul>
     *
     * @param event The stall detection event containing diagnostic information
     */
    void handleStallDetected(StallDetectedEvent event) {
        log.warn("Stall detected: {} empty polls, last height: {}, duration: {} on: {}",
                 event.emptyPollCount(), event.lastProcessedHeight(), event.stallDuration(),
                 params.member().getId());

        if (awaitingFirstView() && blockChainState.getPendingSize() > 0) {
            failUnlessAdvanced(event.lastProcessedHeight());
            return;
        }

        // Diagnose root cause
        var cause = stallDiagnostics.diagnose(event);
        log.info("Stall diagnosed as {} on: {}", cause, params.member().getId());

        if (blockChainState.getHead().height() != null) {
            missedBlocks.ask();
            return;
        }

        // Initiate recovery
        recoveries.computeIfAbsent(cause, StallRecoveryStrategy::forCause).recover(this, event, cause);
    }

    /**
     * A node that has synchronized, and is not active until it applies its first view change
     */
    private boolean awaitingFirstView() {
        return transitions.fsm().getCurrentState() == Mercantile.OPERATIONAL
        && !(committeeState.getCommittee() instanceof Administration);
    }

    /**
     * This node holds only blocks above its next height. Fail it if the missing block has not arrived once gossip has
     * run for as many rounds as a member keeps a message: a member that has the block now has dropped it by then. The
     * rounds are counted and not converted to a time, since a round lasts at least twice the gossip duration, and longer
     * when the members are slow to answer. The members are also asked for the block, and this node does not fail before
     * those asked have had none.
     */
    void failUnlessAdvanced(ULong height) {
        missedBlocks.ask();
        // one more, since the present round has already begun
        var last = combine.getRound() + combine.messageLifetime() + 1;
        log.warn("Joining node is missing the block after: {} pending: {}, waiting: {} gossip rounds on: {}", height,
                 blockChainState.getPendingSize(), last - combine.getRound(), params.member().getId());
        var registration = new AtomicReference<UUID>();
        registration.set(combine.register(round -> {
            if (round < last) {
                return;
            }
            combine.removeRoundListener(registration.get());
            Threads.start(scheduler, Utils.wrapped(() -> {
                if (controlState.isStarted() && awaitingFirstView() && Objects.equals(height, currentHeight())) {
                    if (height != null && !missedBlocks.cameUpEmpty(height)) {
                        failUnlessAdvanced(height); // they have yet to answer
                        return;
                    }
                    log.error("Joining node cannot get past: {}, the block after it never arrived on: {}", height,
                              params.member().getId());
                    transitions.fail();
                }
            }, log));
        }));
    }

    /**
     * Creates a checkpoint protobuf from a state file.
     * <p>
     * This static utility method is exposed for test usage and other components
     * that need to create checkpoint metadata without a full CHOAM instance.
     *
     * @param algo        the digest algorithm
     * @param state       the state file to checkpoint
     * @param segmentSize the size of each checkpoint segment
     * @param initial     the initial digest for the HexBloom
     * @param crowns      the number of crowns in the HexBloom
     * @param id          the member ID (for logging)
     * @return the checkpoint protobuf, or null if creation fails
     */
    public static Checkpoint checkpoint(DigestAlgorithm algo, File state, int segmentSize, Digest initial, int crowns,
                                        Digest id) {
        return BlockBuilders.checkpoint(algo, state, segmentSize, initial, crowns, id);
    }

    public static Block genesis(Digest id, Map<Digest, Join> joins, HashedBlock head, HashedBlock lastViewChange,
                                Parameters params, HashedBlock lastCheckpoint, Iterable<Transaction> initialization) {
        return BlockBuilders.genesis(id, joins, head, lastViewChange, params, lastCheckpoint, initialization);
    }

    public static Digest hashOf(Transaction transaction, DigestAlgorithm digestAlgorithm) {
        return BlockBuilders.hashOf(transaction, digestAlgorithm);
    }

    public static String print(Join join, DigestAlgorithm da) {
        return BlockBuilders.print(join, da);
    }

    public static Reconfigure reconfigure(Digest nextViewId, Map<Digest, Join> joins, int checkpointTarget) {
        return BlockBuilders.reconfigure(nextViewId, joins, checkpointTarget);
    }

    public static Block reconfigure(Digest nextViewId, Map<Digest, Join> joins, Digest draw, HashedBlock head,
                                    HashedBlock lastViewChange, Parameters params, HashedBlock lastCheckpoint) {
        return BlockBuilders.reconfigure(nextViewId, joins, draw, head, lastViewChange, params, lastCheckpoint);
    }

    public static List<Transaction> toGenesisData(List<? extends Message> initializationData) {
        return BlockBuilders.toGenesisData(initializationData);
    }

    public static List<Transaction> toGenesisData(List<? extends Message> initializationData,
                                                  DigestAlgorithm digestAlgo, SignatureAlgorithm sigAlgo) {
        return BlockBuilders.toGenesisData(initializationData, digestAlgo, sigAlgo);
    }

    private static Block assembly(AtomicReference<Digest> nextViewId, View view, HashedBlock head,
                                  HashedBlock lastViewChange, Parameters params, HashedBlock lastCheckpoint) {
        return BlockBuilders.assembly(nextViewId, view, head, lastViewChange, params, lastCheckpoint);
    }

    /**
     * The epoch at which the consensus of this member's current committee reported that it halted, if it has. The member
     * then refuses new transactions until it has got that epoch from the others, or the next view begins
     */
    public OptionalInt halted() {
        final var c = committeeState.getCommittee();
        return c == null ? OptionalInt.empty() : c.halted();
    }

    /**
     * Whether this node has state and is behind by more than the others keep. More members than can be faulty have said
     * that they have dropped the block after the head, and nobody had it. This node cannot go on from its store then. It
     * goes on asking, and this is empty again as soon as it has the block, from a member that was away.
     * <p>
     * Members keep the blocks that begin a view. When the next one needed is one of these, the node gets it, and this is
     * empty until it has asked for the one after.
     * <p>
     * Nothing is changed in the store, and the node does not stop. What to do is for a person to decide: see S-01 in
     * docs/DISASTER_RECOVERY.md.
     *
     * @return empty, or about the height of the lowest block after the head that the others keep. This is only a hint: a
     * faulty member may have named it, and it can be of a block that begins a view, which is kept without those after it
     */
    public Optional<ULong> behindTheStores() {
        return missedBlocks.lowestKept();
    }

    @Override
    public boolean active() {
        final var c = committeeState.getCommittee();
        HashedCertifiedBlock h = blockChainState.getHead();
        return (c != null && h != null && transitions.fsm().getCurrentState() == Mercantile.OPERATIONAL)
        && c instanceof Administration && h.height().compareTo(ULong.valueOf(0)) >= 0;
    }

    @Override
    public DelegatedContext<Member> context() {
        return params.context();
    }

    public Parameters params() {
        return params;
    }

    public NextView getNextView() {
        return (NextView) viewStateHolder.getNext();
    }

    public void setNextViewId(Digest viewId) {
        viewStateHolder.setNextViewId(viewId);
    }

    public ImmutablePendingViews getPendingViews() {
        return viewStateHolder.getPendingViews();
    }

    public void setPendingViews(ImmutablePendingViews views) {
        viewStateHolder.setPendingViews(views);
    }

    public void addPendingView(Digest diadem, Context<Member> context) {
        viewStateHolder.addPendingView(diadem, context);
    }

    public void acceptGenesis(HashedCertifiedBlock hb) {
        final var c = blockChainState.getHead();
        blockChainState.setGenesis(c);
        ((CheckpointManagerImpl) checkpointManager).updateCheckpoint(c);
        blockChainState.setView(c);
        process();
    }

    public CommonCommunications<Terminal, ?> getComm() {
        return comm;
    }

    public ScheduledExecutorService getScheduler() {
        return scheduler;
    }

    public BlockChainStateHolder blockChainState() {
        return blockChainState;
    }

    public ControlStateHolder controlState() {
        return controlState;
    }

    public RoundScheduler roundScheduler() {
        return roundScheduler;
    }

    public AsyncOperationStateHolder asyncOperationState() {
        return asyncOperationState;
    }

    public BlockProcessor blockProcessor() {
        return blockProcessor;
    }

    public CommitteeStateHolder committeeState() {
        return committeeState;
    }

    public ViewStateHolder viewStateHolder() {
        return viewStateHolder;
    }

    public CommonCommunications<TxnSubmission, Submitter> submissionComm() {
        return submissionComm;
    }

    public void transitionsBootstrap(HashedCertifiedBlock anchor) {
        transitions.bootstrap(anchor);
    }

    public void transitionsRegenerate() {
        transitions.regenerate();
    }

    @Override
    public ULong currentHeight() {
        final var c = blockChainState.getHead();
        return c == null ? null : c.height();
    }

    @Override
    public Combine.Transitions getCurrentState() {
        return transitions.fsm().getCurrentState();
    }

    @Override
    public Digest getId() {
        return params.member().getId();
    }

    @Override
    public Session getSession() {
        return session;
    }

    @Override
    public Digest getViewId() {
        final var viewChange = blockChainState.getView();
        if (viewChange == null) {
            return null;
        }
        return new Digest(viewChange.block.hasGenesis() ? viewChange.block.getGenesis().getInitialView().getId()
                                                        : viewChange.block.getReconfigure().getId());
    }

    /**
     * Returns the BlockStore for block lookup and hash operations.
     * <p>
     * Required for witness service block binding and recovery.
     *
     * @return the block store instance
     */
    public BlockStore getBlockStore() {
        return store;
    }

    public StoredChain storedChain() {
        return storedChain;
    }

    /**
     * Returns the BlockProcessor for block processing operations.
     * <p>
     * Required for witness service log replay during recovery.
     *
     * @return the block processor instance
     */
    public BlockProcessor getBlockProcessor() {
        return blockProcessor;
    }

    /**
     * Returns the CheckpointManager for checkpoint operations.
     * <p>
     * Required for witness service checkpoint-based recovery.
     *
     * @return the checkpoint manager instance
     */
    public CheckpointManager getCheckpointManager() {
        return checkpointManager;
    }

    public String logState() {
        final var c = committeeState.getCommittee();
        HashedCertifiedBlock h = blockChainState.getHead();
        if (c == null) {
            return "No committee on: %s".formatted(params.member().getId());
        }
        if (h.block == null) {
            return "block is null, committee: %s state: %s on: %s  ".formatted(c.getClass().getSimpleName(),
                                                                               transitions.fsm().getCurrentState(),
                                                                               params.member().getId());
        }
        return "block: %s hash: %s height: %s committee: %s state: %s on: %s  ".formatted(h.block.getBodyCase(), h.hash,
                                                                                          h.height(),
                                                                                          c.getClass().getSimpleName(),
                                                                                          transitions.fsm()
                                                                                                     .getCurrentState(),
                                                                                          params.member().getId());
    }

    /**
     * A view change has occurred
     */
    @Override
    public void rotateViewKeys(ViewChange viewChange) {
        var context = viewChange.context();
        var diadem = viewChange.diadem();
        log.trace("Setting BEG Context to: {} on: {}", context, params.member().getId());
        ((DelegatedContext<Member>) combine.getContext()).setContext(context);
        final Committee c;
        // As soon as the members are known here, a restarted member may take up its committee, on another thread. That must
        // not come between these steps: the committee would not be told of the view
        synchronized (seating) {
            c = committeeState.getCommittee();
            if (c == null) {
                log.info("Acquiring new view of: {}, diadem: {} size: {} on: {}", context.getId(), diadem, context.size(),
                         params.member().getId());
                params.context().setContext(context);
                viewStateHolder.setPendingViews(ImmutablePendingViews.EMPTY.add(diadem, context));
                return;
            }
        }
        c.nextView(viewChange.diadem(), context);
    }

    /**
     * Start this member. A member whose block store is not empty is first restored to the last block it has. A founder
     * whose block store is empty takes part in forming the genesis.
     *
     * @throws IllegalStateException if this member cannot be restored from its stores
     */
    public void start() {
        if (!controlState.start()) {
            return;
        }
        log.info("CHOAM startup: {} majority: {} on: {}", params.context().getId(), params.majority(),
                 params.member().getId());
        if (params.genesisViewId() == null) {
            log.error("Neither the founding of the group nor the id of its genesis view is set, so there is no genesis that "
                      + "this member can take on: {}", params.member().getId());
        }
        try {
            storedChain.restore();
            if (params.isFounder() && !storedChain.exists()) {
                exchange = new GenesisExchange(params, consensusRecords, comm, scheduler, this::getNextView,
                                               this::founded, t -> {
                    log.error("Cannot keep what this member signs, stopping on: {}", params.member().getId(), t);
                    transitions.fail();
                });
            }
        } catch (Throwable t) {
            log.error("Not starting: {}", params.member().getId(), t);
            controlState.stop();
            throw t;
        }
        // not the interval of the ordering, as the waits for a synchronization or a regeneration count these rounds
        combine.start(params.gossipDuration());
        transitions.fsm().enterStartState();
        transitions.start();
        if (exchange != null) {
            exchange.start();
        }
        if (storedChain.exists()) {
            Threads.start(scheduler, Utils.wrapped(this::resumeOnceCommitteeIsKnown, log));
        }
    }

    public void stop() {
        if (!controlState.stopWithCAS()) {
            return;
        }
        blockProcessor.stop();
        if (exchange != null) {
            exchange.stop();
        }
        cancelBootstrap();
        try {
            scheduler.shutdownNow();
        } catch (Throwable e) {
            // ignore
        }
        session.cancelAll();
        controlState.endJoin();
        params.communications().keep(params.context().getId(), List.of());
        final var c = committeeState.getCommittee();
        if (c != null) {
            try {
                c.complete();
            } catch (Throwable e) {
                // ignore
            }
        }
        try {
            combine.stop();
        } catch (Throwable e) {
            // ignore
        }
        checkpointManager.stop();
        try {
            store.sync(); // the state may be made to last once this has stopped, and must not be ahead of the blocks
        } catch (RuntimeException e) {
            log.warn("Cannot sync the block store on: {}", params.member().getId(), e);
        }
    }

    /**
     * Wait, after {@link #stop()}, until nothing that this has started is still at work. The stores of this member, its
     * keys and what executes its transactions may be closed then. The calls of other members are answered by the threads of
     * the router and those that wait for a result are the sender's: close the router first. Not to be called by what this
     * runs, as the executor of transactions, or what follows the result of one.
     *
     * @return false if something is still at work after this time, or this has not been stopped
     */
    public boolean awaitTermination(Duration timeout) throws InterruptedException {
        var deadline = System.nanoTime() + timeout.toNanos();
        return threads.awaitTermination(timeout) && checkpointManager.awaitTermination(
        Duration.ofNanos(Math.max(0, deadline - System.nanoTime())));
    }

    /**
     * {@link #stop() Stop}, wait until nothing that this has started is still at work, and close the block store, so that
     * its file can be opened again. Other members can no longer call this one. As {@link #awaitTermination}, not to be
     * called by what this runs.
     *
     * @return false if something is still at work after this time. The block store is not closed then
     */
    public boolean close(Duration timeout) throws InterruptedException {
        stop();
        // Even a member that never started owns the background checkpoint executor. Its stop() does nothing.
        checkpointManager.stop();
        comm.deregister(params.context().getId());
        submissionComm.deregister(params.context().getId());
        if (!awaitTermination(timeout)) {
            log.warn("Not closing the block store, something is still at work after: {} on: {}", timeout,
                     params.member().getId());
            return false;
        }
        store.close();
        return true;
    }

    @Override
    public void accept(HashedCertifiedBlock next) {
        if (!extend(next)) {
            return;
        }
        final Committee c = committeeState.getCommittee();
        if (c == null) {
            log.error("No committee to accept block: {} hash: {} height: {} on: {}", next.block.getBodyCase(),
                      next.hash, next.height(), params.member().getId());
            transitions.fail();
            return;
        }
        c.accept(next);
        log.info("Accepted block: {} hash: {} height: {} body: {} on: {}", next.block.getBodyCase(), next.hash,
                 next.height(), next.block.getBodyCase(), params.member().getId());
    }

    /**
     * Store the block and make it the head, in that order. With a head that was not stored, its transactions would be
     * skipped and those of the next block executed. A member that cannot store a block fails instead.
     */
    private boolean extend(HashedCertifiedBlock next) {
        try {
            // a join that is given up removes what is stored after the head
            if (!storedAhead.blocks.contains(next) || !next.hash.equals(store.hash(next.height()))) {
                storeWithThoseFound(next);
            }
        } catch (RuntimeException | Error e) {
            log.error("Cannot store block: {} hash: {} height: {} on: {}", next.block.getBodyCase(), next.hash,
                      next.height(), params.member().getId(), e);
            transitions.fail();
            return false;
        }
        blockChainState.setHead(next);
        return true;
    }

    /**
     * Store the block, and with it those that have been found after it, up to the next checkpoint or view. Each commit
     * waits for the disk, so one for each block is most of the time that a member takes to catch up. Only blocks that the
     * present committee certifies are stored: a member that stops here executes them from its store when it starts again.
     */
    private void storeWithThoseFound(HashedCertifiedBlock next) {
        var by = committeeState.getCommittee();
        var view = next.block.getHeader().getLastReconfig();
        var blocks = new ArrayList<HashedCertifiedBlock>();
        blocks.add(next);
        if (by != null && isOfView(next, view)) {
            for (var block : missedBlocks.after(next)) {
                if (!isOfView(block, view) || !by.validate(block)) {
                    break;
                }
                blocks.add(block);
            }
        }
        if (blocks.size() == 1) {
            store.put(next);
            return;
        }
        store.putAll(blocks);
        store.sync(); // what is written last can be lost, and the state must not be ahead of the blocks
        storedAhead = new StoredAhead(by, only(blocks));
        log.debug("Stored: {} blocks from: {} on: {}", blocks.size(), next.height(), params.member().getId());
    }

    /** Whether the block is of this view, and neither ends it nor is a checkpoint */
    private static boolean isOfView(HashedCertifiedBlock block, long view) {
        return block.block.getHeader().getLastReconfig() == view && (block.block.hasExecutions()
        || block.block.hasAssemble());
    }

    private void cancelBootstrap() {
        final CompletableFuture<SynchronizedState> fb = asyncOperationState.getBootstrapFuture();
        if (fb != null) {
            fb.cancel(true);
            asyncOperationState.clearBootstrapFuture();
        }
    }

    public void cancelSynchronization() {
        final ScheduledFuture<?> fs = asyncOperationState.getSyncFuture();
        if (fs != null) {
            fs.cancel(true);
            asyncOperationState.clearSyncFuture();
        }
    }

    private void combine(List<Msg> messages) {
        messages.forEach(this::combine);
        transitions.combine();
    }

    private void combine(Msg m) {
        CertifiedBlock block;
        try {
            block = CertifiedBlock.parseFrom(m.content());
        } catch (InvalidProtocolBufferException e) {
            log.debug("unable to parse block content from {} on: {}", m.source(), params.member().getId());
            return;
        }
        HashedCertifiedBlock hcb = new HashedCertifiedBlock(params.digestAlgorithm(), block);
        log.trace("Received block: {} hash: {} height: {} from {} on: {}", hcb.block.getBodyCase(), hcb.hash,
                  hcb.height(), m.source(), params.member().getId());
        if (!blockChainState.addPending(hcb)) {
            log.warn("Rejected pending block: {} hash: {} height: {} on: {}", hcb.block.getBodyCase(), hcb.hash,
                     hcb.height(), params.member().getId());
        }
    }

    /** @param view the block that began the view of the committee */
    public BlockProducer constructBlock(HashedCertifiedBlock view) {
        return blockProducers.apply(view);
    }

    private void consume(HashedCertifiedBlock next) {
        // Split into validation (under headLock) and dispatch (outside headLock)
        // to prevent lock ordering violation: headLock -> viewStateLock
        HashedCertifiedBlock accepted = null;

        headLock.writeLock().lock();
        try {
            // Only validate and update chain state under headLock
            accepted = validateAndAcceptBlock(next);
        } finally {
            headLock.writeLock().unlock();
        }

        // Dispatch block processing OUTSIDE headLock
        // This may acquire viewStateLock via reconfigure, maintaining lock disjointness
        if (accepted != null) {
            dispatchBlock(accepted);
        }
    }

    /**
     * Validates and accepts a block under headLock protection.
     * Only updates blockchain state; does NOT trigger committee processing.
     *
     * @param next the block to validate and accept
     * @return the accepted block if validation succeeds, null otherwise
     */
    private HashedCertifiedBlock validateAndAcceptBlock(HashedCertifiedBlock next) {
        final HashedCertifiedBlock h = blockChainState.getHead();

        // Check if block is stale
        if (h.height() != null && next.height().compareTo(h.height()) <= 0) {
            log.debug("Stale: {} hash: {} height: {} on: {}", next.block.getBodyCase(), next.hash, next.height(),
                      params.member().getId());
            return null;
        }

        // Check view synchronization
        final var nlc = ULong.valueOf(next.block.getHeader().getLastReconfig());
        var view = this.blockChainState.getView().height();

        if (h.block == null || nlc.equals(view)) {
            // Same view - validate and accept
            if (isNext(next) && h.hash.equals(next.getPrevious())) {
                final Committee c = committeeState.getCommittee();
                if (c == null) {
                    log.error("No committee to validate block: {} hash: {} height: {} on: {}",
                              next.block.getBodyCase(), next.hash, next.height(), params.member().getId());
                    transitions.fail();
                    return null;
                }
                if (storedAhead.isCertifiedBy(c, next) || c.validate(next)) {
                    // Update blockchain state under lock
                    if (!extend(next)) {
                        return null;
                    }
                    log.trace("Validated and accepted: {} hash: {} height: {} on: {}", next.block.getBodyCase(),
                              next.hash, next.height(), params.member().getId());
                    return next;
                } else {
                    log.debug("Invalid block: {} hash: {} height: {} on: {}", next.block.getBodyCase(), next.hash,
                              next.height(), params.member().getId());
                }
            } else if (h.height() != null && h.height().compareTo(next.height()) < 0) {
                if (!isCertified(next)) {
                    log.warn("Dropping block that no committee certifies: {} hash: {} height: {} current: {} on: {}",
                             next.block.getBodyCase(), next.hash, next.height(), h.height(), params.member().getId());
                    return null;
                }
                // Premature block - add to pending
                log.trace("Premature block: {} : {} height: {} current: {} on: {}", next.block.getBodyCase(),
                          next.hash, next.height(), h.height(), params.member().getId());
                if (!blockChainState.addPending(next)) {
                    log.warn("Rejected pending block: {} hash: {} height: {} on: {}", next.block.getBodyCase(),
                             next.hash, next.height(), params.member().getId());
                }
            }
        } else if (view != null && nlc.compareTo(view) > 0) {
            if (nlc.compareTo(h.height()) <= 0 || nlc.compareTo(next.height()) >= 0) {
                log.warn("Dropping block of a view that cannot be: {} hash: {} height: {} view @ {} current: {} on: {}",
                         next.block.getBodyCase(), next.hash, next.height(), nlc, h.height(), params.member().getId());
                return null;
            }
            // Later view - wait for reconfiguration
            log.trace("Wait for reconfiguration @ {} block: {} hash: {} height: {} current: {} on: {}",
                      next.block.getHeader().getLastReconfig(), next.block.getBodyCase(), next.hash, next.height(),
                      h.height(), params.member().getId());
            if (!blockChainState.addPending(next)) {
                log.warn("Rejected pending block: {} hash: {} height: {} on: {}", next.block.getBodyCase(), next.hash,
                         next.height(), params.member().getId());
            }
        }

        return null;
    }

    /** The view and its committee are in place: gossip can tell of the blocks of this view whether they are genuine */
    private void present() {
        var view = blockChainState.getView();
        var seats = seatsOf(view);
        var seated = seats.stream()
                          .map(j -> Digest.from(j.getMember().getVm().getId()))
                          .collect(Collectors.toUnmodifiableSet());
        presentView = new PresentView(view, committeeState.getCommittee(), seats.size(), seated);
        Threads.start(scheduler, combine::recheck);
    }

    private boolean isSeated(Digest member) {
        var present = presentView;
        return present != null && present.seated.contains(member);
    }

    /**
     * What gossip makes of a block that has the body its header names. Anyone can make one up, so it is passed on only if
     * the committee of its view has certified it, or if this node has it in its chain. That cannot be told of a block of a
     * later view, nor of any but the genesis before this node is in a view. A block of its chain can come with other
     * certifications. Such a copy is of no use to others, and there can be any number of them, so it is not passed on.
     */
    Verdict judge(CertifiedBlock certified) {
        var block = new HashedCertifiedBlock(params.digestAlgorithm(), certified);
        var committee = committeeState.getCommittee();
        var present = presentView;
        if (present == null || committee == null || committee instanceof GenesisFormation) {
            if (block.height().equals(ULong.MIN) && committee instanceof GenesisFormation formation
            && formation.genesis() != null) {
                if (!formation.genesis().hash.equals(block.hash)) {
                    return Verdict.FALSE;
                }
                return haveSame(formation.genesis().certifiedBlock.getCertificationsList(), certified)
                       || isCertifiedByFounders(block) ? Verdict.GENUINE : Verdict.UNKNOWN;
            }
            return Verdict.UNKNOWN;
        }
        var began = present.view.height();
        var height = block.height();
        var head = blockChainState.getHead().height();
        if (height.compareTo(began) <= 0 || head != null && height.compareTo(head) <= 0) {
            var known = store.hash(height);
            if (known != null && !known.equals(block.hash)) {
                return Verdict.FALSE;
            }
            if (height.compareTo(began) <= 0) {
                return known != null && (haveSame(store.certifications(height), certified) || isCertifiedByItsView(block))
                       ? Verdict.GENUINE : Verdict.UNKNOWN;
            }
        }
        var view = ULong.valueOf(block.block.getHeader().getLastReconfig());
        if (view.compareTo(began) > 0) {
            return view.compareTo(height) < 0 ? Verdict.UNKNOWN : Verdict.FALSE;
        }
        // A signature is checked only for as many certifications as the committee can give
        return view.equals(began) && certified.getCertificationsCount() <= present.seats
               && present.committee.validate(block) ? Verdict.GENUINE : Verdict.FALSE;
    }

    private static boolean haveSame(List<Certification> certifications, CertifiedBlock block) {
        return certifications != null && certifications.size() == block.getCertificationsCount()
               && new HashSet<>(certifications).equals(new HashSet<>(block.getCertificationsList()));
    }

    private boolean isCertifiedByFounders(HashedCertifiedBlock genesis) {
        // A founder that did not know enough of the others has kept several of one, as it could not tell the good one
        return genesis.certifiedBlock.getCertificationsCount()
               <= seatsOf(genesis).size() * BatchVerificationHelper.MAX_ATTEMPTS_PER_WITNESS
               && Committee.isCertifiedGenesis(genesis, params, log);
    }

    /** @param block of the chain of this node, at or below the one that began the present view */
    private boolean isCertifiedByItsView(HashedCertifiedBlock block) {
        if (block.height().equals(ULong.MIN)) {
            return isCertifiedByFounders(block);
        }
        var stored = store.getCertifiedBlock(ULong.valueOf(block.block.getHeader().getLastReconfig()));
        if (stored == null) {
            return false; // this node joined after that view had begun
        }
        var view = new HashedCertifiedBlock(params.digestAlgorithm(), stored);
        var seats = seatsOf(view).size();
        return block.certifiedBlock.getCertificationsCount() <= seats
               && StoredChain.certifications(block, view.block.hasGenesis() ? view.block.getGenesis().getInitialView()
                                                                            : view.block.getReconfigure(),
                                             params.member().getId()) > Committee.toleranceOf(seats);
    }

    /** @return the block after the head, if this node got it other than by gossip, or null */
    private HashedCertifiedBlock nextHeld() {
        if (blockChainState.getHead().height() == null
        && committeeState.getCommittee() instanceof GenesisFormation formation && formation.genesis() != null) {
            return formation.genesis(); // whatever else of its height has come
        }
        var next = missedBlocks.next();
        return next != null ? next : nextStored();
    }

    /**
     * @return the block after the head if it is in the store, or null. A node that has joined fetched the chain up to
     * the block it joined from, and has yet to apply it.
     */
    private HashedCertifiedBlock nextStored() {
        var height = currentHeight();
        var next = store.getCertifiedBlock(height == null ? ULong.valueOf(0) : height.add(1));
        if (next == null) {
            return null;
        }
        var block = new HashedCertifiedBlock(params.digestAlgorithm(), next);
        storedAhead = new StoredAhead(null, only(List.of(block))); // it has yet to be validated
        return block;
    }

    /** These blocks, and not copies of them, which can have other certifications */
    private static Set<HashedCertifiedBlock> only(List<HashedCertifiedBlock> blocks) {
        Set<HashedCertifiedBlock> only = Collections.newSetFromMap(new IdentityHashMap<>());
        only.addAll(blocks);
        return only;
    }

    /**
     * Whether the committee of the present view certifies a block that waits for others below it. Anyone can make up a
     * block for which the ones below will never come. It would stay in the queue, and this node would look as if it had
     * missed blocks. That cannot be told of a block of a later view, whose committee is not known yet, and such a
     * forgery stays. The lowest waiting block is looked at again and again, so the answer for it is kept.
     */
    private boolean isCertified(HashedCertifiedBlock waiting) {
        if (waiting.hash.equals(certifiedWaiting)) {
            return true;
        }
        final Committee c = committeeState.getCommittee();
        if (c != null && !c.validate(waiting)) {
            return false;
        }
        certifiedWaiting = waiting.hash;
        return true;
    }

    /**
     * Dispatches a validated block to the committee for processing.
     * MUST be called outside headLock to maintain lock disjointness invariant.
     * May acquire viewStateLock via reconfigure callback.
     *
     * @param accepted the validated block to dispatch
     */
    private void dispatchBlock(HashedCertifiedBlock accepted) {
        final Committee c = committeeState.getCommittee();
        if (c == null) {
            log.error("No committee to dispatch block: {} hash: {} height: {} on: {}", accepted.block.getBodyCase(),
                      accepted.hash, accepted.height(), params.member().getId());
            transitions.fail();
            return;
        }
        c.accept(accepted);
        log.info("Accepted block: {} hash: {} height: {} body: {} on: {}", accepted.block.getBodyCase(),
                 accepted.hash, accepted.height(), accepted.block.getBodyCase(), params.member().getId());
    }

    private void consume(HashedCertifiedBlock next, HashedCertifiedBlock cur) {
        blockConsumer.consumeWithValidation(next, cur, this::accept, this::isNext);
    }


    private void execute(List<Transaction> execs) {
        final var h = blockChainState.getHead();
        log.info("Executing transactions for block: {} hash: {} height: {} txns: {} on: {}", h.block.getBodyCase(),
                 h.hash, h.height(), execs.size(), params.member().getId());
        for (int i = 0; i < execs.size(); i++) {
            var exec = execs.get(i);
            Digest hash = hashOf(exec, params.digestAlgorithm());
            var stxn = session.complete(hash);
            try {
                params.processor()
                      .execute(i, CHOAM.hashOf(exec, params.digestAlgorithm()), exec,
                               stxn == null ? null : stxn.onCompletion());
            } catch (Throwable t) {
                log.error("Exception processing transaction: {} block: {} height: {} on: {}", hash, h.hash, h.height(),
                          params.member().getId());
            }
        }
    }

    public CheckpointSegments fetch(CheckpointReplication request) {
        CheckpointState state = checkpointManager.getCheckpointState(ULong.valueOf(request.getCheckpoint()));
        if (state == null) {
            log.info("No cached checkpoint for {} on: {}", request.getCheckpoint(), params.member().getId());
            return CheckpointSegments.getDefaultInstance();
        }

        return CheckpointSegments.newBuilder()
                                 .addAllSegments(state.fetchSegments(BloomFilter.from(request.getCheckpointSegments()),
                                                                     params.maxCheckpointSegments()))
                                 .build();
    }

    /**
     * @return the blocks asked for that this node holds. None before it has applied any: what a joining node has in its
     * store is not yet known to be the chain, and it cannot say what the members hold.
     */
    public Blocks fetchBlocks(BlockReplication rep) {
        if (currentHeight() == null) {
            return Blocks.getDefaultInstance();
        }
        BloomFilter<ULong> bff = BloomFilter.from(rep.getBlocksBff());
        Blocks.Builder blocks = Blocks.newBuilder();
        store.fetchBlocks(bff, blocks, 100, ULong.valueOf(rep.getFrom()), ULong.valueOf(rep.getTo()),
                          rep.getLowestFirst());
        var lowest = ULong.valueOf(rep.getTo());
        if (currentHeight().compareTo(lowest) >= 0 && !store.containsBlock(lowest)) {
            var kept = store.lowestFrom(lowest);
            if (kept != null) {
                blocks.setLowestKept(kept.longValue());
            }
        }
        return blocks.build();
    }

    public Blocks fetchViewChain(BlockReplication rep) {
        if (currentHeight() == null) {
            return Blocks.getDefaultInstance();
        }
        BloomFilter<ULong> bff = BloomFilter.from(rep.getBlocksBff());
        Blocks.Builder blocks = Blocks.newBuilder();
        store.fetchViewChain(bff, blocks, 100, ULong.valueOf(rep.getFrom()), ULong.valueOf(rep.getTo()));
        return blocks.build();
    }

    private void genesisInitialization(final HashedBlock h, final List<Transaction> initialization) {
        log.info("Executing genesis initialization block: {} on: {}", h.hash, params.member().getId());
        try {
            params.processor().genesis(h.hash, initialization);
        } catch (Throwable t) {
            log.error("Exception processing genesis initialization block: {} on: {}", h.hash, params.member().getId(),
                      t);
            transitions.fail();
            throw t;
        }
    }

    public String getLabel() {
        return "CHOAM" + params.member().getId() + params.context().getId();
    }

    private boolean isNext(HashedBlock next) {
        final var h = blockChainState.getHead();
        if (h.height() == null) {
            // Head is NullBlock - only genesis (height 0) is valid
            return next.height().equals(ULong.valueOf(0));
        }
        return next.height().equals(h.height().add(1));
    }

    public void join(SignedViewMember nextView, Digest from) {
        if (!controlState.isStarted()) {
            // Stopped, possibly on a protocol failure, while still a member of the view: nothing it takes is published
            throw new StatusRuntimeException(FAILED_PRECONDITION);
        }
        var c = committeeState.getCommittee();
        if (c == null) {
            log.trace("No committee for: {} to join: {} diadem: {} on: {}", from,
                      Digest.from(nextView.getVm().getView()), Digest.from(nextView.getVm().getDiadem()),
                      params.member().getId());
            throw new StatusRuntimeException(FAILED_PRECONDITION);
        }
        c.join(nextView, from);
    }

    public Supplier<PendingViews> pendingViews() {
        return () -> new PendingViews(viewStateHolder.getPendingViews());
    }

    public void process() {
        blockDispatcher.processBlock();
    }

    /**
     * Whether little of the heap is free, which is logged.
     * Delegates to ReconfigurationCoordinator.
     *
     * @return true if heap usage exceeds (1.0 - minFreeMemoryRatio), false otherwise
     */
    public boolean isMemoryPressureHigh() {
        return reconfigCoordinator.isMemoryPressureHigh();
    }

    /**
     * Execute view reconfiguration.
     * Delegates to ReconfigurationCoordinator.
     *
     * @param hash        view identifier hash
     * @param reconfigure reconfiguration proto
     */
    private void reconfigure(Digest hash, Reconfigure reconfigure) {
        reconfigCoordinator.reconfigure(hash, reconfigure);
    }

    /**
     * Synchronize this node, which has no state yet, with the other members.
     *
     * @param heard a block heard of by gossip. It shows that there is a chain, and no more: the members are asked which
     *              block to join from
     * @throws IllegalStateException if there is no such block, or this node already has state: synchronizing would
     *                               restore a checkpoint over it. A bootstrap under way is left alone.
     */
    @Override
    public void recover(HashedCertifiedBlock heard) {
        requireRecoverable(heard);
        lastHeard = heard;
        log.info("Recovering, having heard of: {} height: {} on: {}", heard.hash, heard.height(),
                 params.member().getId());
        cancelSynchronization();
        cancelBootstrap();
        var attempt = new JoinAttempt(params, store, comm, scheduler, this::committeeOf,
                                      elected -> blockChainState.joiningFrom(elected.height()));
        var bootstrap = attempt.join();
        asyncOperationState.getFutureBootstrapRef().set(bootstrap);
        bootstrap.whenComplete((_, t) -> {
            if (t != null) {
                attempt.abandon(currentHeight());
            }
        });
        // on a thread of its own: it may be complete already, and the state machine is not yet out of this transition
        bootstrap.whenCompleteAsync((s, t) -> {
            if (!bootstrap.isCancelled()) {
                if (t != null) {
                    attempt.abandon(currentHeight()); // before the next attempt, whichever thread is first
                }
                bootstrapped(heard, attempt.anchor(), s, t);
            }
        }, threads);
    }

    /**
     * @return the block that shows that there is a chain, whichever attempt to join it began with, or null
     */
    public HashedCertifiedBlock lastHeard() {
        return lastHeard;
    }

    private void bootstrapped(HashedCertifiedBlock heard, HashedCertifiedBlock anchor, SynchronizedState state,
                              Throwable failure) {
        try {
            if (failure == null) {
                if (heard.height().compareTo(anchor.height()) > 0) {
                    blockChainState.addPending(heard); // it may be the next
                }
                synchronize(state);
                asyncOperationState.resetBootstrapRestarts();
            } else if (Bootstrapper.isUnobtainable(failure)) {
                resynchronize(anchor, failure);
            } else {
                log.error("Synchronization failed on: {}", params.member().getId(), failure);
                transitions.fail();
            }
        } catch (Throwable e) {
            log.error("Cannot synchronize having heard of: {} on: {}", heard.hash, params.member().getId(), e);
            transitions.fail();
        }
    }

    /** Whether this member has restored its chain and knows all members of the committee of the view that ends in */
    public boolean isCommitteeKnown() {
        var view = blockChainState.getView();
        if (view.height() == null) {
            return false;
        }
        var seats = seatsOf(view);
        return known(seats) == seats.size();
    }

    /**
     * A member that has restored its chain waits for nothing but the members of its committee. This looks for them until all
     * are known. It doesn't count the rounds of gossip, as one round takes seconds while members don't answer. If some
     * stay away, the member goes on without them after a number of rounds, see {@link #resume()}
     */
    private void resumeOnceCommitteeIsKnown() {
        if (!controlState.isStarted() || committeeState.getCommittee() != null) {
            return;
        }
        if (isCommitteeKnown() && resumeUnlessSeated()) {
            return;
        }
        var pause = params.gossipDuration().compareTo(LOOK_FOR_COMMITTEE) < 0 ? params.gossipDuration() : LOOK_FOR_COMMITTEE;
        try {
            scheduler.schedule(() -> Threads.start(scheduler, Utils.wrapped(this::resumeOnceCommitteeIsKnown, log)),
                               pause.toNanos(), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) {
            log.trace("Stopped on: {}", params.member().getId());
        }
    }

    /**
     * {@link #resume() Resume}, unless that is done. Both the thread of the gossip and one that looks for the committee come
     * here.
     *
     * @return false if this member has to go on waiting
     */
    public boolean resumeUnlessSeated() {
        synchronized (seating) {
            if (!controlState.isStarted() || committeeState.getCommittee() != null) {
                return true;
            }
            var resumed = resume();
            final var c = committeeState.getCommittee();
            if (c != null && !controlState.isStarted()) {
                c.complete(); // stop() may have come before there was one. It can't wait for this, as this may wait for it
            }
            return resumed;
        }
    }

    private static List<Join> seatsOf(HashedCertifiedBlock view) {
        return (view.block.hasGenesis() ? view.block.getGenesis().getInitialView()
                                        : view.block.getReconfigure()).getJoinsList();
    }

    private long known(List<Join> seats) {
        return seats.stream()
                    .filter(j -> context().getMember(Digest.from(j.getMember().getVm().getId())) != null)
                    .count();
    }

    /**
     * Go on with the chain restored from the block store, in the view it ends in: as a member of its committee if this
     * member has the seat still, else as a client.
     *
     * @return false if this member has not restored its chain, or does not know enough of the committee yet
     */
    public boolean resume() {
        var view = blockChainState.getView();
        if (view.height() == null) {
            return false;
        }
        var joins = seatsOf(view);
        var present = known(joins);
        // A seat whose member is not known by now stays empty for all of the view
        if (present < joins.size() && (present < Committee.quorumOf(joins.size())
                                       || resumeAttempts.incrementAndGet() < RESUME_ATTEMPTS)) {
            log.info("Not resuming view: {} yet, members: {} of: {} on: {}", view.hash, present, joins.size(),
                     params.member().getId());
            return false;
        }
        log.info("Resuming view: {} height: {} at block: {} members: {} of: {} on: {}", view.hash, view.height(),
                 currentHeight(), present, joins.size(), params.member().getId());
        transitions.resume();
        if (committeeState.getCommittee() == null) {
            return true; // failed
        }
        // The others may not have been given this member's key for the next view. Before new blocks are applied, as this
        // may be one of them
        for (var next = stored(view.height().add(1)); next != null; next = stored(next.height().add(1))) {
            if (next.block.hasAssemble()) {
                // Not only the first: there is another for each committee chosen
                committeeState.getCommittee().assemble(next.block.getAssemble());
            }
        }
        transitions.combine();
        // Members which stopped at the end of a view can be on either side of it, with too few on each to go on
        missedBlocks.resume();
        return true;
    }

    /** The members have other blocks than this one, which cannot go on from its store. Told by a thread that holds a lock */
    private void onAnotherChain() {
        Threads.start(scheduler, Utils.wrapped(() -> {
            transitions.fail();
        }, log));
    }

    /** The newest membership this member has been told of. That of the committee stays as it was when it was seated */
    private Context<Member> newestMembership() {
        var newest = viewStateHolder.getPendingViews().last();
        return newest == null ? params.context() : newest.context();
    }

    /** Take up the committee of the restored view, as part of the transition out of recovery */
    public void resumeCommittee() {
        var view = blockChainState.getView();
        reconfigCoordinator.resume(view);
        if (getNextView().member().getConsensusKey().equals(ConsensusRecords.keyOf(view, params.member().getId()))) {
            rotateViewKeys(); // stopped as this view began
        }
    }

    private HashedCertifiedBlock stored(ULong height) {
        var block = store.getCertifiedBlock(height);
        return block == null ? null : new HashedCertifiedBlock(params.digestAlgorithm(), block);
    }

    /** The member's part in the committee of the view */
    private Committee seated(HashedCertifiedBlock view, Map<Member, Verifier> validators, NextView offered) {
        var seat = consensusRecords.take(view, params.member().getId(), offered);
        if (seat.isEmpty()) {
            log.warn("No consensus key of view: {}, or no record of its use: taking no part in its committee on: {}",
                     view.hash, params.member().getId());
            keepConnections(List.of(), List.of());
            return new Client(this, validators, Associate.viewOf(view).getJoinsCount(), view.hash);
        }
        var last = view.block.hasGenesis() ? view : stored(ULong.valueOf(view.block.getHeader().getLastCheckpoint()));
        try {
            var associate = new Associate(this, view, validators, seat.get(),
                                 last == null ? checkpointManager.currentCheckpoint() : last,
                                 () -> {
                                     var next = stored(view.height().add(1));
                                     return next != null && next.block.hasCheckpoint() ? next : null;
                                 });
            keepConnections(validators.keySet(), List.of());
            log.info("Seated in the committee of view: {} height: {} on: {}", view.hash, view.height(),
                     params.member().getId());
            return associate;
        } catch (Throwable t) {
            seat.get().journal().close();
            throw t;
        }
    }

    /**
     * @throws IllegalStateException if this node cannot synchronize from the block
     */
    public void requireRecoverable(HashedCertifiedBlock anchor) {
        if (anchor.height() == null) {
            throw new IllegalStateException("No block to synchronize from");
        }
        var current = blockChainState.getHead();
        if (current.height() != null) {
            throw new IllegalStateException(
            "Already at block: %s height: %s, cannot synchronize a node that has state, blocks pending: %s".formatted(
            current.hash, current.height(), blockChainState.getPendingSize()));
        }
    }

    /**
     * The attempt could not obtain what it needed. Discard it and return to RECOVERING, to try again when there is a
     * block later than the anchor, or when none has come for a while. Nothing fetched has been applied, and all of it is removed from the store, so the next
     * attempt validates from the beginning.
     *
     * @param anchor the block elected to join from, or null if the attempt did not get that far
     */
    private void resynchronize(HashedCertifiedBlock anchor, Throwable cause) {
        // No transition between finding this member still bootstrapping and leaving that state
        transitions.fsm().synchonizeOnState(() -> discardAttempt(anchor, cause));
    }

    private void discardAttempt(HashedCertifiedBlock anchor, Throwable cause) {
        if (!controlState.isStarted()) {
            return;
        }
        var from = anchor == null ? "none" : anchor.hash + " height: " + anchor.height();
        if (transitions.fsm().getCurrentState() != Combine.Mercantile.BOOTSTRAPPING) {
            // Not a join (stall recovery bootstraps a running member): the committee it has stays
            log.warn("Cannot complete anchor: {} while: {}, discarding it: {} on: {}", from,
                     transitions.fsm().getCurrentState(), cause.getMessage(), params.member().getId());
            return;
        }
        asyncOperationState.clearBootstrapFuture();
        var attempt = asyncOperationState.incrementBootstrapRestarts();

        // Only the newest block heard of can show that the members have moved on
        HashedCertifiedBlock newest = null;
        for (var next = blockChainState.pollPending(); next != null; next = blockChainState.pollPending()) {
            newest = next;
        }
        if (newest != null && (anchor == null || newest.height().compareTo(anchor.height()) > 0)) {
            blockChainState.addPending(newest);
        }

        // A founder may be needed to form the genesis, and has not been told of a chain by more than can be faulty
        if (attempt >= params.maxSyncAttempts() && !isFounding()) {
            // As a failed bootstrap: onFailure is completed and the node stops
            log.error("Cannot join after {} attempts, the last from anchor: {} because: {} on: {}", attempt, from,
                      cause.getMessage(), params.member().getId());
            transitions.fail();
            return;
        }
        log.warn("Cannot complete anchor: {}, discarding it: attempt: {} of: {} because: {} on: {}", from, attempt,
                 params.maxSyncAttempts(), cause.getMessage(), params.member().getId());

        var formation = committeeState.getCommittee();
        committeeState.setCommittee(null);
        if (formation != null) {
            formation.complete();
        }
        transitions.synchronizationFailed();
    }

    @Override
    public void restore(HashedCertifiedBlock checkpoint) throws IllegalStateException {
        stateRestorer.restore(checkpoint);
        viewStateLock.lock();
        try {
            // The next view is named by the block of this one, as when the reconfiguration is executed
            viewStateHolder.setNextViewId(blockChainState.getView().hash);
        } finally {
            viewStateLock.unlock();
        }
        session.setView(blockChainState.getView());
        present();
    }

    /**
     * Ask the other members for the chain of the group, as a member that hears no block does: a quiet group makes few. This
     * completes once all have been asked, or enough to know that the group is past its first checkpoint, or that it is not
     * and a newcomer can go on from the genesis. Those that do not answer are not counted, see
     * {@link ChainReports#answered()}.
     * <p>
     * Only what the founders have said a short while ago tells that a newcomer can go on from the genesis, and to ask a large
     * group one after another takes longer than that. So they are asked at the same time: first of all if this member knows
     * who they are, and again once the others have been asked, as the genesis names them.
     */
    public CompletableFuture<ChainReports> askForChain() {
        var others = params.context()
                           .allMembers()
                           .filter(m -> !m.getId().equals(params.member().getId()))
                           .toList();
        var reports = new ChainReports(params);
        if (others.isEmpty()) {
            return CompletableFuture.completedFuture(reports);
        }
        var asked = new CompletableFuture<ChainReports>();
        var founders = params.founding() == null ? Set.<Digest>of() : Set.copyOf(params.founding().founders());
        Runnable again = () -> askFounders(others, reports.isAtStart() ? Set.of() : reports.founders(), reports, asked,
                                           () -> asked.complete(reports));
        askFounders(others, founders, reports, asked,
                    () -> chainFrom(others).iterate(this::askHowFar, (reply, _, _, member) -> {
                        heard(reports, reply, member);
                        if (reports.isSettled()) {
                            asked.complete(reports);
                        }
                        return !asked.isDone();
                    }, again, params.gossipDuration()));
        return asked;
    }

    /** Ask those of the members that are founders, all at once, and go on if that does not complete it */
    private void askFounders(List<Member> members, Set<Digest> founders, ChainReports reports,
                             CompletableFuture<ChainReports> asked, Runnable next) {
        var those = members.stream().filter(m -> founders.contains(m.getId())).toList();
        if (isFounding() || those.isEmpty()) {
            next.run();
            return;
        }
        chainFrom(those).atOnce().iterate(this::askHowFar, (reply, _, _, member) -> {
            heard(reports, reply, member);
            if (reports.isSettled() || reports.isAtStart()) {
                asked.complete(reports);
            }
            return !asked.isDone();
        }, next, params.gossipDuration());
    }

    private Asked askHowFar(Terminal link) {
        var at = System.nanoTime();
        return new Asked(link.sync(Synchronize.newBuilder().setHeight(ULong.MAX.longValue()).build()), at);
    }

    private SliceIterator<Terminal> chainFrom(List<Member> members) {
        return new SliceIterator<>("Chain[%s]".formatted(params.member().getId()), params.member(), members, comm,
                                   scheduler);
    }

    private static void heard(ChainReports reports, Optional<Asked> reply, Member from) {
        reply.filter(a -> a.answer != null).ifPresent(a -> reports.add(from.getId(), a.answer, a.at));
    }

    /**
     * Ask the members for the block after the genesis. It is a checkpoint, which the founders make as soon as they have the
     * genesis, and no member drops it. So one member is enough to show that the group has a checkpoint to join from.
     *
     * @return completes with the block, certified by the committee of the genesis, or empty if no member that answers has it
     */
    public CompletableFuture<Optional<HashedCertifiedBlock>> askForFirstBlock(HashedCertifiedBlock genesis) {
        var others = params.context()
                           .allMembers()
                           .filter(m -> !m.getId().equals(params.member().getId()))
                           .toList();
        if (others.isEmpty()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        var committee = committeeOf(genesis.block.getGenesis().getInitialView());
        var asked = new CompletableFuture<Optional<HashedCertifiedBlock>>();
        var request = BlockReplication.newBuilder()
                                      .setFrom(1)
                                      .setTo(1)
                                      .setBlocksBff(new BloomFilter.ULongBloomFilter(0, 1, 0.1).toBff())
                                      .setLowestFirst(true)
                                      .build();
        new SliceIterator<>("First block[%s]".formatted(params.member().getId()), params.member(), others, comm,
                            scheduler).iterate(link -> link.fetchBlocks(request), (reply, _, _, member) -> {
            try {
                var first = reply.stream()
                                 .flatMap(b -> b.getBlocksList().stream())
                                 .limit(1)
                                 .map(b -> new HashedCertifiedBlock(params.digestAlgorithm(), b))
                                 .filter(b -> b.block.hasCheckpoint() && b.height().equals(ULong.valueOf(1)) && genesis.hash.equals(b.getPrevious())
                                 && committee.validate(b))
                                 .findFirst();
                if (first.isPresent()) {
                    asked.complete(first);
                }
            } catch (RuntimeException | AssertionError e) { // a digest of the wrong size is an assertion
                log.warn("Malformed block from: {} on: {}", member.getId(), params.member().getId(), e);
            }
            return !asked.isDone();
        }, () -> asked.complete(Optional.empty()), params.gossipDuration());
        return asked;
    }

    /** Answer another founder. A member that has the genesis answers with it, whether it has formed it or not */
    public FoundingAnswer found(FoundingQuery query, Digest from) {
        var genesis = blockChainState.getGenesis();
        if (genesis == null) {
            var forming = exchange;
            return forming == null ? FoundingAnswer.getDefaultInstance() : forming.answer(query, from);
        }
        if (!query.getFounding().equals(genesis.block.getGenesis().getInitialView().getId())) {
            return FoundingAnswer.getDefaultInstance();
        }
        var checkpoint = checkpointManager.currentCheckpoint();
        return GenesisExchange.answerWith(genesis, checkpoint == null || checkpoint.height() == null ? 0
                                                                                                     : checkpoint.height()
                                                                                                                 .longValue(),
                                          query);
    }

    /** Whether this member takes part in the founding of the group, and has no genesis yet */
    public boolean isFounding() {
        return exchange != null && blockChainState.getHead().height() == null;
    }

    /** A founder has heard of this genesis by gossip */
    public void heard(HashedCertifiedBlock genesis) {
        var forming = exchange;
        if (forming != null) {
            forming.heard(genesis);
        }
    }

    /**
     * Go on from the genesis that the founders have formed, if this member is one of them and has it. Only while
     * recovering
     *
     * @return whether it does
     */
    public boolean startFromFounding() {
        var forming = exchange;
        var genesis = forming == null ? null : forming.genesis().orElse(null);
        if (genesis == null) {
            return false;
        }
        switch (forming.onset()) {
        case UNKNOWN -> {
            return false;
        }
        case GENESIS -> {
            constructBlock(genesis).publish(genesis.hash, genesis.certifiedBlock, false);
            return startFrom(genesis);
        }
        case PAST -> transitionsBootstrap(genesis);
        }
        return true;
    }

    /**
     * Go on from the genesis, and take the blocks after it as they come. Only while recovering. A member that has done so
     * cannot join from a checkpoint any more
     *
     * @return whether it does
     */
    public boolean startFrom(HashedCertifiedBlock genesis) {
        if (!committeeState.compareAndSetCommittee(null, new GenesisFormation(this, genesis, log))) {
            return false;
        }
        log.info("Starting from genesis: {} on: {}", genesis.hash, params.member().getId());
        transitionsRegenerate();
        return true;
    }

    /** The founders have formed the genesis. Told again until this member has applied one */
    private void founded() {
        if (!controlState.isStarted()) {
            return;
        }
        if (blockChainState.getHead().height() != null) {
            exchange.stop();
            return;
        }
        // A join under way goes on. If it comes to nothing, this member is back in recovery
        transitions.fsm().synchonizeOnState(() -> {
            if (controlState.isStarted() && transitions.fsm().getCurrentState() == Mercantile.RECOVERING) {
                startFromFounding();
            }
        });
    }

    /** The committee that certifies the blocks of the view, for a node that is catching up */
    private Committee committeeOf(Reconfigure view) {
        return new CommitteeSynchronizer(this, validatorsOf(view, params.context(), params.member().getId(), log),
                                         view.getJoinsCount(), log);
    }

    /**
     * The committee of the view this node has restored. Until the next reconfiguration this node is no part of it, and a
     * client of it. The next committee may be chosen from all the members, and it cannot be formed without the keys of a
     * quorum.
     */
    private Committee restoredCommitteeOf(Reconfigure view) {
        var validators = validatorsOf(view, params.context(), params.member().getId(), log);
        var seats = view.getJoinsCount();
        // The id of the view is set once it is restored
        return new CommitteeSynchronizer(this, validators, seats, log, Suppliers.memoize(
        () -> new Client(this, validators, seats, viewStateHolder.getNextViewId())));
    }

    private void restoreFrom(HashedCertifiedBlock block, CheckpointState checkpoint) {
        checkpointManager.restoreFromCheckpoint(block, checkpoint);
        restore(block);
    }

    public void rotateViewKeys() {
        //        if (committeeState.getCommittee() != null && !(committeeState.getCommittee() instanceof Associate)) {
        //            log.info("rotate view calls on: {}", params.member().getId(), new Exception("Rotate view keys"));
        //        }
        NextView next;
        try {
            next = nextKey();
            // The block that names the key before this one has to last at least as long as this one. A member that comes
            // back without the block, and with this key, would drop the key of its seat
            store.sync();
            consensusRecords.add(next);
        } catch (RuntimeException | Error e) {
            // Going on, it would offer a key it has used
            log.error("Cannot make or keep the next consensus key on: {}", params.member().getId(), e);
            if (transitions == null) {
                throw e;
            }
            transitions.fail();
            return;
        }
        viewStateHolder.setNext(next);
    }

    private NextView nextKey() {
        KeyPair keyPair = params.viewSigAlgorithm().generateKeyPair();
        PubKey pubKey = bs(keyPair.getPublic());
        JohnHancock signed = params.member().sign(pubKey.toByteString());
        if (signed == null) {
            throw new IllegalStateException("The consensus key is not signed");
        }
        var committee = committeeState.getCommittee();
        log.trace("Generated next view consensus key: {} sig: {} committee: {} on: {}",
                  params.digestAlgorithm().digest(pubKey.getEncoded()),
                  params.digestAlgorithm().digest(signed.toSig().toByteString()),
                  committee == null ? "<no formation>" : committee.getClass().getSimpleName(), params.member().getId());
        var valueKey = ValueKeys.generate();
        return new NextView(ValueKeys.name(ViewMember.newBuilder()
                                                     .setId(params.member().getId().toDigeste())
                                                     .setConsensusKey(pubKey)
                                                     .setSignature(signed.toSig()), valueKey.publicKey()).build(),
                            keyPair, valueKey);
    }

    private Function<SubmittedTransaction, SubmitResult> service() {
        return stx -> {
            //            log.trace("Submitting transaction: {} in service() on: {}", stx.hash(), params.member());
            final var c = committeeState.getCommittee();
            if (c == null) {
                return SubmitResult.newBuilder().setResult(Result.NO_COMMITTEE).build();
            }
            try {
                return c.submitTxn(stx);
            } catch (StatusRuntimeException e) {
                stx.answerLost().set(true);
                return SubmitResult.newBuilder()
                                   .setResult(Result.UNAVAILABLE)
                                   .setErrorMsg(e.getStatus().toString())
                                   .build();
            }
        };
    }

    /**
     * How gossip handles blocks. It refuses one without the body that its header names, and one with a certification that
     * is larger than any can be. None has a former hash, since no build that knew blocks by another one takes part. The
     * function that says so has to stay: gossip looks up the present hash in another way where there is none.
     *
     * @param judge what to make of the others
     */
    static MessageAdapter gossipAdapter(DigestAlgorithm digestAlgorithm, Function<CertifiedBlock, Verdict> judge) {
        return new MessageAdapter(any -> verdictOf(any, digestAlgorithm, judge), any -> gossipHash(any, digestAlgorithm),
                                  _ -> Collections.emptyList(), (_, any) -> any, AgedMessageOrBuilder::getContent,
                                  _ -> null, CHOAM::heightOf);
    }

    private static Long heightOf(ByteString any) {
        try {
            var block = CertifiedBlock.parseFrom(any).getBlock();
            return block.hasHeader() ? block.getHeader().getHeight() : null;
        } catch (InvalidProtocolBufferException e) {
            return null;
        }
    }

    private static Verdict verdictOf(ByteString any, DigestAlgorithm digestAlgorithm,
                                     Function<CertifiedBlock, Verdict> judge) {
        try {
            var block = CertifiedBlock.parseFrom(any);
            if (block.getCertificationsList().stream().anyMatch(c -> c.getSerializedSize() > GenesisExchange.MAX_CERTIFICATION)) {
                return Verdict.FALSE;
            }
            return HashedBlock.hasOwnBody(block.getBlock(), digestAlgorithm) ? judge.apply(block) : Verdict.FALSE;
        } catch (InvalidProtocolBufferException e) {
            log.debug("Not a block, dropped");
            return Verdict.FALSE;
        }
    }

    /**
     * What gossip knows a block by, whatever the order of its certifications. It covers all of the block and each
     * certification: gossip drops a message whose hash it already has, so a forgery with the hash of the genuine block
     * would keep that from arriving. The digests of the certifications are digested once more and not combined with an
     * exclusive or, since certifications can be made up that give any value that way.
     */
    private static Digest gossipHash(ByteString any, DigestAlgorithm digestAlgorithm) {
        CertifiedBlock cb;
        try {
            cb = CertifiedBlock.parseFrom(any);
        } catch (InvalidProtocolBufferException e) {
            return digestAlgorithm.digest(any);
        }
        var digests = new ArrayList<ByteBuffer>();
        digests.add(HashedBlock.hash(cb.getBlock(), digestAlgorithm).toByteBuffer());
        cb.getCertificationsList()
          .stream()
          .map(cert -> digestAlgorithm.digest(cert.toByteString()))
          .sorted()
          .map(Digest::toByteBuffer)
          .forEach(digests::add);
        return digestAlgorithm.digest(digests);
    }

    /**
     * Whether the transaction is signed by its source, and the source is a member.
     * <p>
     * A committee member asks this before it lets a transaction into a block: of what is submitted to it, and of what the
     * other committee members put in their units. It is not asked when a block is executed. A member that restores or
     * catches up executes a block long after its production, when the source may no longer be a member, and would then
     * decide differently from those who executed it at the time.
     */
    boolean isValid(Transaction transaction) {
        try {
            var source = sourceOf(Digest.from(transaction.getSource()));
            return source != null && checked.isSigned(transaction, source);
        } catch (RuntimeException e) {
            // a source or signature that does not decode
            log.debug("Malformed transaction on: {}", params.member().getId(), e);
            return false;
        }
    }

    /**
     * The member with this id in the view of the last reconfiguration, in the current membership view, in a view pending or
     * in one that the last reconfiguration left behind. Members take up membership views at different times, and a unit
     * stays out for as long as too few committee members know the source of what is in it. So a source that has left is
     * known until the reconfiguration after the next.
     */
    private Member sourceOf(Digest id) {
        return memberships().map(context -> context.getMember(id)).filter(Objects::nonNull).findFirst().orElse(null);
    }

    /**
     * All members of a committee talk to each other all the time. Have the connections open for as long as this member is in
     * it, and those to the next one before that begins.
     *
     * @param committee - the one this member is in, or none
     * @param next      - the one it is chosen for, or none
     */
    void keepConnections(Collection<Member> committee, Collection<Digest> next) {
        var members = new HashSet<>(committee);
        next.stream().map(this::sourceOf).filter(Objects::nonNull).forEach(members::add);
        params.communications().keep(params.context().getId(), members);
        if (!controlState.isStarted()) {
            params.communications().keep(params.context().getId(), List.of()); // stopped meanwhile
        }
    }

    /** The members that transactions can come from */
    Stream<Member> knownMembers() {
        return memberships().flatMap(Context::allMembers).distinct();
    }

    /** Whether the member is or was in a view of the group that this member has had, in this term or the one before */
    boolean hasKnown(Digest member) {
        return memberships().anyMatch(context -> context.isMember(member));
    }

    private Stream<Context<Member>> memberships() {
        return Stream.concat(Stream.of(params.context(), combine.getContext()),
                             Stream.of(viewStateHolder.getPendingViews(), viewStateHolder.getFormerViews())
                                   .flatMap(pending -> pending.views().values().stream())
                                   .map(ImmutablePendingViews.PendingView::context));
    }

    /**
     * Submit a transaction from a client. The transaction must have the submitter as its source, and its signature.
     * <p>
     * The committee takes the transactions of its view only, and puts each into a block once at most.
     *
     * @return the SubmitResult describing the outcome
     */
    SubmitResult submit(Transaction request, Digest from) {
        if (from == null) {
            return SubmitResult.getDefaultInstance();
        }
        if (sourceOf(from) == null) { // one that has just joined is in a pending view, until the next reconfiguration
            log.debug("Invalid transaction submission from non member: {} on: {}", from, params.member().getId());
            return SubmitResult.newBuilder().setResult(Result.INVALID_SUBMIT).build();
        }
        if (!from.toDigeste().equals(request.getSource())) {
            log.debug("Invalid transaction submission, the source is not the submitter: {} on: {}", from,
                      params.member().getId());
            return SubmitResult.newBuilder()
                               .setResult(Result.INVALID_SUBMIT)
                               .setErrorMsg("Transaction source is not the submitter")
                               .build();
        }
        if (!isValid(request)) {
            log.debug("Invalid transaction signature from: {} on: {}", from, params.member().getId());
            return SubmitResult.newBuilder()
                               .setResult(Result.INVALID_SUBMIT)
                               .setErrorMsg("Invalid transaction signature")
                               .build();
        }
        final var c = committeeState.getCommittee();
        if (c == null) {
            log.debug("No committee to submit txn from: {} on: {}", from, params.member().getId());
            return SubmitResult.newBuilder().setResult(Result.NO_COMMITTEE).build();
        }
        return c.submit(request);
    }

    public Initial sync(Synchronize request, Digest from) {
        return recoveryCoordinator.buildSyncState(request, from);
    }

    private void synchronize(SynchronizedState state) {
        if (state.lastCheckpoint() == null && committeeState.getCommittee() instanceof GenesisFormation formation) {
            formation.elected(state.genesis());
        }
        recoveryCoordinator.applySyncState(state);
    }

    private void synchronizedProcess(CertifiedBlock certifiedBlock) {
        syncValidator.processSynchronizedBlock(certifiedBlock);
    }


    /**
     * Capture current CHOAM state snapshot for validation.
     * Delegates to StateSnapshotCapture.
     *
     * @return Immutable snapshot of current state
     */
    private com.hellblazer.delos.choam.support.CHOAMStateSnapshot captureStateSnapshot() {
        return stateSnapshotCapture.captureStateSnapshot();
    }

    /** What a member has answered, or null, and when it was asked */
    private record Asked(Initial answer, long at) {
    }

    /** The block that began the view this node is in, and the committee that certifies the blocks after it */
    private record PresentView(HashedCertifiedBlock view, Committee committee, int seats, Set<Digest> seated) {
    }

    /** Blocks stored before they are applied, and the committee that certifies them, or null if they are to be validated */
    record StoredAhead(Committee by, Set<HashedCertifiedBlock> blocks) {
        static final StoredAhead NONE = new StoredAhead(null, Set.of());

        private boolean isCertifiedBy(Committee committee, HashedCertifiedBlock block) {
            return by == committee && blocks.contains(block);
        }
    }
}
