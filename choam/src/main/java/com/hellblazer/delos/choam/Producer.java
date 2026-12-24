/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam;

import com.chiralbehaviors.tron.Fsm;
import com.google.protobuf.ByteString;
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
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.ethereal.ConsensusLog;
import com.hellblazer.delos.ethereal.Config.Builder;
import com.hellblazer.delos.ethereal.Dag;
import com.hellblazer.delos.ethereal.Ethereal;
import com.hellblazer.delos.ethereal.memberships.ChRbcGossip;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * An "Earner"
 *
 * @author hal.hildebrand
 */
public class Producer {

    private static final Logger                       log                = LoggerFactory.getLogger(Producer.class);
    private static final int                          MAX_PENDING_BLOCKS = 10000;  // Max pending block entries (legacy)
    private static final int                          MAX_PENDING_VALIDATIONS = 100000;  // Max orphan validations (legacy)
    private final        AtomicReference<HashedBlock> checkpoint         = new AtomicReference<>();
    private final        com.hellblazer.delos.choam.consensus.ConsensusOracle consensusOracle;
    private final        HaltWatch                    haltWatch;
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
    private final        HashedCertifiedBlock         firstCheckpoint; // null if this member has yet to make it
    private final        ULong                        restored; // the last block this member had when it began
    private final        Object                       replay             = new Object();
    private              boolean                      replaying; // guarded by replay

    public Producer(Digest nextViewId, ViewContext view, HashedCertifiedBlock lastBlock,
                    HashedCertifiedBlock checkpoint, String label, ScheduledExecutorService scheduler,
                    Predicate<Transaction> valid) {
        this(nextViewId, view, lastBlock, checkpoint, label, scheduler, valid, ConsensusLog.NONE, null,
             lastBlock.height());
    }

    /**
     * @param lastBlock       - the block that began the view
     * @param checkpoint      - the last checkpoint before that
     * @param journal         - of what this member has done in the view. If it has entries, the producer first goes
     *                        through the whole of the view again, up to where the member stopped
     * @param firstCheckpoint - the checkpoint the view began with, if this member has it already, else null
     * @param restored        - the height of the last block this member has
     */
    Producer(Digest nextViewId, ViewContext view, HashedCertifiedBlock lastBlock, HashedCertifiedBlock checkpoint,
             String label, ScheduledExecutorService scheduler, Predicate<Transaction> valid, ConsensusLog journal,
             HashedCertifiedBlock firstCheckpoint, ULong restored) {
        assert view != null;
        this.journal = journal;
        this.firstCheckpoint = firstCheckpoint;
        this.restored = restored;
        this.replaying = !journal.entries().isEmpty();
        this.view = view;
        this.previousBlock.set(lastBlock);
        this.checkpoint.set(checkpoint);
        this.nextViewId = nextViewId;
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
                              producerParams.batchInterval(), producerParams.maxBatchCount());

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
        serialize = Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());
        config.setLabel("Producer" + getViewId() + " on: " + params().member().getId());
        // Use the consensus key signer for Producer phase
        config.setSigner(view.getSigner());
        var producerMetrics = params().metrics() == null ? null : params().metrics().getProducerMetrics();

        // Create concrete Ethereal and ChRbcGossip, then wrap with ConsensusOracle adapter
        final var etherealConfig = config.build();
        var ethereal = new Ethereal(etherealConfig, params().producer().maxBatchByteSize() + (8 * 1024), ds, this::serial,
                                    this::epochOpened, label, view.verifiersByPid(), data -> vouches(data, valid),
                                    journal);
        ethereal.whenEpochBegins(this::newEpoch);
        this.finalBlock = FinalBlock.of(ethereal);
        this.haltWatch = HaltWatch.of(ethereal, label);
        var gossip = new ChRbcGossip(view.context().getId(), params().member(), view.membership(),
                                     ethereal.processor(), params().communications(), producerMetrics, scheduler,
                                     etherealConfig);
        this.consensusOracle = new com.hellblazer.delos.choam.consensus.EtherealConsensusOracle(ethereal, gossip);

        log.debug("Roster for: {} is: {} on: {}", getViewId(), view.roster(), params().member().getId());

        var onConsensus = new CompletableFuture<ViewAssembly.Vue>();
        onConsensus.whenComplete((v, throwable) -> {
            if (throwable == null) {
                produceAssemble(v);
            } else {
                log.warn("Error in view consensus on: {}", params.member().getId(), throwable);
            }
        });
        assembly = new ViewAssembly(nextViewId, view, Producer.this::addAssembly, onConsensus,
                                    new AssemblyNotes(journal)) {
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
    }

    /**
     * The epoch this member's consensus reported that it does not get past, if it has. This producer then refuses new
     * transactions. The next view's producer, with a consensus of its own, takes them again
     */
    public OptionalInt halted() {
        return haltWatch.halted();
    }

    public void join(SignedViewMember viewMember) {
        assembly.joined(viewMember);
    }

    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        try {
            Thread.ofVirtual().start(Utils.wrapped(() -> {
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
        // the final block of the view has already cleared "started", which only closes the producer to transactions
        started.set(false);
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        log.trace("Closing producer for: {} on: {}", getViewId(), params().member().getId());
        serialize.shutdown();
        consensusOracle.stop();  // Stops both ethereal and gossip
        journal.close();
        ds.close();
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
                 .map(this::validate)
                 .filter(Objects::nonNull)
                 .filter(p -> !p.published.get())
                 .filter(p -> p.witnesses.size() >= params().majority())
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
        if (last) {
            started.set(false);
            transitions.lastBlock();
        }
    }

    private Digest getViewId() {
        return view.context().getId();
    }

    /** Units of the new epoch are about to be made: they may be given data again */
    private void epochOpened(Integer e) {
        serialize.execute(Utils.wrapped(() -> {
            if (!finalBlock.isEnding()) {
                ds.reset();
            }
        }, log));
    }

    /**
     * The preblocks of this epoch follow. Told in their sequence, so that all of the epoch before has been processed,
     * also at a member which lags and opened this one while still in that one.
     */
    private void newEpoch(Integer e) {
        serialize.execute(Utils.wrapped(() -> {
            this.epoch.set(e);
            log.trace("new epoch: {} preblocks: {} on: {}", e, preblocks.get(), params().member().getId());
            assembly.newEpoch();
            var last = e >= maxEpoch && assembled.get();
            if (last) {
                finalBlock.lastEpochBegins();
                Producer.this.transitions.viewComplete();
            }
            transitions.newEpoch(e, last);
        }, log));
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
            if (p.witnesses.size() >= params().majority()) {
                publish(p);
                pendingValidations.remove(block.hash);
            }
        }
    }

    private void processTransactions(boolean last, List<UnitData> aggregate) {
        HashedBlock lb = previousBlock.get();
        final var txns = aggregate.stream().flatMap(e -> e.getTransactionsList().stream()).toList();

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
                  lb.height().add(1), params().member().getId());
        var builder = Executions.newBuilder();
        txns.forEach(builder::addExecutions);

        var next = new HashedBlock(params().digestAlgorithm(),
                                   view.produce(lb.height().add(1), lb.hash, builder.build(), checkpoint.get()));
        previousBlock.set(next);

        final var validation = view.generateValidation(next);
        offer(validation);
        final var p = new PendingBlock(next, new HashMap<>(), new AtomicBoolean());
        addPendingBlock(next.hash, p);
        p.witnesses.put(params().member(), validation);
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
                                       v.assembly().keySet().stream().sorted().map(Digest::toDigeste).toList()))
                          .build();
        final var assemble = new HashedBlock(params().digestAlgorithm(),
                                             view.produce(vlb.height().add(1), vlb.hash, ass, checkpoint.get()));
        previousBlock.set(assemble);
        final var validation = view.generateValidation(assemble);
        final var p = new PendingBlock(assemble, new HashMap<>(), new AtomicBoolean());
        addPendingBlock(assemble.hash, p);
        p.witnesses.put(params().member(), validation);
        offer(validation);
        log.debug("View assembly: {} block: {} height: {} body: {} from: {} on: {}", nextViewId, assemble.hash,
                  assemble.height(), assemble.block.getBodyCase(), getViewId(), params().member().getId());
        transitions.assembled();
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
            lacking.stream().map(p -> p.witnesses.get(params().member())).filter(Objects::nonNull).forEach(ds::offer);
        }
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
        assert p.witnesses.size() >= params().majority() : "Attempt to publish non majority block";
        var publish = p.published.compareAndSet(false, true);
        if (!publish && !beacon) {
            log.trace("Already published: {} hash: {} height: {} witnesses: {} on: {}", p.block.block.getBodyCase(),
                      p.block.hash, p.block.height(), p.witnesses.values().size(), params().member().getId());
            return;
        }
        if (p.block.height().compareTo(restored) <= 0 && isReplaying()) {
            return; // was published before the restart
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
        var validation = view.generateValidation(reconfiguration);
        final var p = new PendingBlock(reconfiguration, new HashMap<>(), new AtomicBoolean());
        addPendingBlock(reconfiguration.hash, p);
        p.witnesses.put(params().member(), validation);
        offer(validation);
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
        try {
            serialize.execute(Utils.wrapped(() -> create(preblock, endsEpoch), log));
        } catch (Throwable e) {
            if (!(e instanceof RejectedExecutionException ree)) {
                log.error("cannot serialize preblock processing: {} on: {}", preblock, params().member().getId(), e);
            }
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
        return p;
    }

    record PendingBlock(HashedBlock block, Map<Member, Validate> witnesses, AtomicBoolean published) {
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
            // The state has gone on since, if this member has the block already
            Block ckpt = firstCheckpoint != null ? firstCheckpoint.block : view.checkpoint();
            if (ckpt == null) {
                log.error("Cannot generate checkpoint block on: {}", params().member().getId());
                transitions.failed();
                return;
            }
            var next = new HashedBlock(params().digestAlgorithm(), ckpt);
            previousBlock.set(next);
            checkpoint.set(next);
            var validation = view.generateValidation(next);
            offer(validation);
            final var p = new PendingBlock(next, new HashMap<>(), new AtomicBoolean());
            addPendingBlock(next.hash, p);
            p.witnesses.put(params().member(), validation);
            assert next.block != null;
            log.info("Produced: {} hash: {} height: {} for: {} on: {}", next.block.getBodyCase(), next.hash,
                     next.height(), getViewId(), params().member().getId());
            processPendingValidations(next, p);
            transitions.checkpointed();
        }

        @Override
        public void complete() {
            // members which lag still need this consensus: it stops when the committee is retired, see stop()
        }

        @Override
        public void fail() {
            stop();
            view.onFailure();
        }

        @Override
        public void reconfigure() {
            Thread.ofVirtual().start(Utils.wrapped(Producer.this::reconfigure, log));
        }

        @Override
        public void startProduction() {
            log.debug("Starting production for: {} on: {}", getViewId(), params().member().getId());
            consensusOracle.start(params().producer().gossipDuration());  // Starts both ethereal and gossip
            // What came before the restart is now in the queue, and this is behind it
            serialize.execute(Utils.wrapped(Producer.this::replayed, log));
        }
    }
}
