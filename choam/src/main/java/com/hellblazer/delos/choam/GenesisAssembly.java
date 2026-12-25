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
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.fsm.Genesis;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock.NullBlock;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.proto.PubKey;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.ethereal.Dag;
import com.hellblazer.delos.ethereal.DataSource;
import com.hellblazer.delos.ethereal.Ethereal;
import com.hellblazer.delos.ethereal.Processor;
import com.hellblazer.delos.ethereal.memberships.ChRbcGossip;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.Member;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.PublicKey;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static com.hellblazer.delos.cryptography.QualifiedBase64.publicKey;
import static com.hellblazer.delos.cryptography.QualifiedBase64.signature;

/**
 * Construction of the genesis block
 *
 * @author hal.hildebrand
 */
public class GenesisAssembly implements Genesis {
    private static final Logger                        log                = LoggerFactory.getLogger(
    GenesisAssembly.class);
    private final        Ethereal                      controller;
    private final        HaltWatch                     haltWatch;
    private final        AtomicInteger                 epoch              = new AtomicInteger(); // newest opened
    private final        ChRbcGossip                   coordinator;
    private final        SignedViewMember              genesisMember;
    private final        Map<Digest, Member>           nextAssembly;
    private final        AtomicBoolean                 published          = new AtomicBoolean();
    private final        Map<Digest, Join>             slate              = new ConcurrentHashMap<>();
    private final        AtomicBoolean                 started            = new AtomicBoolean();
    private final        Transitions                   transitions;
    private final        ViewContext                   view;
    private final        Map<Member, Validate>         witnesses          = new ConcurrentHashMap<>();
    private final        BlockingDeque<Bootstrapping_> ds;
    private final        Set<Validate>                 pendingValidations = new LinkedHashSet<>(); // each offers its own again
    private final        Set<Digest>                   absent             = ConcurrentHashMap.newKeySet();
    private final        ScheduledExecutorService      scheduler;
    private volatile     HashedBlock                   reconfiguration;
    private final        AtomicReference<Vote>         vote               = new AtomicReference<>(Vote.OPEN);
    private volatile     Consumer<Digest>              present            = _ -> {
    };
    private volatile     boolean                       ordering; // once the consensus has started

    public GenesisAssembly(ViewContext vc, CommonCommunications<Terminal, ?> comms, SignedViewMember genesisMember,
                           String label, ScheduledExecutorService scheduler) {
        view = vc;
        this.scheduler = scheduler;
        ds = new LinkedBlockingDeque<>(1024);
        Digest hash = view.context().getId();
        nextAssembly = ((Set<Member>) ((Context<? super Member>) view.pendingViews().last().context()).bftSubset(
        hash)).stream().collect(Collectors.toMap(Member::getId, m -> m));
        if (!Dag.validate(nextAssembly.size())) {
            throw new IllegalStateException("Invalid BFT cardinality: " + nextAssembly.size());
        }
        this.genesisMember = genesisMember;

        // Create a new context for reconfiguration
        // Of these founders only: one that left this one for another with others would seem to contradict itself
        final Digest reconPrefixed = nextAssembly.keySet()
                                                 .stream()
                                                 .reduce(view.context().getId().prefix("Genesis Assembly"), Digest::xor);
        var reContext = new StaticContext<>(reconPrefixed, view.context().getProbabilityByzantine(), 3,
                                            view.context().getAllMembers(), view.context().getEpsilon(),
                                            view.context().size());

        final Fsm<Genesis, Transitions> fsm = Fsm.construct(this, Transitions.class, BrickLayer.INITIAL, true);
        this.transitions = fsm.getTransitions();

        fsm.setName("Genesis%s on: %s".formatted(view.context().getId(), params().member().getId()));

        Config.Builder config = params().producer().ethereal().clone();
        // In genesis, use each member's own identity key signer, not the shared producer signer
        config.setSigner((Signer) params().member());

        // Canonical assignment of members -> pid for Ethereal
        Short pid = view.roster().get(params().member().getId());
        if (pid == null) {
            config.setPid((short) 0).setnProc((short) 1);
        } else {
            config.setPid(pid).setnProc((short) view.roster().size());
        }
        config.setEpochLength(33).setNumberOfEpochs(-1);
        config.setLabel("Genesis Assembly" + view.context().getId() + " on: " + params().member().getId());
        // Create Member identity key verifiers array indexed by PID for genesis phase
        // Members sign with identity keys in genesis; verify with the same keys
        var genesisVerifiers = new com.hellblazer.delos.cryptography.Verifier[view.roster().size()];
        nextAssembly.values().forEach(member -> {
            var memberPid = view.roster().get(member.getId());
            if (memberPid != null && memberPid >= 0 && memberPid < genesisVerifiers.length) {
                genesisVerifiers[memberPid] = member;
            }
        });
        final var etherealConfig = config.build();
        controller = new Ethereal(etherealConfig, params().producer().maxBatchByteSize(), dataSource(),
                                  transitions::process, e -> {
            epoch.set(e);
            transitions.nextEpoch(e);
        }, label, genesisVerifiers);
        haltWatch = HaltWatch.of(controller, label);
        coordinator = new ChRbcGossip(reContext.getId(), params().member(), nextAssembly.values(),
                                      new Gate(controller.processor()), params().communications(),
                                      params().metrics() == null ? null : params().metrics().getGensisMetrics(),
                                      scheduler, etherealConfig);
        absent.addAll(nextAssembly.keySet());
        absent.remove(params().member().getId());
        coordinator.whenHeard(this::heard);
        log.debug("Genesis Assembly: {} recontext: {} next assembly: {} on: {}", view.context().getId(),
                  reContext.getId(), nextAssembly.keySet(), params().member().getId());
    }

    @Override
    public void certify() {
        if (slate.size() != nextAssembly.size()) {
            log.info("Not certifying genesis for: {} slate incomplete: {} on: {}", view.context().getId(),
                     slate.keySet().stream().sorted().toList(), params().member().getId());
            return;
        }
        if (!vote.compareAndSet(Vote.BEGUN, Vote.CERTIFIED)) {
            return;
        }
        reconfiguration = new HashedBlock(params().digestAlgorithm(), view.genesis(slate, view.context().getId(),
                                                                                   new NullBlock(
                                                                                   params().digestAlgorithm())));
        var validate = view.generateValidation(reconfiguration);
        log.info("Certifying genesis: {} transactions: {} for: {} slate: {} on: {}", reconfiguration.hash,
                 reconfiguration.block.getGenesis().getInitializeCount(), view.context().getId(),
                 slate.keySet().stream().sorted().toList(), params().member().getId());
        ds.add(Bootstrapping_.newBuilder().addValidations(validate).build());
        witnesses.put(params().member(), validate);
        pendingValidations.forEach(this::certifies);
    }

    @Override
    public void certify(List<ByteString> preblock, boolean last) {
        preblock.stream()
                .map(bs -> {
                    try {
                        return Bootstrapping_.parseFrom(bs);
                    } catch (InvalidProtocolBufferException e) {
                        log.trace("Unable to parse preblock: {} on: {}", bs, params().member().getId(), e);
                        return null;
                    }
                })
                .filter(Objects::nonNull)
                .flatMap(bs -> bs.getValidationsList().stream())
                .filter(v -> !v.equals(Validate.getDefaultInstance()))
                .forEach(this::certifies);
    }

    @Override
    public void gather() {
        log.info("Gathering next assembly on: {}", params().member().getId());
        var join = Join.newBuilder().setMember(genesisMember).setKerl(params().kerl().get()).build();
        slate.put(params().member().getId(), join);

        ds.add(Bootstrapping_.newBuilder().addJoins(join).build());
        coordinator.start(params().producer().gossipDuration());
        if (absent.isEmpty()) {
            order();
        }
    }

    /**
     * What this member has to say may have been in a unit that the epoch before ended without. No genesis is made without
     * it, so it says it again until there is one
     */
    @Override
    public void offerAgain() {
        if (published.get()) {
            return;
        }
        var again = Bootstrapping_.newBuilder();
        var join = slate.get(params().member().getId());
        if (join != null) {
            again.addJoins(join);
        }
        var validation = witnesses.get(params().member());
        if (validation != null) {
            again.addValidations(validation);
        }
        if (!ds.offer(again.build())) {
            log.warn("No room to offer the join again for: {} on: {}", view.context().getId(),
                     params().member().getId());
        }
    }

    @Override
    public void gather(List<ByteString> preblock, boolean last) {
        preblock.stream().map(bs -> {
            try {
                return Bootstrapping_.parseFrom(bs);
            } catch (InvalidProtocolBufferException e) {
                log.trace("error parsing join: {} on: {}", bs, params().member().getId(), e);
                return null;
            }
        }).filter(Objects::nonNull).forEach(bs -> {
            bs.getJoinsList()
              .stream()
              .filter(j -> !Join.getDefaultInstance().equals(j))
              .forEach(j -> view.wellFormed("join", () -> {
                  log.info("Gathering: {} on: {}", Digest.from(j.getMember().getVm().getId()),
                           params().member().getId());
                  join(j);
                  return j;
              }));
            pendingValidations.addAll(bs.getValidationsList());
        });
        if (slate.size() == nextAssembly.size()) {
            transitions.gathered();
        }
    }

    @Override
    public void publish() {
        if (reconfiguration == null) {
            log.trace("Cannot publish genesis, reconfiguration is NULL on: {}", params().member().getId());
            return;
        }
        if (witnesses.size() < nextAssembly.size()) {
            log.trace("Cannot publish genesis: {} with: {} witnesses on: {}", reconfiguration.hash, witnesses.size(),
                      params().member().getId());
            return;
        }
        if (reconfiguration.block.getGenesis().getInitialView().getJoinsCount() < nextAssembly.size()) {
            log.trace("Cannot publish genesis: {} with: {} joins on: {}", reconfiguration.hash,
                      reconfiguration.block.getGenesis().getInitialView().getJoinsCount(), params().member().getId());
            return;
        }
        if (!published.compareAndSet(false, true)) {
            log.trace("already published genesis: {} with {} witnesses {} joins on: {}", reconfiguration.hash,
                      witnesses.size(), reconfiguration.block.getGenesis().getInitialView().getJoinsCount(),
                      params().member().getId());
            return;
        }
        var b = CertifiedBlock.newBuilder().setBlock(reconfiguration.block);
        witnesses.entrySet()
                 .stream()
                 .sorted(Comparator.comparing(e -> e.getKey().getId()))
                 .map(Map.Entry::getValue)
                 .forEach(v -> b.addCertifications(v.getWitness()));
        view.publish(new HashedCertifiedBlock(params().digestAlgorithm(), b.build()), false);
        controller.completeIt(epoch.get());
        log.info("Genesis block: {} published with {} witnesses for: {} on: {}", reconfiguration.hash, witnesses.size(),
                 view.context().getId(), params().member().getId());
    }

    /**
     * Give this genesis up for one with other founders. No founder can certify it without the join of every other, and a
     * member sends its join once it has begun the consensus. Before, it is free to go, and no genesis comes of this.
     * After, the others may have certified it and then form no other, so it stays, unless one of them has gone. Once it
     * has certified this one itself, it can never certify another: there could be two.
     *
     * @param without whether another founder has gone or given it up
     * @return whether this member has given it up
     */
    public boolean giveUp(boolean without) {
        return vote.compareAndSet(Vote.OPEN, Vote.GIVEN_UP)
        || without && vote.compareAndSet(Vote.BEGUN, Vote.GIVEN_UP) || vote.get() == Vote.GIVEN_UP;
    }

    /**
     * Hear which founders form this genesis without taking part in it. {@link #stop} ends it, {@link #start} takes part
     *
     * @param action is told of each founder that is heard, every time
     */
    public void listen(Consumer<Digest> action) {
        present = action;
        coordinator.listen();
    }

    /** Whether this member has begun the consensus on the genesis, and has gone no further */
    public boolean hasBegun() {
        return vote.get() == Vote.BEGUN;
    }

    /** Whether this member has certified the genesis */
    public boolean hasCertified() {
        return vote.get() == Vote.CERTIFIED;
    }

    private enum Vote {
        OPEN, BEGUN, CERTIFIED, GIVEN_UP
    }

    /** The epoch this member's consensus did not get past, if it has halted */
    public OptionalInt halted() {
        return haltWatch.halted();
    }

    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        transitions.fsm().enterStartState();
    }

    public void stop() {
        if (!started.compareAndSet(true, false)) {
            coordinator.stopListening();
            return;
        }
        log.trace("Stopping genesis assembly: {} on: {}", view.context().getId(), params().member().getId());
        coordinator.stop();
        controller.stop();
    }

    private void heard(Digest founder) {
        if (absent.remove(founder)) {
            log.info("Founder: {} is here, awaiting: {} for: {} on: {}", founder, absent, view.context().getId(),
                     params().member().getId());
        }
        if (!ordering && absent.isEmpty()) {
            order();
        }
        present.accept(founder);
    }

    /**
     * Start the consensus. The genesis takes the join of every founder, and a member can only take up a consensus that is
     * in its first epochs. So this waits until every founder has been heard from, or until one of them has started it.
     */
    private void order() {
        if (!started.get() || !vote.compareAndSet(Vote.OPEN, Vote.BEGUN)) {
            return;
        }
        log.info("Ordering the genesis: {} on: {}", view.context().getId(), params().member().getId());
        controller.start();
        ordering = true;
        if (!started.get()) {
            controller.stop(); // stopped meanwhile, when there was nothing to stop
        }
    }

    private void certifies(Validate v) {
        view.wellFormed("validation", () -> {
            certify(v);
            return v;
        });
    }

    private void certify(Validate v) {
        if (reconfiguration == null) {
            pendingValidations.add(v);
            return;
        }
        log.trace("Validating reconfiguration block: {} height: {} on: {}", reconfiguration.hash,
                  reconfiguration.height(), params().member().getId());
        if (!view.validate(reconfiguration, v)) {
            log.warn("Founder: {} certifies another genesis than: {}, or its signature is wrong. No genesis is published "
                     + "until every founder makes the same one: compare the genesis data and the build of each, for: {} on: {}",
                     Digest.from(v.getWitness().getId()), reconfiguration.hash, view.context().getId(),
                     params().member().getId());
            return;
        }
        var member = view.context().getMember(Digest.from(v.getWitness().getId()));
        if (member != null) {
            witnesses.putIfAbsent(member, v);
            publish();
        }
    }

    private DataSource dataSource() {
        return () -> {
            if (!started.get()) {
                return ByteString.EMPTY;
            }
            try {
                var data = ds.poll(100, TimeUnit.MILLISECONDS);
                var drain = new ArrayList<Bootstrapping_>();
                if (data != null) {
                    drain.add(data);
                    ds.drainTo(drain);
                }
                var builder = Bootstrapping_.newBuilder();
                drain.forEach(b -> {
                    builder.addAllValidations(b.getValidationsList()).addAllJoins(b.getJoinsList());
                });
                return builder.build().toByteString();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        };
    }

    private void join(Join join) {
        final var svm = join.getMember();
        final var mid = Digest.from(svm.getVm().getId());
        final var m = nextAssembly.get(mid);
        if (m == null) {
            log.warn("Invalid view member: {} on: {}", ViewContext.print(svm, params().digestAlgorithm()),
                     params().member().getId());
            return;
        }
        if (m.equals(params().member())) {
            return; // Don't process ourselves
        }
        final var viewId = Digest.from(svm.getVm().getView());
        if (!viewId.equals(params().genesisViewId())) {
            log.warn("Invalid view id for member: {} on: {}", ViewContext.print(svm, params().digestAlgorithm()),
                     params().member().getId());
            return;
        }

        if (!m.verify(signature(svm.getSignature()), svm.getVm().toByteString())) {
            log.warn("Could not verify view member: {} on: {}", ViewContext.print(svm, params().digestAlgorithm()),
                     params().member().getId());
            return;
        }

        PubKey encoded = svm.getVm().getConsensusKey();

        if (!m.verify(signature(svm.getVm().getSignature()), encoded.toByteString())) {
            log.warn("Could not verify consensus key from view member: {} on: {}",
                     ViewContext.print(svm, params().digestAlgorithm()), params().member().getId());
            return;
        }

        PublicKey consensusKey = publicKey(encoded);
        if (consensusKey == null) {
            log.warn("Could not deserialize consensus key from view member: {} on: {}",
                     ViewContext.print(svm, params().digestAlgorithm()), params().member().getId());
            return;
        }
        if (slate.putIfAbsent(m.getId(), join) == null) {
            if (log.isTraceEnabled()) {
                log.trace("Add view member: {} to slate on: {}", ViewContext.print(svm, params().digestAlgorithm()),
                          params().member().getId());
            }
        }
    }

    private Parameters params() {
        return view.params();
    }

    /** Says and takes nothing until the consensus has started here. That another has started it starts it here */
    private class Gate implements Processor {
        private final Processor consensus;

        private Gate(Processor consensus) {
            this.consensus = consensus;
        }

        @Override
        public Gossip gossip(Digest context) {
            return ordering ? consensus.gossip(context) : Gossip.getDefaultInstance();
        }

        @Override
        public Update gossip(Gossip gossip) {
            return isOpen(gossip.getHavesCount()) ? consensus.gossip(gossip) : Update.getDefaultInstance();
        }

        @Override
        public Update update(Update update) {
            return isOpen(update.getMissingsCount()) ? consensus.update(update) : Update.getDefaultInstance();
        }

        @Override
        public void updateFrom(Update update) {
            if (isOpen(update.getMissingsCount())) {
                consensus.updateFrom(update);
            }
        }

        private boolean isOpen(int epochs) {
            if (!ordering && epochs > 0) {
                order();
            }
            return ordering;
        }
    }
}
