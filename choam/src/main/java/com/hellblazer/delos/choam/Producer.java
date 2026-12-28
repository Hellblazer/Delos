/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam;

import com.chiralbehaviors.tron.Fsm;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.choam.fsm.Driven;
import com.hellblazer.delos.choam.fsm.Driven.Earner;
import com.hellblazer.delos.choam.fsm.Driven.Transitions;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.proto.SubmitResult.Result;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.TxDataSource;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.ClosedLogException;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.ethereal.ConsensusLog;
import com.hellblazer.delos.ethereal.Config.Builder;
import com.hellblazer.delos.ethereal.Dag;
import com.hellblazer.delos.ethereal.Ethereal;
import com.hellblazer.delos.ethereal.LevelValues;
import com.hellblazer.delos.ethereal.memberships.ChRbcGossip;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * An "Earner"
 *
 * @author hal.hildebrand
 */
public class Producer {

    private static final Logger                       log                = LoggerFactory.getLogger(Producer.class);
    /**
     * The most bytes of transactions in a block, unless a single one is larger. With its certifications it has to fit
     * into a message, and gRPC refuses those over 4 MiB. It is part of the protocol: members that cut the same
     * transactions at different places make different chains.
     */
    static final         int                          MAX_BLOCK_BYTES    = 3 * 1024 * 1024;
    private static final int                          MAX_PENDING_BLOCKS = 10000;  // Max pending block entries (legacy)
    private static final int                          MAX_PENDING_VALIDATIONS = 100000;  // Max orphan validations (legacy)
    private final ScheduledExecutorService scheduler;
    private final        AtomicReference<HashedBlock> checkpoint         = new AtomicReference<>();
    private final        com.hellblazer.delos.choam.consensus.ConsensusOracle consensusOracle;
    private final        HaltWatch                    haltWatch;
    private final        BooleanSupplier              isBehind;
    private final        TxDataSource                 ds;
    private              Map<Digest, PendingBlock>    pending;  // Either EvictingPendingStore or legacy map
    private              Map<Digest, List<Validate>>  pendingValidations;  // Either EvictingPendingStore or legacy map
    private final        AtomicReference<HashedBlock> previousBlock      = new AtomicReference<>();
    private final        AtomicBoolean                started            = new AtomicBoolean(false);
    private final        AtomicBoolean                stopped            = new AtomicBoolean(false);
    private final        Transitions                  transitions;
    private final        ViewContext                  view;
    private final        Digest                       nextViewId;
    private final        ExecutorService              serialize;
    private final        ViewAssembly                 assembly;
    private final        int                          maxEpoch;
    private final        AtomicBoolean                assembled          = new AtomicBoolean(false);
    private final        FinalBlock                   finalBlock;
    private final        AtomicInteger                epoch              = new AtomicInteger(-1);
    private final        AtomicInteger                preblocks          = new AtomicInteger();
    private final        HashedCertifiedBlock         initialBlock;
    private final        ConsensusLog                 journal;
    private final        ConsensusNotes               notes;
    private final        Supplier<HashedCertifiedBlock> firstCheckpoint; // answers null while this member has none
    private final        ULong                        restored; // the last block this member had when it began
    private final        Object                       replay             = new Object();
    private              boolean                      replaying; // guarded by replay
    private final        Set<Digest>                  ordered            = ConcurrentHashMap.newKeySet();
    private              Set<Digest>                  orphans            = new HashSet<>(); // of this epoch
    private              Set<Digest>                  formerOrphans      = new HashSet<>(); // of the one before

    public Producer(Digest nextViewId, ViewContext view, HashedCertifiedBlock lastBlock,
                    HashedCertifiedBlock checkpoint, String label, ScheduledExecutorService scheduler,
                    Predicate<Transaction> valid, LevelValues values) {
        this(nextViewId, view, lastBlock, checkpoint, label, scheduler, valid, ConsensusLog.NONE, () -> null,
             lastBlock.height(), values);
    }

    /**
     * @param lastBlock       - the block that began the view
     * @param checkpoint      - the last checkpoint before that
     * @param journal         - of what this member has done in the view. If it has entries, the producer first goes
     *                        through the whole of the view again, up to where the member stopped
     * @param firstCheckpoint - gives the checkpoint the view began with, null while this member does not have the block
     * @param restored        - the height of the last block this member has
     * @param values          - of the members, for the vote on timing units
     */
    Producer(Digest nextViewId, ViewContext view, HashedCertifiedBlock lastBlock, HashedCertifiedBlock checkpoint,
             String label, ScheduledExecutorService scheduler, Predicate<Transaction> valid, ConsensusLog journal,
             Supplier<HashedCertifiedBlock> firstCheckpoint, ULong restored, LevelValues values) {
        assert view != null;
        this.journal = journal;
        this.notes = new ConsensusNotes(journal);
        this.firstCheckpoint = firstCheckpoint;
        this.restored = restored;
        this.replaying = !journal.entries().isEmpty();
        this.view = view;
        this.previousBlock.set(lastBlock);
        this.checkpoint.set(checkpoint);
        this.nextViewId = nextViewId;
        this.scheduler = scheduler;
        initialBlock = lastBlock;

        final Parameters params = view.params();
        final var producerParams = params.producer();

        // Initialize pending queues with DoS protection
        if (FeatureFlags.QUEUE_EVICTION.isEnabled()) {
            var maxPendingBlocks = producerParams.maxPendingBlocks() > 0
                ? producerParams.maxPendingBlocks()
                : MAX_PENDING_BLOCKS;
            var maxPendingValidations = producerParams.maxPendingValidations() > 0
                ? producerParams.maxPendingValidations()
                : MAX_PENDING_VALIDATIONS;

            pending = new EvictingPendingStore<PendingBlock>(maxPendingBlocks, (key, value) -> {
                log.debug("Evicted pending block: {} height: {} on: {}", key, value.block.height(),
                         params.member().getId());
            });
            pendingValidations = new EvictingPendingStore<List<Validate>>(maxPendingValidations, (key, value) -> {
                log.debug("Evicted {} orphan validations for block: {} on: {}", value.size(), key,
                         params.member().getId());
            });
            log.info("Queue eviction enabled - max blocks: {}, max validations: {} on: {}",
                    maxPendingBlocks, maxPendingValidations, params.member().getId());
        } else {
            // Legacy unbounded maps (vulnerable to DoS)
            pending = new ConcurrentSkipListMap<>();
            pendingValidations = new ConcurrentSkipListMap<>();
            log.debug("Using legacy unbounded queues (queue eviction disabled) on: {}", params.member().getId());
        }
        final Builder ep = producerParams.ethereal().clone();

        // Number of rounds we can provide data for
        final var blocks = ep.getEpochLength() - 2;
        maxEpoch = ep.getNumberOfEpochs();

        ds = new TxDataSource(params.member(), blocks, params.metrics(), producerParams.maxBatchByteSize(),
                              producerParams.batchInterval(), producerParams.maxBatchCount(), this::isChangingViews);

        log.debug("Producer max elements: {} reconfiguration epoch: {} on: {}", blocks, maxEpoch,
                  params.member().getId());

        var fsm = Fsm.construct(new DriveIn(), Transitions.class, Earner.INITIAL, true);
        fsm.setName("Producer%s on: %s".formatted(getViewId(), params.member().getId()));
        transitions = fsm.getTransitions();

        Config.Builder config = ep.setNumberOfEpochs(-1);

        // Canonical assignment of members -> pid for Ethereal
        Short pid = view.roster().get(params().member().getId());
        if (pid == null) {
            config.setPid((short) 0).setnProc((short) 1);
        } else {
            log.trace("Pid: {} for: {} on: {}", pid, getViewId(), params().member().getId());
            config.setPid(pid).setnProc((short) view.roster().size());
        }
        serialize = Executors.newSingleThreadExecutor(Threads.factory(scheduler, "Producer[" + label + "]"));
        config.setLabel("Producer" + getViewId() + " on: " + params().member().getId());
        // Use the consensus key signer for Producer phase
        config.setSigner(view.getSigner()).setLevelValues(
        Objects.requireNonNull(values, "a committee needs the values of its members"));
        var producerMetrics = params().metrics() == null ? null : params().metrics().getProducerMetrics();

        // Before the gossip: a member that is ahead in this view may answer to it at once, and the first epoch then begins
        assembly = new ViewAssembly(nextViewId, view, Producer.this::addAssembly, this::produceAssemble) {
            @Override
            public boolean complete() {
                if (super.complete()) {
                    log.debug("View reconfiguration: {} gathered: {} complete on: {}", nextViewId,
                              getSlate().keySet().stream().sorted().toList(), params().member().getId());
                    assembled.set(true);
                    return true;
                }
                return false;
            }
        };

        // Create concrete Ethereal and ChRbcGossip, then wrap with ConsensusOracle adapter
        final var etherealConfig = config.build();
        var ethereal = new Ethereal(etherealConfig, TxDataSource.maxUnitSize(params().producer().maxBatchByteSize()), ds, this::serial,
                                    this::epochOpened, label, view.verifiersByPid(),
                                    data -> vouches(data, t -> valid.test(t) || notes.vouches(t)), journal);
        ethereal.startThreadsWith(Threads.factory(scheduler, "Ethereal Consumer[" + label + "]"));
        ethereal.whenEpochBegins(this::newEpoch);
        ethereal.whenLost(this::submitAgain);
        this.finalBlock = FinalBlock.of(ethereal);
        this.haltWatch = HaltWatch.of(ethereal, label);
        this.isBehind = ethereal::isWaiting;
        var gossip = new ChRbcGossip(view.context().getId(), params().member(), view.membership(),
                                     ethereal.processor(), params().communications(), producerMetrics, scheduler,
                                     etherealConfig);
        this.consensusOracle = new com.hellblazer.delos.choam.consensus.EtherealConsensusOracle(ethereal, gossip);

        log.debug("Roster for: {} is: {} on: {}", getViewId(), view.roster(), params().member().getId());

        // Told by consensus, which holds its locks and must not wait for this member to stop
        journal.onFailure(e -> Threads.start(scheduler, Utils.wrapped(() -> {
            log.error("Cannot write the consensus log of: {} on: {}", getViewId(), params.member().getId(), e);
            transitions.failed();
        }, log)));
    }

    /**
     * The epoch this member's consensus reported that it does not get past, if it has. This producer then refuses new
     * transactions until the member has got that epoch from the others, or the next view begins
     */
    public OptionalInt halted() {
        return haltWatch.halted();
    }

    /** @return false if this member cannot verify the join, which may change */
    public boolean join(SignedViewMember viewMember) {
        return assembly.joined(viewMember);
    }

    /** Transactions can come from these members. Their keys are looked up, which can take a while */
    void knows(Stream<Member> members) {
        for (var member : members.toList()) {
            if (stopped.get()) {
                return;
            }
            try {
                notes.knows(member);
            } catch (RuntimeException e) {
                log.warn("Cannot keep the keys of: {} on: {}", member.getId(), params().member().getId(), e);
            }
        }
    }

    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        try {
            Threads.start(scheduler, Utils.wrapped(() -> {
                final Block prev = previousBlock.get().block;
                // genesis block won't ever be 0
                if (prev.hasGenesis() || (prev.hasReconfigure() && prev.getReconfigure().getCheckpointTarget() == 0)) {
                    transitions.checkpoint();
                } else {
                    log.trace("Checkpoint target: {} for: {} on: {}", prev.getReconfigure().getCheckpointTarget(),
                              params().context().getId(), params().member().getId());
                    transitions.start();
                }
            }, log));
        } catch (RejectedExecutionException e) {
            log.trace("Reject fork on: {}", params().member().getId());
        }
    }

    public void stop() {
        close();
    }

    /** @return false if this was closed already */
    private boolean close() {
        // the final block of the view has already cleared "started", which only closes the producer to transactions
        started.set(false);
        if (!stopped.compareAndSet(false, true)) {
            return false;
        }
        log.trace("Closing producer for: {} on: {}", getViewId(), params().member().getId());
        serialize.shutdown();
        consensusOracle.stop();  // Stops both ethereal and gossip
        journal.close();
        ds.close();
        return true;
    }

    public SubmitResult submit(Transaction transaction) {
        if (!started.get()) {
            return SubmitResult.newBuilder().setResult(Result.NO_COMMITTEE).build();
        }
        var halted = haltWatch.halted();
        if (halted.isPresent()) {
            // Nothing this member takes now would be ordered. UNAVAILABLE has the client try again, with another member or
            // in the next view, without counting against it
            return SubmitResult.newBuilder()
                               .setResult(Result.UNAVAILABLE)
                               .setErrorMsg("consensus halted in epoch: " + halted.getAsInt())
                               .build();
        }

        if (isBehind.getAsBoolean()) {
            // It takes transactions again when it has caught up. Another member can order this one now
            return SubmitResult.newBuilder()
                               .setResult(Result.UNAVAILABLE)
                               .setErrorMsg("this member is behind in consensus")
                               .build();
        }

        if (!isOfThisView(transaction)) {
            // Members take up a view at different times. UNAVAILABLE has the client try again
            return SubmitResult.newBuilder()
                               .setResult(Result.UNAVAILABLE)
                               .setErrorMsg("the transaction is not of view: " + initialBlock.hash)
                               .build();
        }
        if (ordered.contains(CHOAM.hashOf(transaction, params().digestAlgorithm()))) {
            return SubmitResult.newBuilder().setResult(Result.PUBLISHED).build(); // the client is to wait for the block
        }
        if (!ds.fits(transaction)) {
            return SubmitResult.newBuilder()
                               .setResult(Result.INVALID_SUBMIT)
                               .setErrorMsg("Transaction is too large, the limit is: %s bytes".formatted(
                               Math.min(params().producer().maxBatchByteSize(), TxDataSource.MAX_BATCH_BYTES)))
                               .build();
        }
        if (ds.offer(transaction)) {
            return SubmitResult.newBuilder().setResult(Result.PUBLISHED).build();
        } else {
            return SubmitResult.newBuilder().setResult(Result.BUFFER_FULL).build();
        }
    }

    /**
     * Whether every transaction in the data of a unit is valid. Data that does not parse holds none, as in
     * {@link #aggregate(List)}; nor do the epoch proofs of Ethereal.
     */
    private static boolean vouches(ByteString data, Predicate<Transaction> valid) {
        try {
            return UnitData.parseFrom(data).getTransactionsList().stream().allMatch(valid);
        } catch (InvalidProtocolBufferException e) {
            return true;
        }
    }

    private void addAssembly(Assemblies assemblies) {
        if (isReplaying()) {
            return; // what is still to be said then, the assembly offers at the end
        }
        if (ds.offer(assemblies)) {
            log.trace("Adding {} joins, {} views on: {}", assemblies.getJoinsCount(), assemblies.getViewsCount(),
                      params().member().getId());
        } else {
            log.trace("Cannot add {} joins, {} views on: {}", assemblies.getJoinsCount(), assemblies.getViewsCount(),
                      params().member().getId());
        }
    }

    private List<UnitData> aggregate(List<ByteString> preblock) {
        var aggregate = preblock.stream().map(e -> {
            try {
                return UnitData.parseFrom(e);
            } catch (InvalidProtocolBufferException ex) {
                log.error("Error parsing unit data on: {}", params().member().getId(), ex);
                return null;
            }
        }).filter(Objects::nonNull).toList();

        aggregate.stream()
                 .flatMap(e -> e.getValidationsList().stream())
                 .map(v -> view.wellFormed("validation", () -> validate(v)))
                 .filter(Objects::nonNull)
                 .filter(p -> !p.published.get())
                 .filter(p -> p.witnesses.size() >= majority())
                 .forEach(this::publish);
        return aggregate;
    }

    private void create(List<ByteString> preblock, boolean endsEpoch) {
        var last = finalBlock.isFinal(endsEpoch);
        var count = preblocks.incrementAndGet();
        if (log.isDebugEnabled()) {
            log.debug("emit #{} epoch: {} hashes: {} last: {} on: {}", count, epoch,
                      preblock.stream().map(DigestAlgorithm.DEFAULT::digest).toList(), last, params().member().getId());
        }
        var aggregate = aggregate(preblock);
        processAssemblies(aggregate);
        processTransactions(last, aggregate);
        if (last && !finalBlock.hasPassed()) {
            finalBlock.passed();
            started.set(false);
            transitions.lastBlock();
        }
    }

    /**
     * While the next committee is chosen, and in the last epoch of this one, members do not rest: both take epochs, whether
     * there is data or not, and until the next committee is there no transaction is taken. They do rest once committee after
     * committee has had too few members, as what they write down in each epoch is kept until the next view.
     */
    private boolean isChangingViews() {
        return (!assembled.get() && !assembly.isWaitingLong()) || (finalBlock.isEnding() && !finalBlock.hasPassed());
    }

    private Digest getViewId() {
        return view.context().getId();
    }

    /** Units of the new epoch are about to be made: they may be given data again */
    private void epochOpened(Integer e) {
        inSequence(() -> {
            if (!finalBlock.isEnding()) {
                ds.reset();
            }
        });
    }

    /**
     * The preblocks of this epoch follow. Told in their sequence, so that all of the epoch before has been processed,
     * also at a member which lags and opened this one while still in that one.
     */
    private void newEpoch(Integer e) {
        inSequence(() -> {
            this.epoch.set(e);
            if (e + 1 >= maxEpoch) {
                // The next epoch is the last if the committee after this one is chosen by then. The last block of a view is
                // made as its last epoch begins, so that one carries no transactions
                ds.lastEpoch();
            }
            log.trace("new epoch: {} preblocks: {} on: {}", e, preblocks.get(), params().member().getId());
            assembly.newEpoch();
            offerAgain();
            forgetPublished(e);
            // Epochs go on after the last one of the view, until the next committee takes over
            var last = e >= maxEpoch && assembled.get() && !finalBlock.isEnding();
            if (last) {
                finalBlock.lastEpochBegins();
                ds.wake();
                Producer.this.transitions.viewComplete();
            }
            transitions.newEpoch(e, last);
        });
    }

    /**
     * The transactions in units that the epoch ended without. No block will have them, and those who submitted them were
     * told they are published. The rest of what is in the units, {@link #offerAgain} sees to.
     */
    private void submitAgain(List<ByteString> lost) {
        inSequence(() -> {
            var transactions = lost.stream().map(data -> {
                try {
                    return UnitData.parseFrom(data).getTransactionsList();
                } catch (InvalidProtocolBufferException e) {
                    log.error("Error parsing own unit data on: {}", params().member().getId(), e);
                    return List.<Transaction>of();
                }
            }).flatMap(List::stream).toList();
            if (!transactions.isEmpty()) {
                log.info("Submitting: {} transactions again, which epoch: {} ended without on: {}", transactions.size(),
                         epoch, params().member().getId());
                ds.offerAgain(transactions);
            }
        });
    }

    private Parameters params() {
        return view.params();
    }

    private void processAssemblies(List<UnitData> aggregate) {
        var aggs = aggregate.stream().flatMap(e -> e.getAssembliesList().stream()).toList();
        log.trace("Consuming: {} assemblies from: {} units on: {}", aggs.size(), aggregate.size(),
                  params().member().getId());
        assembly.assemble(aggs);
    }

    private void processPendingValidations(HashedBlock block, PendingBlock p) {
        var pending = pendingValidations.get(block.hash);
        if (pending != null) {
            // Use batch verification for better performance with BLS signatures
            var validWitnesses = view.validateBatch(p.block, pending);
            p.witnesses.putAll(validWitnesses);
            if (p.witnesses.size() >= majority()) {
                publish(p);
                pendingValidations.remove(block.hash);
            }
        }
    }

    /**
     * Cut the transactions, in their order, into those of one block each. Every member has to cut at the same places, so
     * nothing but the transactions may decide.
     */
    static List<Executions> blocksOf(List<Transaction> transactions) {
        var blocks = new ArrayList<Executions>();
        var block = Executions.newBuilder();
        var size = 0;
        for (var t : transactions) {
            var added = CodedOutputStream.computeMessageSize(Executions.EXECUTIONS_FIELD_NUMBER, t);
            if (size + added > MAX_BLOCK_BYTES && block.getExecutionsCount() > 0) {
                blocks.add(block.build());
                block = Executions.newBuilder();
                size = 0;
            }
            block.addExecutions(t);
            size += added;
        }
        if (block.getExecutionsCount() > 0) {
            blocks.add(block.build());
        }
        return blocks;
    }

    private boolean isOfThisView(Transaction transaction) {
        return transaction.getView().equals(initialBlock.hash.toDigeste());
    }

    /**
     * Whether the transaction goes into a block: if it is of this view, and in no block yet. All members have to decide the
     * same, so nothing but the preblocks may count. A member that starts again in the view goes through all of them again.
     */
    private boolean isNew(Transaction transaction) {
        return isOfThisView(transaction) && ordered.add(CHOAM.hashOf(transaction, params().digestAlgorithm()));
    }

    private void processTransactions(boolean last, List<UnitData> aggregate) {
        var offered = aggregate.stream().flatMap(e -> e.getTransactionsList().stream()).toList();
        if (finalBlock.isEnding() && !offered.isEmpty()) {
            // The last block of the view has been made. Another after it would be for the same height
            log.warn("Dropped: {} transactions ordered after the end of view: {} on: {}", offered.size(), getViewId(),
                     params().member().getId());
            offered = List.of();
        }
        final var txns = offered.stream().filter(this::isNew).toList();
        if (txns.size() < offered.size()) {
            log.debug("Left out: {} transactions that are in a block already, or of another view than: {} on: {}",
                      offered.size() - txns.size(), getViewId(), params().member().getId());
        }

        if (txns.isEmpty()) {
            if (isReplaying()) {
                return;
            }
            pending.values()
                   .stream()
                   .filter(pb -> pb.published.get())
                   .max(Comparator.comparing(pb -> pb.block.height()))
                   .ifPresentOrElse(pb -> publish(pb, true), () -> view.publish(initialBlock, true));
            return;
        }
        log.trace("transactions: {} combined hash: {} height: {} on: {}", txns.size(),
                  txns.stream().map(t -> CHOAM.hashOf(t, params().digestAlgorithm())).reduce(Digest::xor).orElse(null),
                  previousBlock.get().height().add(1), params().member().getId());
        blocksOf(txns).forEach(executions -> produce(last, executions));
    }

    private void produce(boolean last, Executions executions) {
        final var lb = previousBlock.get();
        var next = new HashedBlock(params().digestAlgorithm(),
                                   view.produce(lb.height().add(1), lb.hash, executions, checkpoint.get()));
        previousBlock.set(next);

        final var p = sign(next);
        log.debug("Produced block: {} hash: {} height: {} prev: {} last: {} on: {}", next.block.getBodyCase(),
                  next.hash, next.height(), lb.hash, last, params().member().getId());
        processPendingValidations(next, p);
    }

    private void produceAssemble(ViewAssembly.Vue v) {
        final var vlb = previousBlock.get();
        var ass = Assemble.newBuilder()
                          .setView(View.newBuilder()
                                       .setDiadem(v.diadem().toDigeste())
                                       .setMajority(v.majority())
                                       .addAllCommittee(
                                       v.assembly().stream().sorted().map(Digest::toDigeste).toList()))
                          .build();
        final var assemble = new HashedBlock(params().digestAlgorithm(),
                                             view.produce(vlb.height().add(1), vlb.hash, ass, checkpoint.get()));
        previousBlock.set(assemble);
        final var p = sign(assemble);
        log.debug("View assembly: {} block: {} height: {} body: {} from: {} on: {}", nextViewId, assemble.hash,
                  assemble.height(), assemble.block.getBodyCase(), getViewId(), params().member().getId());
        processPendingValidations(assemble, p);
        transitions.assembled();
    }

    /** Add a block this member has made to those which need a majority, with its own signature if it may give that */
    private PendingBlock sign(HashedBlock block) {
        final var p = new PendingBlock(block, new HashMap<>(), new AtomicBoolean(), new AtomicBoolean(), epoch.get());
        addPendingBlock(block.hash, p);
        if (notes.maySign(block)) {
            var validation = view.generateValidation(block);
            p.witnesses.put(params().member(), validation);
            offer(validation);
        } else {
            log.error("Not signing: {} hash: {} height: {}: this member signed another block of view: {} before it restarted on: {}",
                      block.block.getBodyCase(), block.hash, block.height(), getViewId(), params().member().getId());
        }
        return p;
    }

    /**
     * Have this member's validations ordered which are still needed and have not been. The last units of an epoch may
     * never be ordered, and what they carried is lost.
     */
    private void offerAgain() {
        pending.values()
               .stream()
               .filter(p -> !p.published.get() && !p.ordered.get())
               .map(p -> p.witnesses.get(params().member()))
               .filter(Objects::nonNull)
               .forEach(this::offer);
    }

    /**
     * A view goes on for as long as there is no next committee, so what it is done with cannot stay. The last block
     * published stays, as it is published again while there is nothing else to do. So does what is from the last two
     * epochs, for which there may still be validations. Those of blocks this member does not make are kept as long.
     */
    private void forgetPublished(int current) {
        var latest = pending.values()
                            .stream()
                            .filter(p -> p.published.get())
                            .map(p -> p.block.height())
                            .max(Comparator.naturalOrder());
        latest.ifPresent(last -> List.copyOf(pending.values())
                                     .stream()
                                     .filter(p -> p.published.get() && p.epoch < current - 2
                                     && p.block.height().compareTo(last) < 0)
                                     .forEach(p -> pending.remove(p.block.hash)));
        formerOrphans.stream().filter(hash -> !orphans.contains(hash)).forEach(pendingValidations::remove);
        formerOrphans = orphans;
        orphans = new HashSet<>();
    }

    /** Have this member's validation ordered, unless it may have been already */
    private void offer(Validate validation) {
        synchronized (replay) {
            if (!replaying) {
                ds.offer(validation);
            }
        }
    }

    /**
     * This member has gone through all it knew of the view when it stopped. Its validations which had not been ordered
     * by then were lost with the process. They are among those of the blocks which still lack a majority.
     */
    private void replayed() {
        synchronized (replay) {
            if (!replaying) {
                return;
            }
            replaying = false;
            var lacking = pending.values().stream().filter(p -> !p.published.get()).toList();
            log.info("Resumed view: {} epoch: {} preblocks: {} last block: {} not certified: {} on: {}", getViewId(),
                     epoch, preblocks, previousBlock.get().height(), lacking.size(), params().member().getId());
        }
        offerAgain();
        assembly.offerAgain();
    }

    /** Of the seats of this committee. The group it was chosen from may be larger by now, and have more in a majority */
    private int majority() {
        return Committee.quorumOf(view.roster().size());
    }

    private boolean isReplaying() {
        synchronized (replay) {
            return replaying;
        }
    }

    private void publish(PendingBlock p) {
        this.publish(p, false);
    }

    private void publish(PendingBlock p, boolean beacon) {
        assert p.witnesses.size() >= majority() : "Attempt to publish non majority block";
        var publish = p.published.compareAndSet(false, true);
        if (!publish && !beacon) {
            log.trace("Already published: {} hash: {} height: {} witnesses: {} on: {}", p.block.block.getBodyCase(),
                      p.block.hash, p.block.height(), p.witnesses.values().size(), params().member().getId());
            return;
        }
        if (p.block.height().compareTo(restored) <= 0 && isReplaying()) {
            return; // was published before the restart
        }
        if (!beacon) {
            journal.sync(); // it has this member's signature, and can rest on votes that no one has been told of
        }
        log.trace("Publishing {}: {} hash: {} height: {} witnesses: {} on: {}", beacon ? "(beacon) " : "(pending)",
                  p.block.block.getBodyCase(), p.block.hash, p.block.height(), p.witnesses.values().size(),
                  params().member().getId());
        final var cb = CertifiedBlock.newBuilder()
                                     .setBlock(p.block.block)
                                     .addAllCertifications(
                                     p.witnesses.values().stream().map(Validate::getWitness).toList())
                                     .build();
        view.publish(new HashedCertifiedBlock(params().digestAlgorithm(), cb), beacon);
    }

    private void reconfigure() {
        final var slate = assembly.getSlate();
        assert slate != null && !slate.isEmpty() : slate == null ? "Slate is null" : "Slate is empty";
        assert Dag.validate(slate.size()) : "Reconfigure joins: %s is not BFT".formatted(slate.size());
        var reconfiguration = new HashedBlock(params().digestAlgorithm(),
                                              view.reconfigure(slate, nextViewId, previousBlock.get(),
                                                               checkpoint.get()));
        final var p = sign(reconfiguration);
        log.trace("Produced: {} hash: {} height: {} slate: {} on: {}", reconfiguration.block.getBodyCase(),
                  reconfiguration.hash, reconfiguration.height(), slate.keySet().stream().sorted().toList(),
                  params().member().getId());
        processPendingValidations(reconfiguration, p);

        log.trace("Draining on: {}", params().member().getId());
        ds.drain();
        final var dropped = ds.getRemainingTransactions();
        if (dropped != 0) {
            log.warn("Dropped txns: {} on: {}", dropped, params().member().getId());
        }
    }

    private void serial(List<ByteString> preblock, Boolean endsEpoch) {
        inSequence(() -> create(preblock, endsEpoch));
    }

    /** One after the other. Consensus can still tell something while this is closed: nobody waits for that any more */
    private void inSequence(Runnable action) {
        try {
            serialize.execute(Utils.wrapped(() -> {
                try {
                    action.run();
                } catch (ClosedLogException e) {
                    if (!stopped.get()) {
                        throw e;
                    }
                    // what was still queued finds the log of this view closed
                    log.trace("Closed: {} on: {}", getViewId(), params().member().getId());
                }
            }, log));
        } catch (RejectedExecutionException e) {
            log.trace("Closed: {} on: {}", getViewId(), params().member().getId());
        }
    }

    private PendingBlock validate(Validate v) {
        Digest hash = Digest.from(v.getHash());
        var p = pending.get(hash);
        if (p == null) {
            // DoS protection for orphan validations
            if (!FeatureFlags.QUEUE_EVICTION.isEnabled()) {
                // Legacy manual bounds checking
                if (pendingValidations.size() >= MAX_PENDING_VALIDATIONS) {
                    if (log.isDebugEnabled()) {
                        log.debug("Rejecting orphan validation - pending validations queue at limit: {} on: {}",
                                  MAX_PENDING_VALIDATIONS, params().member().getId());
                    }
                    return null;
                }
            }
            // EvictingPendingStore handles eviction automatically
            pendingValidations.computeIfAbsent(hash, _ -> new CopyOnWriteArrayList<>()).add(v);
            orphans.add(hash);
            return null;
        }
        return validate(v, p, hash);
    }

    private PendingBlock validate(Validate v, PendingBlock p, Digest hash) {
        var from = Digest.from(v.getWitness().getId());
        if (!view.validate(p.block, v)) {
            log.trace("Invalid validate from: {} for: {} hash: {} on: {}", from, p.block.block.getBodyCase(), hash,
                      params().member().getId());
            return null;
        }
        p.witnesses.put(view.context().getMember(from), v);
        if (from.equals(params().member().getId())) {
            p.ordered.set(true);
        }
        return p;
    }

    /**
     * @param ordered whether this member's own validation has been ordered
     * @param epoch   in which this member made the block
     */
    record PendingBlock(HashedBlock block, Map<Member, Validate> witnesses, AtomicBoolean published,
                        AtomicBoolean ordered, int epoch) {
    }

    /**
     * Add a pending block with DoS protection
     * <p>
     * With queue eviction enabled: EvictingPendingStore automatically evicts oldest entries.
     * Legacy mode: Manual bounds checking to prevent unbounded growth.
     *
     * @return true if block was added, false if rejected due to queue size limit (legacy mode only)
     */
    private boolean addPendingBlock(Digest hash, PendingBlock block) {
        if (FeatureFlags.QUEUE_EVICTION.isEnabled()) {
            // EvictingPendingStore handles eviction automatically
            pending.put(hash, block);
            return true;
        } else {
            // Legacy manual bounds checking
            if (pending.size() >= MAX_PENDING_BLOCKS) {
                if (log.isDebugEnabled()) {
                    log.debug("Rejecting pending block - queue at limit: {} on: {}", MAX_PENDING_BLOCKS,
                              params().member().getId());
                }
                return false;
            }
            pending.put(hash, block);
            return true;
        }
    }

    /** Leaf action Driven coupling for the Earner FSM */
    private class DriveIn implements Driven {

        @Override
        public void assemble() {
            log.debug("Starting view diadem consensus for: {} on: {}", nextViewId, params().member().getId());
            // First, as the preblocks from before a restart come at once
            assembly.start();
            startProduction();
        }

        @Override
        public void checkpoint() {
            // Execute synchronously - FSM context preserved (no virtual thread)
            log.info("Generating checkpoint block on: {}", params().member().getId());
            var ckpt = firstCheckpoint();
            if (ckpt == null) {
                log.error("Cannot generate checkpoint block on: {}", params().member().getId());
                transitions.failed();
                return;
            }
            var next = new HashedBlock(params().digestAlgorithm(), ckpt);
            previousBlock.set(next);
            checkpoint.set(next);
            final var p = sign(next);
            assert next.block != null;
            log.info("Produced: {} hash: {} height: {} for: {} on: {}", next.block.getBodyCase(), next.hash,
                     next.height(), getViewId(), params().member().getId());
            processPendingValidations(next, p);
            transitions.checkpointed();
        }

        /**
         * The checkpoint the view begins with, null if it cannot be made. A checkpoint made now is of the state this
         * member has now, so the block itself comes first if this member has it, and then the one it made before.
         */
        private Block firstCheckpoint() {
            var stored = firstCheckpoint.get();
            if (stored != null) {
                return stored.block;
            }
            var made = view.checkpoint();
            stored = firstCheckpoint.get(); // the state may have gone on meanwhile, and then the block is there
            if (stored != null) {
                return stored.block;
            }
            if (notes.checkpoint() != null) {
                return notes.checkpoint();
            }
            if (made != null) {
                notes.checkpointed(made);
            }
            return made;
        }

        @Override
        public void complete() {
            // members which lag still need this consensus: it stops when the committee is retired, see stop()
        }

        @Override
        public void fail() {
            // What fails in a producer that is stopped is of no concern to the member: its committee has been retired
            if (close()) {
                view.onFailure();
            }
        }

        @Override
        public void reconfigure() {
            Producer.this.reconfigure();
        }

        @Override
        public void startProduction() {
            log.debug("Starting production for: {} on: {}", getViewId(), params().member().getId());
            try {
                consensusOracle.start(params().producer().gossipDuration());  // Starts both ethereal and gossip
            } catch (RuntimeException e) {
                if (stopped.get()) {
                    log.info("Stopped while starting consensus of: {} on: {}", getViewId(), params().member().getId());
                    return;
                }
                log.error("Cannot start consensus of: {} on: {}", getViewId(), params().member().getId(), e);
                transitions.failed();
                return;
            }
            // What came before the restart is now in the queue, and this is behind it
            inSequence(Producer.this::replayed);
        }
    }
}
