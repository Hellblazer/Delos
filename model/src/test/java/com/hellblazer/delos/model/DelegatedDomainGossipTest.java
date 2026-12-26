/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.google.protobuf.Empty;
import com.google.protobuf.UnknownFieldSet;
import com.hellblazer.delos.archipelago.Enclave.RoutingClientIdentity;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.FoundationSeal;
import com.hellblazer.delos.bloomFilters.BloomFilter.DigestBloomFilter;
import com.hellblazer.delos.context.DynamicContextImpl;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.proto.Biff;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.demesne.proto.Delegate;
import com.hellblazer.delos.demesne.proto.DelegationUpdate;
import com.hellblazer.delos.demesne.proto.SignedDelegate;
import com.hellblazer.delos.demesne.proto.SubContext;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.model.comms.Delegation;
import com.hellblazer.delos.model.comms.DelegationServer;
import com.hellblazer.delos.model.comms.DelegationService;
import com.hellblazer.delos.model.demesnes.comm.OuterContextServer;
import com.hellblazer.delos.model.demesnes.comm.OuterContextService;
import com.hellblazer.delos.stereotomy.ControlledIdentifier;
import com.hellblazer.delos.stereotomy.Stereotomy;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.thoth.Thoth;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.h2.mvstore.MVMap;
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
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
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

    private final String    prefix = UUID.randomUUID().toString();
    private ExecutorService executor;
    private MemKERL         kerl;
    private Router          router;
    private Stereotomy      stereotomy;
    private Digest          contextId;
    private DynamicContextImpl<Member> context;
    private DelegatedDomain domain;

    @BeforeEach
    public void before() throws Exception {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        contextId = DigestAlgorithm.DEFAULT.getLast();
        var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
        context = new DynamicContextImpl<>(contextId, 5, 0.2, 3);
        context.activate(member);
        for (int i = 0; i < 4; i++) {
            context.activate(new ControlledIdentifierMember(stereotomy.newIdentifier()));
        }
        router = spy(new LocalServer(prefix, member).router(
        ServerConnectionCache.newBuilder().setTarget(30), executor));
        doReturn(mock(RoutingClientIdentity.class)).when(router).getClientIdentityProvider();
        var runtime = RuntimeParameters.newBuilder()
                                       .setFoundation(FoundationSeal.getDefaultInstance())
                                       .setContext(context)
                                       .setCommunications(router);
        domain = new DelegatedDomain(member, Parameters.newBuilder(), directory, runtime, 10, Duration.ofMillis(5),
                                     0.00125, kerl);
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

    /** Whatever a member sent was taken, and passed on to the others */
    @Test
    public void onlyADelegationThatVerifiesIsTaken() throws Exception {
        var controller = stereotomy.newIdentifier();
        var good = delegateOf(controller);
        var outsider = delegateOf(controller);
        var other = delegateOf(controller);
        var undelegated = new ControlledIdentifierMember(stereotomy.newIdentifier());
        List.of(good, other, undelegated).forEach(context::activate);
        var from = controller.getIdentifier().getDigest();
        var elsewhere = DigestAlgorithm.DEFAULT.digest("elsewhere");
        var offered = List.of(SignedDelegate.getDefaultInstance(), // nothing in it
                              signed(contextId, from, outsider.getId(), outsider), // no member
                              signed(elsewhere, from, other.getId(), other), // of another context
                              signed(contextId, elsewhere, other.getId(), other), // of another delegator
                              signed(contextId, from, other.getId(), good), // signed by another
                              signed(contextId, from, undelegated.getId(), undelegated), // nobody delegated to it
                              signed(contextId, from, good.getId(), good));
        var answers = new ConcurrentLinkedQueue<DelegationUpdate>();
        gossipOver(link -> {
            doAnswer(call -> answers.add(call.getArgument(0))).when(link).update(any());
            return DelegationUpdate.newBuilder()
                                   .setHave(new DigestBloomFilter(1, 10, 0.00125).toBff())
                                   .addAllUpdate(offered)
                                   .build();
        });

        domain.start();
        await(() -> answers.size() > 3);
        domain.stop();

        answers.forEach(answer -> assertEquals(List.of(offered.getLast()), answer.getUpdateList()));
    }

    /** The name of a delegate can be written in endless ways, each of which was kept, and passed on */
    @Test
    public void aDelegateIsKeptOnce() throws Exception {
        var controller = stereotomy.newIdentifier();
        var good = delegateOf(controller);
        context.activate(good);
        var from = controller.getIdentifier().getDigest();
        var offered = new ArrayList<SignedDelegate>();
        for (int i = 1; i < 5; i++) {
            var more = UnknownFieldSet.newBuilder()
                                      .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(i).build())
                                      .build();
            var plain = signed(contextId, from, good.getId(), good);
            var named = good.getId().toDigeste().toBuilder().setUnknownFields(more).build();
            var delegation = plain.getDelegate().toBuilder().setDelegate(named).build();
            offered.add(plain.toBuilder()
                             .setDelegate(delegation)
                             .setSignature(good.sign(delegation.toByteString()).toSig())
                             .build());
            offered.add(plain.toBuilder().setUnknownFields(more).build());
        }
        offered.add(signed(contextId, from, good.getId(), good));
        var rounds = new AtomicInteger();
        gossipOver(link -> {
            rounds.incrementAndGet();
            return DelegationUpdate.newBuilder()
                                   .setHave(new DigestBloomFilter(1, 10, 0.00125).toBff())
                                   .addAllUpdate(offered)
                                   .build();
        });

        domain.start();
        await(() -> rounds.get() > 3);

        assertEquals(List.of(offered.getLast()), List.copyOf(delegatesOf(domain).values()));
    }

    /** With the clients and servers there are, and not with mocks of them */
    @Test
    public void membersGiveEachOtherWhatTheyHave() throws Exception {
        var controller = stereotomy.newIdentifier();
        var good = delegateOf(controller);
        onlyWith(good);
        var delegation = signed(contextId, controller.getIdentifier().getDigest(), good.getId(), good);
        delegatesOf(domain).put(delegation.getDelegate().getDelegate(), delegation);
        var otherRouter = spy(new LocalServer(prefix, good).router(ServerConnectionCache.newBuilder().setTarget(30),
                                                                   executor));
        doReturn(mock(RoutingClientIdentity.class)).when(otherRouter).getClientIdentityProvider();
        var other = new DelegatedDomain(good, Parameters.newBuilder(), directory.resolve("other"),
                                        RuntimeParameters.newBuilder()
                                                         .setFoundation(FoundationSeal.getDefaultInstance())
                                                         .setContext(context)
                                                         .setCommunications(otherRouter), 10, Duration.ofMillis(5),
                                        0.00125, kerl);
        otherRouter.start();
        try {
            domain.start();
            other.start();
            var received = delegatesOf(other);
            await(() -> received.size() == 1);
            assertEquals(delegation, received.get(delegation.getDelegate().getDelegate()));
        } finally {
            other.stop();
            otherRouter.close(Duration.ofSeconds(0));
        }
    }

    /** The one thread that gossips waited for good */
    @Test
    public void aMemberThatNeverAnswersDoesNotStopTheGossip() throws Exception {
        var silent = new ControlledIdentifierMember(stereotomy.newIdentifier());
        onlyWith(silent);
        var asked = new AtomicInteger();
        var end = new CountDownLatch(1);
        var silentRouter = new LocalServer(prefix, silent).router(ServerConnectionCache.newBuilder().setTarget(30),
                                                                  executor);
        DelegationService service = new DelegationService() {
            @Override
            public DelegationUpdate gossip(Biff identifiers, Digest from) {
                asked.incrementAndGet();
                try {
                    end.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return DelegationUpdate.getDefaultInstance();
            }

            @Override
            public void update(DelegationUpdate update, Digest from) {
            }
        };
        silentRouter.create(silent, contextId, service, "delegates", r -> new DelegationServer(mock(RoutingClientIdentity.class), r, null));
        silentRouter.start();
        try {
            domain.start();
            await(() -> asked.get() > 1);
        } finally {
            end.countDown();
            silentRouter.close(Duration.ofSeconds(0));
        }
    }

    // Each is the successor of the other then
    private void onlyWith(Member other) {
        context.allMembers().filter(m -> !m.equals(domain.getMember())).toList().forEach(context::remove);
        context.activate(other);
    }

    @SuppressWarnings("unchecked")
    private static MVMap<Digeste, SignedDelegate> delegatesOf(DelegatedDomain domain) throws Exception {
        var field = DelegatedDomain.class.getDeclaredField("delegates");
        field.setAccessible(true);
        return (MVMap<Digeste, SignedDelegate>) field.get(domain);
    }

    private ControlledIdentifierMember delegateOf(ControlledIdentifier<SelfAddressingIdentifier> controller) {
        var thoth = new Thoth(stereotomy);
        var inception = thoth.inception(controller.getIdentifier(), IdentifierSpecification.newBuilder());
        var seal = Seal.EventSeal.construct(inception.getIdentifier(), inception.hash(stereotomy.digestAlgorithm()),
                                            inception.getSequenceNumber().longValue());
        thoth.commit(controller.seal(InteractionSpecification.newBuilder().addAllSeals(List.of(seal))));
        return thoth.member();
    }

    private static SignedDelegate signed(Digest context, Digest delegator, Digest delegate,
                                         ControlledIdentifierMember signer) {
        var delegation = Delegate.newBuilder()
                                 .setContext(context.toDigeste())
                                 .setDelegator(delegator.toDigeste())
                                 .setDelegate(delegate.toDigeste())
                                 .build();
        return SignedDelegate.newBuilder()
                             .setDelegate(delegation)
                             .setSignature(signer.sign(delegation.toByteString()).toSig())
                             .build();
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
