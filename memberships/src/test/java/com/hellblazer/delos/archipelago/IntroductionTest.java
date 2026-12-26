/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.archipelago;

import com.google.protobuf.Any;
import com.hellblazer.delos.archipelago.proto.EventsAfter;
import com.hellblazer.delos.archipelago.proto.IntroductionGrpc;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.ssl.CertificateValidator;
import com.hellblazer.delos.cryptography.ssl.UnprovenException;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.membership.stereotomy.MemberCertificate;
import com.hellblazer.delos.ring.ServerImpl;
import com.hellblazer.delos.ring.ServiceImpl;
import com.hellblazer.delos.ring.TestIt;
import com.hellblazer.delos.ring.TestItClient;
import com.hellblazer.delos.ring.TestItService;
import com.hellblazer.delos.stereotomy.FirstSight.Verdict;
import com.hellblazer.delos.stereotomy.KnownKeys;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.StereotomyValidator;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import io.netty.handler.ssl.ClientAuth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Members with more rotations than their certificates can show
 *
 * @author hal.hildebrand
 */
public class IntroductionTest {
    private static final Digest CONTEXT = DigestAlgorithm.DEFAULT.getOrigin();
    private static final int    MANY    = 60;

    private final AtomicInteger        asked     = new AtomicInteger();
    private final List<ManagedChannel> channels  = new ArrayList<>();
    private final Map<Digest, String>  endpoints = new HashMap<>();
    private       Node                 a;
    private       Node                 b;

    @AfterEach
    public void after() {
        channels.forEach(ManagedChannel::shutdownNow);
        a.router.close(Duration.ofSeconds(0));
        b.router.close(Duration.ofSeconds(0));
    }

    @BeforeEach
    public void before() throws Exception {
        a = new Node(1);
        b = new Node(2);
    }

    /** The server does not know the client */
    @Test
    public void aClientIntroducesItself() throws Exception {
        a.rotate(MANY);
        start();
        assertEquals(Status.Code.UNAUTHENTICATED, a.call(b));
        assertEquals(0, b.served.get());
        assertEquals(Set.of(Status.Code.UNAUTHENTICATED), a.callUntilServed(b));
        assertEquals(1, b.served.get());
        assertEquals(a.keys(), b.known.establishment(a.member.getIdentifier().getIdentifier()).orElseThrow()
                                      .sequenceNumber());
    }

    /** The client does not know the server */
    @Test
    public void aClientAsksTheServerForItsLog() throws Exception {
        b.rotate(MANY);
        start();
        var failed = a.failure(b);
        assertTrue(UnprovenException.isCauseOf(failed), "it would be accused: " + failed);
        assertEquals(Set.of(), without(a.callUntilServed(b), Status.Code.UNAVAILABLE));
    }

    @Test
    public void neitherKnowsTheOther() throws Exception {
        a.rotate(MANY);
        b.rotate(MANY);
        start();
        a.callUntilServed(b);
        assertNull(b.call(a), "both know each other now");
    }

    /** They have known each other for long, and one of them was away */
    @Test
    public void onlyWhatFollowsIsAskedFor() throws Exception {
        a.known.learn(b.member.getIdentifier().getIdentifier(), b.member.kerl());
        b.known.learn(a.member.getIdentifier().getIdentifier(), a.member.kerl());
        a.rotate(MANY);
        b.rotate(MANY);
        start();
        a.callUntilServed(b);
        assertNull(b.call(a));
    }

    /** It is held in memory, as no view has taken it in */
    @Test
    public void aStrangerThatRotatesMeanwhileIsTakenAgain() throws Exception {
        a.rotate(MANY);
        start();
        a.callUntilServed(b);
        a.rotate(MANY);
        a.callUntilServed(b);
        assertEquals(a.keys(), b.known.establishment(a.member.getIdentifier().getIdentifier()).orElseThrow()
                                      .sequenceNumber());
    }

    /** Not enough of the others have answered at first */
    @Test
    public void anIntroductionIsTriedAgain() throws Exception {
        a.rotate(MANY);
        b.verdict = Verdict.RETRY;
        start();
        a.call(b);
        assertTrue(Utils.waitForCondition(10_000, () -> b.compared.get() > 0));
        assertEquals(Status.Code.UNAUTHENTICATED, a.call(b));
        b.verdict = Verdict.TAKE;
        a.callUntilServed(b);
        assertEquals(1, b.served.get());
    }

    @Test
    public void oneThatIsRefusedReachesNoService() throws Exception {
        a.rotate(MANY);
        b.verdict = Verdict.REFUSE;
        start();
        assertFalse(Utils.waitForCondition(4_000, 50, () -> a.call(b) != Status.Code.UNAUTHENTICATED));
        assertTrue(b.compared.get() > 1);
        assertEquals(0, b.served.get());
    }

    /** Or a member that never proves itself could stay silent without being accused */
    @Test
    public void aServerThatCannotProveItselfIsNotExcusedForLong() throws Exception {
        b.rotate(MANY);
        a.verdict = Verdict.REFUSE;
        start();
        assertTrue(Utils.waitForCondition(20_000, 50, () -> {
            var failure = a.failure(b);
            return failure != null && failure.getStatus().getCode() == Status.Code.UNAVAILABLE
            && !UnprovenException.isCauseOf(failure);
        }));
        assertEquals(0, b.served.get());
    }

    /** Many that ask and say nothing more leave the others out only until their time is over */
    @Test
    public void thoseThatDoNotAnswerGiveUpTheirPlace() throws Exception {
        a.rotate(MANY);
        start();
        var silent = new ArrayList<CompletableFuture<Status.Code>>();
        for (int i = 0; i < Introductions.MAX_FROM_ONE_ADDRESS; i++) {
            silent.add(introduce(a, null));
        }
        assertTrue(Utils.waitForCondition(4_000, () -> asked.get() == Introductions.MAX_FROM_ONE_ADDRESS));
        var late = introduce(a, null);
        assertEquals(Status.Code.RESOURCE_EXHAUSTED, late.get(5, TimeUnit.SECONDS));
        for (var one : silent) {
            assertEquals(Status.Code.DEADLINE_EXCEEDED, one.get(20, TimeUnit.SECONDS));
        }
        a.callUntilServed(b);
    }

    /** The log is good, but it is not that of the caller */
    @Test
    public void nobodyIsIntroducedWithTheLogOfAnother() throws Exception {
        a.rotate(MANY);
        start();
        var another = new Node(3);
        assertEquals(Status.Code.PERMISSION_DENIED, introduce(a, another.member.kerl()).get(10, TimeUnit.SECONDS));
        assertTrue(b.known.establishment(another.member.getIdentifier().getIdentifier()).isEmpty());
        assertEquals(Status.Code.PERMISSION_DENIED,
                     introduce(a, KERL_.getDefaultInstance()).get(10, TimeUnit.SECONDS));
    }

    /** Whoever has a replaced key can give the log up to it, and others are asked only for one that proves its certificate */
    @Test
    public void aLogThatEndsBeforeTheCertificateIsNotTaken() throws Exception {
        var before = a.member.kerl();
        a.rotate(MANY);
        start();
        assertEquals(Status.Code.PERMISSION_DENIED, introduce(a, before).get(10, TimeUnit.SECONDS));
        assertEquals(0, b.compared.get());
        assertTrue(b.known.establishment(a.member.getIdentifier().getIdentifier()).isEmpty());
    }

    /** @return how the server ends it if it is given the log, or no answer */
    private CompletableFuture<Status.Code> introduce(Node from, KERL_ answer) {
        var certificate = from.certificate.get();
        var channel = new MtlsClient(EndpointProvider.reify(endpoints.get(b.member.getId())), ClientAuth.REQUIRE, "node",
                                     (auth, alias, validator, _) -> MtlsServer.forClient(auth, alias, () -> certificate,
                                                                                         validator),
                                     CertificateValidator.NONE).getChannel();
        channels.add(channel);
        var end = new CompletableFuture<Status.Code>();
        var answers = new CompletableFuture<StreamObserver<KERL_>>();
        answers.complete(IntroductionGrpc.newStub(channel).introduce(new StreamObserver<>() {
            @Override
            public void onNext(EventsAfter ask) {
                asked.incrementAndGet();
                if (answer != null) {
                    // nothing follows it
                    answers.thenAccept(a -> a.onNext(ask.hasAfter() ? KERL_.getDefaultInstance() : answer));
                }
            }

            @Override
            public void onError(Throwable t) {
                end.complete(Status.fromThrowable(t).getCode());
            }

            @Override
            public void onCompleted() {
                end.complete(Status.Code.OK);
            }
        }));
        return end;
    }

    private void start() {
        a.router.start();
        b.router.start();
    }

    private static Set<Status.Code> without(Set<Status.Code> codes, Status.Code code) {
        var rest = new HashSet<>(codes);
        rest.remove(code);
        return rest;
    }

    private class Node {
        private final MemberCertificate                                                certificate;
        private final RouterImpl.CommonCommunications<TestItService, TestIt>      comms;
        private final AtomicInteger                                                    compared = new AtomicInteger();
        private final KnownKeys                                                        known;
        private final ControlledIdentifierMember                                       member;
        private final Router                                                           router;
        private final AtomicInteger                                                    served   = new AtomicInteger();
        private volatile Verdict                                                       verdict  = Verdict.TAKE;

        private Node(int seed) throws Exception {
            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 4, 3, (byte) seed });
            member = new ControlledIdentifierMember(
            new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier());
            certificate = new MemberCertificate(member, Duration.ofDays(1));
            known = new KnownKeys(new MemKERL(DigestAlgorithm.DEFAULT), (_, _) -> {
                compared.incrementAndGet();
                return verdict;
            });
            var endpoint = EndpointProvider.allocatePort();
            endpoints.put(member.getId(), endpoint);
            router = new MtlsServer(member, new StandardEpProvider(endpoint, ClientAuth.REQUIRE,
                                                                   new StereotomyValidator(known),
                                                                   m -> endpoints.get(m.getId())), certificate,
                                    known).router(ServerConnectionCache.newBuilder());
            var service = new Service(member, served);
            comms = router.create(member, CONTEXT, new ServiceImpl(service, "served"), "test", ServerImpl::new,
                                  TestItClient::new, service);
        }

        /** @return why the call failed, or null */
        private Status.Code call(Node to) {
            var failure = failure(to);
            return failure == null ? null : failure.getStatus().getCode();
        }

        private StatusRuntimeException failure(Node to) {
            var link = comms.connect(to.member);
            try {
                link.ping(Any.getDefaultInstance());
                return null;
            } catch (StatusRuntimeException e) {
                return e;
            } finally {
                try {
                    link.close();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        }

        /** @return why the calls before failed */
        private Set<Status.Code> callUntilServed(Node to) throws Exception {
            var failures = new HashSet<Status.Code>();
            assertTrue(Utils.waitForCondition(20_000, 50, () -> {
                var failure = call(to);
                return failure == null || !failures.add(failure) && false;
            }), "failed: " + failures);
            return failures;
        }

        private long keys() {
            return member.getEvent().getSequenceNumber().longValue();
        }

        private void rotate(int times) {
            var before = certificate.get();
            for (int i = 0; i < times; i++) {
                if (i % 7 == 0) {
                    member.getIdentifier().seal(InteractionSpecification.newBuilder());
                }
                member.getIdentifier().rotate();
            }
            assertTrue(Utils.waitForCondition(10_000, () -> certificate.get() != before));
        }
    }

    private static class Service implements TestItService {
        private final Member        member;
        private final AtomicInteger served;

        private Service(Member member, AtomicInteger served) {
            this.member = member;
            this.served = served;
        }

        @Override
        public void close() {
        }

        @Override
        public Member getMember() {
            return member;
        }

        @Override
        public Any ping(Any request) {
            served.incrementAndGet();
            return Any.getDefaultInstance();
        }
    }
}
