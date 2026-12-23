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
    private       Combine.Transitions transitions;

    @BeforeEach
    public void setUp() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        // The node is not one of the context's members, so a genesis formation it creates does nothing
        var members = IntStream.range(0, 5)
                               .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(
                               stereotomy.newIdentifier()))
                               .toList();
        Context<Member> context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2,
                                                            new ArrayList<Member>(members.subList(1, 5)), 3);
        var params = Parameters.newBuilder()
                               .setGenerateGenesis(true)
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
        when(choam.committeeState().getCommittee()).thenReturn(null);
        when(choam.committeeState().compareAndSetCommittee(any(), any())).thenReturn(true);
        var fsm = Fsm.construct(new CombinerFSM(choam, LoggerFactory.getLogger(getClass())), Combine.Transitions.class,
                                Combine.Mercantile.INITIAL, true);
        transitions = fsm.getTransitions();
    }

    @Test
    public void formsGenesisWhenNoChainHasBeenSeen() {
        start(0);
        tickPastTheDeadline();

        verify(choam).transitionsRegenerate();
    }

    @Test
    public void neverFormsGenesisAfterAnAbandonedBootstrap() {
        start(1);
        tickPastTheDeadline();

        verify(choam).cancelSynchronization(); // the timer fired
        verify(choam, never()).transitionsRegenerate();
    }

    @Test
    public void takesNoAnchorOnceTheAttemptsAreExhausted() {
        when(choam.blockChainState().pollPending()).thenReturn(mock(HashedCertifiedBlock.class));
        start(ATTEMPTS);
        tickPastTheDeadline();
        transitions.combine();

        verify(choam, never()).transitionsBootstrap(any());
        verify(choam, never()).cancelSynchronization(); // nothing is scheduled
    }

    private void start(int restarts) {
        when(choam.asyncOperationState().getBootstrapRestarts()).thenReturn(restarts);
        transitions.start(); // RECOVERING
    }

    private void tickPastTheDeadline() {
        for (var i = 0; i <= ROUNDS; i++) {
            scheduler.tick();
        }
    }
}
