/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.ReconfigurationCallbacks;
import com.hellblazer.delos.choam.Session;
import com.hellblazer.delos.choam.fsm.Combine;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.impl.SigningMemberImpl;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * The block that begins a view is the head of the chain by the time this member takes up the view, and is not applied
 * again. A member that gets no further than half of that is in no view, so it fails.
 *
 * @author hal.hildebrand
 */
public class ReconfigurationFailureTest {
    private final AtomicBoolean            started        = new AtomicBoolean(true);
    private final Session                  session        = mock(Session.class);
    private final CommitteeStateHolder     committeeState = mock(CommitteeStateHolder.class);
    private final Combine.Transitions      transitions    = mock(Combine.Transitions.class);
    private final ReconfigurationCallbacks callbacks      = mock(ReconfigurationCallbacks.class);
    private final Committee                next           = mock(Committee.class);
    private final Reconfigure.Builder      reconfigure    = Reconfigure.newBuilder();
    private       ReconfigurationCoordinator coordinator;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var origin = DigestAlgorithm.DEFAULT.getOrigin();
        for (int i = 0; i < 4; i++) {
            var key = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy).getPublic();
            reconfigure.addJoins(Join.newBuilder()
                                     .setMember(SignedViewMember.newBuilder()
                                                                .setVm(ViewMember.newBuilder()
                                                                                 .setId(origin.prefix(i).toDigeste())
                                                                                 .setConsensusKey(bs(key)))));
        }
        var params = Parameters.newBuilder()
                               .build(RuntimeParameters.newBuilder()
                                                       .setContext(
                                                       new StaticContext<Member>(origin, 0.1, Collections.emptyList(), 2))
                                                       .setMember(new SigningMemberImpl(Utils.getMember(0), ULong.MIN))
                                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .build());
        var viewState = mock(ViewStateHolder.class);
        when(viewState.advancePendingViews()).thenReturn(ImmutablePendingViews.EMPTY);
        var control = mock(ControlStateHolder.class);
        when(control.isStarted()).thenAnswer(_ -> started.get());
        when(transitions.fail()).thenAnswer(_ -> {
            started.set(false);
            return null;
        });
        when(committeeState.getCommittee()).thenReturn(mock(Committee.class));
        when(callbacks.createClient(any(), anyInt(), any())).thenReturn(next);
        coordinator = new ReconfigurationCoordinator(viewState, new ReentrantLock(), committeeState,
                                                     mock(BlockChainStateHolder.class), control, session, params,
                                                     transitions, callbacks);
    }

    @Test
    public void nothingFails() {
        reconfigure();
        verify(committeeState).setCommittee(next);
        verify(transitions, never()).fail();
    }

    @Test
    public void anErrorFailsTheMember() {
        doThrow(new Error("no memory")).when(session).enter(any());
        assertFailsBeforeItsCommittee();
    }

    @Test
    public void anExceptionFailsTheMember() {
        doThrow(new IllegalStateException("no view")).when(session).enter(any());
        assertFailsBeforeItsCommittee();
    }

    @Test
    public void aViewThatCannotBeReadFailsTheMember() {
        reconfigure.clearJoins();
        assertFailsBeforeItsCommittee();
    }

    /** The state machine has failed the member already, and stopped it. A committee made then would never be stopped */
    @Test
    public void aMemberThatFailedTakesNoSeat() {
        when(transitions.rotateViewKeys()).thenAnswer(_ -> {
            started.set(false);
            return null;
        });
        reconfigure();
        verify(committeeState, never()).setCommittee(any());
    }

    /** What was submitted before is offered again when the view is there. Those who submitted it time out otherwise */
    @Test
    public void whatFollowsTheNewCommitteeFailsNoMember() {
        doThrow(new IllegalStateException("no thread")).when(session).carryOver();
        reconfigure();
        verify(committeeState).setCommittee(next);
        verify(transitions, never()).fail();
    }

    private void assertFailsBeforeItsCommittee() {
        reconfigure();
        verify(transitions).fail();
        verify(committeeState, never()).setCommittee(any());
    }

    private void reconfigure() {
        assertDoesNotThrow(() -> coordinator.reconfigure(DigestAlgorithm.DEFAULT.getOrigin().prefix(7),
                                                         reconfigure.build()));
    }
}
