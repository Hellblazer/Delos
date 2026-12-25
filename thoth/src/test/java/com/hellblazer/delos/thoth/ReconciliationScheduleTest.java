/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DelegatedContext;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.proto.Biff;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.thoth.grpc.reconciliation.Reconciliation;
import com.hellblazer.delos.thoth.grpc.reconciliation.ReconciliationService;
import com.hellblazer.delos.thoth.metrics.KerlDhtMetrics;
import com.hellblazer.delos.thoth.proto.Update;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * @author hal.hildebrand
 */
public class ReconciliationScheduleTest {

    @Test
    @SuppressWarnings("unchecked")
    public void aRoundThatThrowsDoesNotEndTheSchedule() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        DynamicContext<Member> context = DynamicContext.<Member>newBuilder().setpByz(0.1).setCardinality(4).build();
        var members = new ArrayList<SigningMember>();
        for (int i = 0; i < 4; i++) {
            members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
            context.activate(members.getLast());
        }

        var space = mock(KerlSpace.class);
        when(space.populate(anyLong(), any(), anyDouble())).thenThrow(new IllegalStateException("no store"))
                                                           .thenThrow(new AssertionError("worse"))
                                                           .thenReturn(Biff.getDefaultInstance());
        var link = mock(ReconciliationService.class);
        when(link.reconcile(any())).thenReturn(Update.getDefaultInstance());
        CommonCommunications<ReconciliationService, Reconciliation> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenReturn(link);

        var started = new AtomicBoolean(true);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var reconciliation = new DhtReconciliationService(started::get, members.getFirst(),
                                                          new DelegatedContext<Member>(
                                                          (Context<Member>) new StaticContext<Member>(context)), null,
                                                          space, null, 0.01, null, KerlDhtMetrics.noOp(),
                                                          DigestAlgorithm.DEFAULT, scheduler);
        reconciliation.bind(comms);
        try {
            reconciliation.schedule(Duration.ofMillis(5));
            verify(link, timeout(10_000).atLeast(3)).reconcile(any());
        } finally {
            started.set(false);
            reconciliation.stop(Duration.ofSeconds(5));
            scheduler.shutdownNow();
        }
    }
}
