/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.*;
import com.hellblazer.delos.choam.fsm.Combine;
import com.hellblazer.delos.choam.proto.Join;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.proto.SignedViewMember;
import com.hellblazer.delos.choam.proto.ViewMember;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.Collections;
import java.util.concurrent.locks.ReentrantLock;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * A reconfiguration is of a block which is already part of the chain: a member applies it also when its heap is over
 * the threshold, as it has no other way to reach the new view.
 *
 * @author hal.hildebrand
 */
public class ReconfigurationMemoryPressureTest {

    @Test
    public void appliedUnderMemoryPressure() throws Exception {
        reconfigure(1.0); // any heap in use is pressure
    }

    /** the same reconfiguration with no heap threshold, so that only the pressure check separates the two */
    @Test
    public void appliedWithoutMemoryPressure() throws Exception {
        reconfigure(0.0);
    }

    private void reconfigure(double minFreeMemoryRatio) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var member = new ControlledIdentifierMember(
        new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier());
        var context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.1, Collections.emptyList(), 2);
        var params = Parameters.newBuilder()
                               .setMinFreeMemoryRatio(minFreeMemoryRatio)
                               .build(Parameters.RuntimeParameters.newBuilder()
                                                                  .setContext(context)
                                                                  .setMember(member)
                                                                  .setProcessor(
                                                                  Parameters.RuntimeParameters.NOOP_PROCESSOR)
                                                                  .setRestorer(
                                                                  Parameters.RuntimeParameters.NOOP_RESTORER)
                                                                  .build());
        var viewState = mock(ViewStateHolder.class);
        when(viewState.advancePendingViews()).thenReturn(ImmutablePendingViews.EMPTY);
        var committeeState = mock(CommitteeStateHolder.class);
        when(committeeState.getCommittee()).thenReturn(mock(Committee.class));
        var callbacks = mock(ReconfigurationCallbacks.class);
        var next = mock(Committee.class);
        when(callbacks.createClient(any(), anyInt(), any())).thenReturn(next);
        var control = mock(ControlStateHolder.class);
        when(control.isStarted()).thenReturn(true);
        var coordinator = new ReconfigurationCoordinator(viewState, new ReentrantLock(), committeeState,
                                                         mock(BlockChainStateHolder.class),
                                                         control, mock(Session.class), params,
                                                         mock(Combine.Transitions.class), callbacks);
        var view = DigestAlgorithm.DEFAULT.getOrigin().prefix(7);

        var reconfigure = Reconfigure.newBuilder();
        for (int i = 0; i < 4; i++) {
            var key = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy).getPublic();
            reconfigure.addJoins(Join.newBuilder()
                                     .setMember(SignedViewMember.newBuilder()
                                                                .setVm(ViewMember.newBuilder()
                                                                                 .setId(view.prefix(i).toDigeste())
                                                                                 .setConsensusKey(bs(key)))));
        }

        coordinator.reconfigure(view, reconfigure.build());

        verify(viewState).setNextViewId(view);
        verify(committeeState).setCommittee(next);
    }
}
