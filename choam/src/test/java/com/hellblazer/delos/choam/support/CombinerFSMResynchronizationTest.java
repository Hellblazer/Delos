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
import com.hellblazer.delos.choam.proto.Genesis;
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

    /** Anyone can send one */
    @Test
    public void aGenesisHeardByGossipIsAskedAbout() {
        when(choam.blockChainState().pollPending()).thenReturn(genesis);
        when(choam.isFounding()).thenReturn(true);
        holdFirst();
        start(0, genesis, 2, false);

        verify(choam).heard(genesis);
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
