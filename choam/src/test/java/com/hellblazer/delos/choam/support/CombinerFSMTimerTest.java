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
import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.fsm.Combine;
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
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.mockito.Mockito.*;

/**
 * The round timers a CHOAM state schedules are cancelled when the state is left
 */
public class CombinerFSMTimerTest {

    private static final int ROUNDS = 3;

    private final RoundScheduler scheduler = new RoundScheduler("test", 1);
    private final CHOAM          choam     = mock(CHOAM.class, RETURNS_DEEP_STUBS);
    private       Combine.Transitions transitions;
    private       SigningMember       member;

    @BeforeEach
    public void setUp() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        member = new ControlledIdentifierMember(new StereotomyImpl(new MemKeyStore(),
                                                                   new MemKERL(DigestAlgorithm.DEFAULT),
                                                                   entropy).newIdentifier());
        var params = params();
        when(choam.params()).thenReturn(params);
        when(choam.committeeState().getCommittee()).thenReturn(null);
        when(choam.getCurrentState()).thenReturn(Combine.Mercantile.RECOVERING);
        when(choam.storedChain().exists()).thenReturn(false);
        when(choam.askForChain()).thenReturn(new CompletableFuture<>());
        when(choam.roundScheduler()).thenReturn(scheduler);
        when(choam.controlState().isStarted()).thenReturn(true);
        when(choam.blockChainState().pollPending()).thenReturn(null);
        when(choam.blockChainState().getGenesis()).thenReturn(null);
        var fsm = Fsm.construct(new CombinerFSM(choam, LoggerFactory.getLogger(getClass())), Combine.Transitions.class,
                                Combine.Mercantile.INITIAL, true);
        transitions = fsm.getTransitions();
        transitions.start(); // RECOVERING, which schedules the synchronization timer
    }

    @Test
    public void synchronizationTimerFiresWhileRecovering() {
        tickPastTheDeadline();

        verify(choam).cancelSynchronization();
    }

    @Test
    public void leavingRecoveringCancelsTheSynchronizationTimer() {
        when(choam.committeeState().getCommittee()).thenReturn(mock(Committee.class));
        transitions.regenerate();
        tickPastTheDeadline();

        verify(choam, never()).cancelSynchronization();
    }

    @Test
    public void regenerationTimerFiresWhileAwaitingRegeneration() {
        transitions.synchronizationFailed(); // AWAITING_REGENERATION, which schedules the regeneration timer
        tickPastTheDeadline();

        verify(choam).cancelSynchronization();
    }

    @Test
    public void leavingAwaitingRegenerationCancelsTheRegenerationTimer() {
        transitions.synchronizationFailed();
        transitions.fail();
        tickPastTheDeadline();

        verify(choam, never()).cancelSynchronization();
    }

    @Test
    public void memberWithAStoredChainTakesNoGenesis() {
        when(choam.storedChain().exists()).thenReturn(true);
        tickPastTheDeadline();
        tickPastTheDeadline();

        verify(choam, never()).askForChain();
        verify(choam.committeeState(), never()).compareAndSetCommittee(any(), any());
        verify(choam.committeeState(), never()).setCommittee(any());
        // still waiting for a block of its committee
        verify(choam, times(2)).cancelSynchronization();
    }

    /** What the test above holds back is there to be held back */
    @Test
    public void memberWithoutAChainAsksForIt() {
        when(choam.askForChain()).thenReturn(new CompletableFuture<>());
        tickPastTheDeadline();

        verify(choam).askForChain();
    }

    private Parameters params() {
        return Parameters.newBuilder()
                         .setSynchronizationCycles(ROUNDS)
                         .setRegenerationCycles(ROUNDS)
                         .setGenesisViewId(DigestAlgorithm.DEFAULT.getLast())
                         .build(RuntimeParameters.newBuilder()
                                                 .setContext(new StaticContext<Member>(
                                                 DigestAlgorithm.DEFAULT.getOrigin(), 0.1, List.of(), 2))
                                                 .setMember(member)
                                                 .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                 .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                 .build());
    }

    private void tickPastTheDeadline() {
        for (var i = 0; i <= ROUNDS; i++) {
            scheduler.tick();
        }
    }
}
