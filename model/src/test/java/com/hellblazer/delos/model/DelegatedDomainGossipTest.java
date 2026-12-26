/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.google.protobuf.Empty;
import com.hellblazer.delos.archipelago.Enclave.RoutingClientIdentity;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.FoundationSeal;
import com.hellblazer.delos.context.DynamicContextImpl;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.proto.Biff;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.demesne.proto.DelegationUpdate;
import com.hellblazer.delos.demesne.proto.SubContext;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.model.comms.Delegation;
import com.hellblazer.delos.model.demesnes.comm.OuterContextServer;
import com.hellblazer.delos.model.demesnes.comm.OuterContextService;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.h2.mvstore.MVStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * The gossip of a delegated domain with members that do not answer, and its end. One domain, whose links are mocks
 *
 * @author hal.hildebrand
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
public class DelegatedDomainGossipTest {

    private final AtomicInteger opened = new AtomicInteger();
    private final AtomicInteger closed = new AtomicInteger();

    @TempDir
    Path directory;

    private ExecutorService executor;
    private Router          router;
    private DelegatedDomain domain;

    @BeforeEach
    public void before() throws Exception {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var context = new DynamicContextImpl<Member>(DigestAlgorithm.DEFAULT.getLast(), 5, 0.2, 3);
        context.activate(member);
        for (int i = 0; i < 4; i++) {
            context.activate(new ControlledIdentifierMember(stereotomy.newIdentifier()));
        }
        router = spy(new LocalServer(UUID.randomUUID().toString(), member).router(
        ServerConnectionCache.newBuilder().setTarget(30), executor));
        doReturn(mock(RoutingClientIdentity.class)).when(router).getClientIdentityProvider();
        var runtime = RuntimeParameters.newBuilder()
                                       .setFoundation(FoundationSeal.getDefaultInstance())
                                       .setContext(context)
                                       .setCommunications(router);
        domain = new DelegatedDomain(member, Parameters.newBuilder(), directory, runtime, 10, Duration.ofMillis(5),
                                     0.00125);
        router.start();
    }

    @AfterEach
    public void after() {
        domain.stop();
        router.close(Duration.ofSeconds(0));
        executor.shutdown();
    }

    @Test
    public void aMemberThatDoesNotAnswerDoesNotEndTheRound() throws Exception {
        // a round that ends with the first failure asks one member, and the next round may ask the same one again
        var perRound = domain.params.context()
                                    .successors(domain.getMember().getId(), _ -> true, domain.getMember())
                                    .size();
        assertTrue(perRound > 1);
        var askedInARow = new ArrayList<Member>();
        gossipOver(link -> {
            synchronized (askedInARow) {
                askedInARow.add(link.getMember());
            }
            throw Status.UNAVAILABLE.asRuntimeException();
        });

        domain.start();
        await(() -> {
            synchronized (askedInARow) {
                return askedInARow.size() >= perRound;
            }
        });
        domain.stop();

        synchronized (askedInARow) {
            var first = askedInARow.subList(0, perRound);
            assertEquals(perRound, Set.copyOf(first).size(), "the first round did not come to every successor");
        }
        assertEquals(opened.get(), closed.get(), "links left open");
    }

    @Test
    public void everyLinkIsClosed() throws Exception {
        gossipOver(link -> DelegationUpdate.getDefaultInstance());

        domain.start();
        await(() -> opened.get() > 5);
        domain.stop();

        assertEquals(opened.get(), closed.get());
    }

    @Test
    public void aDomainThatWasNotStartedClosesItsStore() throws Exception {
        var field = DelegatedDomain.class.getDeclaredField("store");
        field.setAccessible(true);
        var store = (MVStore) field.get(domain);
        assertFalse(store.isClosed());

        domain.stop();

        assertTrue(store.isClosed());
        domain.stop(); // and stopping again is harmless
        assertThrows(IllegalStateException.class, domain::start);
    }

    @Test
    public void aServiceCallIsCompletedOnce() {
        var context = new OuterContextService() {
            @Override
            public void deregister(Digeste context) {
            }

            @Override
            public void register(SubContext context) {
            }
        };
        @SuppressWarnings("unchecked")
        StreamObserver<Empty> observer = mock(StreamObserver.class);

        new OuterContextServer(context, null).deregister(DigestAlgorithm.DEFAULT.getOrigin().toDigeste(), observer);

        verify(observer, times(1)).onCompleted();
    }

    private interface Gossip {
        DelegationUpdate with(Delegation link);
    }

    @SuppressWarnings("unchecked")
    private void gossipOver(Gossip gossip) throws Exception {
        var comms = (CommonCommunications<Delegation, ?>) mock(CommonCommunications.class);
        when(comms.connect(any())).thenAnswer(call -> {
            var to = call.<Member>getArgument(0);
            var link = mock(Delegation.class);
            when(link.getMember()).thenReturn(to);
            when(link.gossip(any(Biff.class))).thenAnswer(_ -> gossip.with(link));
            doAnswer(_ -> {
                closed.incrementAndGet();
                return null;
            }).when(link).close();
            opened.incrementAndGet();
            return link;
        });
        var field = DelegatedDomain.class.getDeclaredField("comms");
        field.setAccessible(true);
        field.set(domain, comms);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() - deadline < 0, "nothing came of it in 30 seconds");
            Thread.sleep(5);
        }
    }
}
