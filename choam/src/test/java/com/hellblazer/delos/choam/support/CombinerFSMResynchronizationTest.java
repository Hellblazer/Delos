/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.chiralbehaviors.tron.Fsm;
import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.fsm.Combine;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Checkpoint;
import com.hellblazer.delos.choam.proto.Genesis;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DelegatedContext;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.RoundScheduler;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import static org.mockito.Mockito.*;

/**
 * What RECOVERING does once bootstraps have been abandoned
 */
public class CombinerFSMResynchronizationTest {

    private static final int ROUNDS   = 3;
    private static final int ATTEMPTS = 3;

    private final RoundScheduler scheduler = new RoundScheduler("test", 1);
    private final CHOAM          choam     = mock(CHOAM.class, RETURNS_DEEP_STUBS);
    private final HashedCertifiedBlock genesis = new HashedCertifiedBlock(DigestAlgorithm.DEFAULT,
                                                                          CertifiedBlock.newBuilder()
                                                                                        .setBlock(
                                                                                        Block.newBuilder()
                                                                                             .setGenesis(
                                                                                             Genesis.getDefaultInstance()))
                                                                                        .build());
    private       boolean             atStart;
    private       boolean             farAhead;
    private       Combine.Transitions transitions;

    @BeforeEach
    public void setUp() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var members = IntStream.range(0, 5)
                               .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(
                               stereotomy.newIdentifier()))
                               .toList();
        Context<Member> context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2,
                                                            new ArrayList<Member>(members.subList(1, 5)), 3);
        var params = Parameters.newBuilder()
                               .setGenesisViewId(DigestAlgorithm.DEFAULT.getOrigin().prefix("genesis"))
                               .setMaxSyncAttempts(ATTEMPTS)
                               .setSynchronizationCycles(ROUNDS)
                               .build(RuntimeParameters.newBuilder()
                                                       .setContext(context)
                                                       .setMember(members.getFirst())
                                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .build());
        when(choam.params()).thenReturn(params);
        when(choam.context()).thenReturn(new DelegatedContext<>(context));
        when(choam.roundScheduler()).thenReturn(scheduler);
        when(choam.controlState().isStarted()).thenReturn(true);
        when(choam.blockChainState().pollPending()).thenReturn(null);
        when(choam.blockChainState().getHead().height()).thenReturn(null);
        when(choam.committeeState().getCommittee()).thenReturn(null);
        when(choam.getPendingViews()).thenReturn(
        ImmutablePendingViews.EMPTY.add(DigestAlgorithm.DEFAULT.getOrigin(), context));
        when(choam.blockChainState().getPendingSize()).thenReturn(context.majority());
        when(choam.committeeState().compareAndSetCommittee(any(), any())).thenReturn(true);
        var fsm = Fsm.construct(new CombinerFSM(choam, LoggerFactory.getLogger(getClass())), Combine.Transitions.class,
                                Combine.Mercantile.INITIAL, true);
        transitions = fsm.getTransitions();
    }

    /** The group may make no more blocks for a long time */
    @Test
    public void triesAgainAfterAnAbandonedBootstrap() {
        start(1, null, 4, false);
        tickPastTheDeadline();

        verify(choam).cancelSynchronization(); // the timer fired
        verify(choam).transitionsBootstrap(any());
    }

    @Test
    public void waitsWhenThereIsNoChain() {
        start(0, null, 4, false);
        tickPastTheDeadline();
        tickPastTheDeadline();

        verify(choam, times(2)).askForChain();
        verify(choam, never()).transitionsBootstrap(any());
    }

    @Test
    public void joinsOnceAMemberHasTheFirstBlock() {
        holdFirst();
        start(0, genesis, 2, false);
        tickPastTheDeadline();

        verify(choam).transitionsBootstrap(genesis);
    }

    /** If it joined it would not be active until the next view */
    @Test
    public void goesOnFromTheGenesisWhileTheFoundersAreAtTheFirstBlock() {
        var first = block(1, 0);
        when(choam.blockChainState().pollPending()).thenReturn(first, (HashedCertifiedBlock) null);
        atStart = true;
        start(0, genesis, 3, true);

        verify(choam.blockChainState()).addPending(first);
        verify(choam).startFrom(genesis);
        verify(choam, never()).transitionsBootstrap(any());
    }

    /** The first block is no longer gossiped, and the founders have made no other checkpoint */
    @Test
    public void goesOnFromTheGenesisOnABlockOfTheFirstInterval() {
        var third = block(3, 1);
        when(choam.blockChainState().pollPending()).thenReturn(third, (HashedCertifiedBlock) null);
        atStart = true;
        start(0, genesis, 3, true);

        verify(choam.blockChainState()).addPending(third);
        verify(choam).startFrom(genesis);
        verify(choam, never()).transitionsBootstrap(any());
    }

    /** The blocks that come with the first round of gossip can be enough to join from */
    @Test
    public void aFounderDoesNotJoinFromManyBlocks() {
        var late = block(9, 7);
        when(choam.isFounding()).thenReturn(true);
        start(0, genesis, 3, true);
        when(choam.blockChainState().pollPending()).thenReturn(late);
        transitions.combine();
        transitions.combine();

        verify(choam.blockChainState(), atLeast(2)).addPending(late);
        verify(choam).askForChain(); // once, however many blocks come
        verify(choam, never()).transitionsBootstrap(any());
    }

    @Test
    public void goesOnFromTheGenesisOnManyEarlyBlocks() {
        atStart = true;
        start(0, genesis, 3, true);
        when(choam.blockChainState().pollPending()).thenReturn(block(2, 1), (HashedCertifiedBlock) null);
        transitions.combine();

        verify(choam).startFrom(genesis);
        verify(choam, never()).transitionsBootstrap(any());
    }

    /** No block of the first interval is among them, so there is a later checkpoint to join from */
    @Test
    public void joinsFromManyLaterBlocks() {
        var late = block(9, 7);
        start(0, genesis, 3, true);
        when(choam.blockChainState().pollPending()).thenReturn(late);
        transitions.combine();

        verify(choam).askForChain();
        verify(choam).transitionsBootstrap(genesis);
    }

    /** The members do not tell how far they are, and it is not asked about each block */
    @Test
    public void joinsFromALaterBlockWhenTheMembersDoNotSay() {
        var late = block(9, 7);
        start(0, null, 0, false);
        when(choam.blockChainState().pollPending()).thenReturn(late);
        transitions.combine();

        verify(choam).askForChain();
        verify(choam).transitionsBootstrap(late);
    }

    /** One member can make up a block */
    @Test
    public void aForgedLaterBlockIsNotJoinedFrom() {
        atStart = true;
        start(0, genesis, 3, true);
        when(choam.blockChainState().pollPending()).thenReturn(block(2, 9), (HashedCertifiedBlock) null);
        transitions.combine();

        verify(choam).startFrom(genesis);
        verify(choam, never()).transitionsBootstrap(any());
    }

    private static HashedCertifiedBlock block(long height, long lastCheckpoint) {
        var block = Block.newBuilder()
                         .setHeader(Header.newBuilder().setHeight(height).setLastCheckpoint(lastCheckpoint))
                         .setCheckpoint(Checkpoint.getDefaultInstance());
        return new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder().setBlock(block).build());
    }

    /** There is no checkpoint to join from, as far as the members that answer tell */
    @Test
    public void waitsWhileNobodyHasTheFirstBlock() {
        when(choam.askForFirstBlock(any())).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        start(0, genesis, 3, false);
        tickPastTheDeadline();

        verify(choam).askForChain();
        verify(choam, never()).transitionsBootstrap(any());
    }

    @Test
    public void joinsWhenTheMembersHaveACheckpoint() {
        start(0, genesis, 2, true);
        tickPastTheDeadline();

        verify(choam).transitionsBootstrap(genesis);
    }

    /** Anyone can send one. The others are at the first checkpoint, and the founder waits until it can take its seat */
    @Test
    public void aGenesisHeardByGossipIsAskedAbout() {
        when(choam.blockChainState().pollPending()).thenReturn(genesis, (HashedCertifiedBlock) null);
        when(choam.isFounding()).thenReturn(true);
        holdFirst();
        start(0, genesis, 3, true);

        verify(choam).heard(genesis);
        verify(choam).askForChain();
        verify(choam, never()).transitionsBootstrap(any());
    }

    /** With this block a founder that has not taken the genesis yet would join, and have no seat in the first committee */
    @Test
    public void aFounderDoesNotJoinFromABlockThatItHears() {
        var first = block(1, 0);
        when(choam.blockChainState().pollPending()).thenReturn(first, (HashedCertifiedBlock) null);
        when(choam.isFounding()).thenReturn(true);
        start(0, genesis, 3, true);
        tickPastTheDeadline();

        verify(choam.blockChainState()).addPending(first);
        verify(choam, times(2)).askForChain(); // on the block, and when it has waited
        verify(choam, never()).transitionsBootstrap(any());
    }

    /** Its exchange may not say so, as when the other founders have left */
    @Test
    public void aFounderJoinsWhenTheOthersAreFarAhead() {
        when(choam.isFounding()).thenReturn(true);
        farAhead = true;
        start(0, genesis, 3, true);
        tickPastTheDeadline();

        verify(choam).transitionsBootstrap(genesis);
    }

    @Test
    public void aFounderGoesOnFromWhatItHasFormed() {
        when(choam.startFromFounding()).thenReturn(true);
        start(0, null, 4, false);
        tickPastTheDeadline();

        verify(choam, never()).askForChain();
    }

    private void holdFirst() {
        var first = mock(HashedCertifiedBlock.class);
        when(choam.askForFirstBlock(genesis)).thenReturn(CompletableFuture.completedFuture(Optional.of(first)));
    }

    private void start(int restarts, HashedCertifiedBlock shown, int answered, boolean past) {
        var reports = mock(ChainReports.class);
        when(reports.genesis()).thenReturn(Optional.ofNullable(shown));
        when(reports.answered()).thenReturn(answered);
        when(reports.isPastGenesis()).thenReturn(past);
        when(reports.isAtStart()).thenReturn(atStart);
        when(reports.isPastFirstCheckpoint()).thenReturn(farAhead);
        when(choam.startFrom(any())).thenReturn(true);
        when(choam.askForChain()).thenReturn(CompletableFuture.completedFuture(reports));
        when(choam.asyncOperationState().getBootstrapRestarts()).thenReturn(restarts);
        when(choam.getCurrentState()).thenReturn(Combine.Mercantile.RECOVERING);
        when(choam.storedChain().exists()).thenReturn(false);
        transitions.start(); // RECOVERING
    }

    private void tickPastTheDeadline() {
        for (var i = 0; i <= ROUNDS; i++) {
            scheduler.tick();
        }
    }
}
