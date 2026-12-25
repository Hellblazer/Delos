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
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.thoth.grpc.reconciliation.Reconciliation;
import com.hellblazer.delos.thoth.grpc.reconciliation.ReconciliationService;
import com.hellblazer.delos.thoth.metrics.KerlDhtMetrics;
import com.hellblazer.delos.thoth.proto.Holdings;
import com.hellblazer.delos.thoth.proto.Position;
import com.hellblazer.delos.thoth.proto.Update;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
        when(space.populate(anyLong(), any(), any(), anyDouble())).thenThrow(new IllegalStateException("no store"))
                                                                  .thenThrow(new AssertionError("worse"))
                                                                  .thenReturn(Holdings.getDefaultInstance());
        var link = mock(ReconciliationService.class);
        when(link.reconcile(any())).thenReturn(Update.getDefaultInstance());
        CommonCommunications<ReconciliationService, Reconciliation> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenReturn(link);

        var started = new AtomicBoolean(true);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var reconciliation = new DhtReconciliationService(started::get, members.getFirst(),
                                                          new DelegatedContext<Member>(
                                                          (Context<Member>) new StaticContext<Member>(context)),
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

    /** Only so many requests are answered at once: the others are told at once to ask again */
    @Test
    public void onlyAFewRequestsAreAnsweredAtOnce() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        DynamicContext<Member> context = DynamicContext.<Member>newBuilder().setpByz(0.1).setCardinality(4).build();
        var members = new ArrayList<SigningMember>();
        for (int i = 0; i < 4; i++) {
            members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
            context.activate(members.getLast());
        }

        var answering = new CountDownLatch(DhtReconciliationService.ANSWERING);
        var release = new CountDownLatch(1);
        var space = mock(KerlSpace.class);
        when(space.reconcile(any(), any())).thenAnswer(_ -> {
            answering.countDown();
            release.await();
            return Update.getDefaultInstance();
        });
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var reconciliation = new DhtReconciliationService(() -> true, members.getFirst(), new DelegatedContext<Member>(
        (Context<Member>) new StaticContext<Member>(context)), space, null, 0.01, null, KerlDhtMetrics.noOp(),
                                                          DigestAlgorithm.DEFAULT, scheduler);
        var holdings = Holdings.newBuilder().setAfter(Position.newBuilder().setIdentifier("here")).build();
        var from = members.getLast().getId();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int i = 0; i < DhtReconciliationService.ANSWERING; i++) {
                    executor.submit(() -> reconciliation.reconcile(holdings, from));
                }
                assertTrue(answering.await(10, TimeUnit.SECONDS));
                var refused = assertTimeoutPreemptively(Duration.ofSeconds(5),
                                                        () -> reconciliation.reconcile(holdings, from));
                assertEquals(holdings.getAfter(), refused.getReached());
            } finally {
                release.countDown();
            }
        } finally {
            scheduler.shutdownNow();
        }
        // those are done, and the next is answered
        assertFalse(reconciliation.reconcile(holdings, from).hasReached());
        // one that is not known is told to ask again
        var stranger = DigestAlgorithm.DEFAULT.getOrigin();
        assertEquals(holdings.getAfter(), reconciliation.reconcile(holdings, stranger).getReached());
    }
}
