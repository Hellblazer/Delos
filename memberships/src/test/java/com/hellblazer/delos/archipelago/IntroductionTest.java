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
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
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
import com.hellblazer.delos.test.proto.TestItGrpc;
import com.hellblazer.delos.utils.Utils;
import io.grpc.*;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import io.netty.handler.ssl.ClientAuth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.Queue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import com.netflix.concurrency.limits.Limit;
import com.netflix.concurrency.limits.limit.FixedLimit;
import java.util.function.Supplier;
import io.grpc.netty.NettyChannelBuilder;
import java.util.function.Consumer;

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
    private       Supplier<Limit>      limit     = RouterImpl::defaultServerLimit;
    private       StreamObserver<KERL_> caller;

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

    /** Anyone can name a member in a certificate, and be at its address. The calls it makes with that take no place */
    @Test
    public void anIntroductionTakesNoPlace() throws Exception {
        limit = () -> FixedLimit.of(1);
        a.rotate(MANY);
        b.rotate(MANY);
        start();
        var channel = unchecked();
        var ends = new LinkedBlockingQueue<Status.Code>();
        hold(channel, 3, ends);
        // on the same connection, so the server has the others by then
        IntroductionGrpc.newBlockingStub(channel).events(EventsAfter.getDefaultInstance());
        a.callUntilServed(b); // it asks for the log of the server first
        assertFalse(ends.contains(Status.Code.RESOURCE_EXHAUSTED));
    }

    /** Anyone can open them, and no limit for callers counts them */
    @Test
    public void callsThatAskForNothingDoNotStayOpen() throws Exception {
        start();
        var channel = unchecked();
        var ends = new LinkedBlockingQueue<Status.Code>();
        hold(channel, 20, ends);
        for (int i = Introductions.MAX_ON_A_CONNECTION; i < 20; i++) {
            assertEquals(Status.Code.RESOURCE_EXHAUSTED, ends.poll(3, TimeUnit.SECONDS));
        }
        for (int i = 0; i < Introductions.MAX_ON_A_CONNECTION; i++) {
            assertEquals(Status.Code.DEADLINE_EXCEEDED, ends.poll(20, TimeUnit.SECONDS));
        }
        for (int i = 0; i < 2 * Introductions.MAX_ON_A_CONNECTION; i++) { // they have given up their places
            assertEquals(1, IntroductionGrpc.newBlockingStub(channel)
                                            .events(EventsAfter.getDefaultInstance())
                                            .getEventsCount());
        }
    }

    /** A connection of one that takes any server */
    private ManagedChannel unchecked() {
        var certificate = a.certificate.get();
        var channel = NettyChannelBuilder.forAddress(EndpointProvider.reify(endpoints.get(b.member.getId())))
                                         .sslContext(MtlsServer.forClient(ClientAuth.REQUIRE, "node",
                                                                          certificate.getX509Certificate(),
                                                                          certificate.getPrivateKey(),
                                                                          CertificateValidator.NONE))
                                         .build();
        channels.add(channel);
        return channel;
    }

    /** The headers of a call that streams are sent at once, and the request never */
    private static void hold(ManagedChannel channel, int calls, Queue<Status.Code> ends) {
        var method = IntroductionGrpc.getEventsMethod()
                                     .toBuilder()
                                     .setType(MethodDescriptor.MethodType.CLIENT_STREAMING)
                                     .build();
        for (int i = 0; i < calls; i++) {
            channel.newCall(method, CallOptions.DEFAULT).start(new ClientCall.Listener<>() {
                @Override
                public void onClose(Status status, Metadata trailers) {
                    ends.add(status.getCode());
                }
            }, new Metadata());
        }
    }

    @Test
    public void neitherKnowsTheOther() throws Exception {
        a.rotate(MANY);
        b.rotate(MANY);
        start();
        a.callUntilServed(b);
        assertNull(b.call(a), "both know each other now");
    }

    /** One of them was away for long. An answer has 100 events */
    @Test
    public void oneThatIsFarBehindGetsAllAtOnce() throws Exception {
        a.known.learn(b.member.getIdentifier().getIdentifier(), b.member.kerl());
        b.known.learn(a.member.getIdentifier().getIdentifier(), a.member.kerl());
        a.rotate(250);
        b.rotate(250);
        start();
        var unproven = a.failure(b);
        assertTrue(UnprovenException.isCauseOf(unproven));
        assertTrue(Utils.waitForCondition(20_000, 50, () -> {
            var failure = a.failure(b);
            assertTrue(failure == null || UnprovenException.isCauseOf(failure)
                       || failure.getStatus().getCode() == Status.Code.UNAUTHENTICATED, "accused: " + failure);
            return failure == null;
        }));
        var before = b.known.establishment(a.member.getIdentifier().getIdentifier());
        assertEquals(a.keys(), before.orElseThrow().sequenceNumber());
    }

    /** They have known each other, and both have rotated since */
    @Test
    public void bothAreBehind() throws Exception {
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

    /** That others do not answer is not the fault of the server */
    @Test
    public void aServerIsExcusedWhileTheOthersDoNotAnswer() throws Exception {
        b.rotate(MANY);
        a.verdict = Verdict.RETRY;
        start();
        assertFalse(Utils.waitForCondition(4_000, 50, () -> !UnprovenException.isCauseOf(a.failure(b))));
        assertTrue(a.compared.get() > 0);
        a.verdict = Verdict.TAKE;
        a.callUntilServed(b);
    }

    /** Each has the whole log verified, and those at one address share their places */
    @Test
    public void thereIsOneIntroductionAtATime() throws Exception {
        a.rotate(MANY);
        b.comparing = new CountDownLatch(1);
        start();
        assertFalse(Utils.waitForCondition(3_500, 50, () -> a.call(b) != Status.Code.UNAUTHENTICATED));
        assertEquals(1, b.compared.get());
        b.comparing.countDown();
        a.callUntilServed(b);
    }

    /** It may be reading a file, which an interrupt closes for all */
    @Test
    public void whoeverGoesAwayDoesNotInterruptTheWork() throws Exception {
        a.rotate(MANY);
        b.comparing = new CountDownLatch(1);
        start();
        var ends = new ArrayList<Consumer<StreamObserver<KERL_>>>();
        ends.add(StreamObserver::onCompleted);
        ends.add(answers -> answers.onError(new IllegalStateException("gone")));
        ends.add(answers -> {
            for (int i = 0; i < 5; i++) {
                answers.onNext(KERL_.getDefaultInstance());
            }
        });
        for (int i = 0; i < ends.size(); i++) {
            var expected = i + 1;
            introduce(a, a.member.kerl());
            assertTrue(Utils.waitForCondition(10_000, () -> b.compared.get() == expected));
            ends.get(i).accept(caller);
        }
        Thread.sleep(500); // for the messages to arrive
        b.comparing.countDown();
        assertTrue(Utils.waitForCondition(5_000, () -> b.finished.get() == ends.size()));
        assertEquals(0, b.interrupted.get());
    }

    /** The others can hear of a rotation before the member has made its new certificate */
    @Test
    public void nobodyIsAtFaultUntilTheNewCertificateIsThere() throws Exception {
        a.known.learn(b.member.getIdentifier().getIdentifier(), b.member.kerl());
        b.known.learn(a.member.getIdentifier().getIdentifier(), a.member.kerl());
        start();
        b.renewals = new ArrayList<>();
        b.certificate.get();
        b.member.getIdentifier().rotate();
        a.known.learn(b.member.getIdentifier().getIdentifier(), b.member.kerl());
        assertTrue(UnprovenException.isCauseOf(a.failure(b)), "the server would be accused");
        assertEquals(Status.Code.UNAUTHENTICATED, b.call(a), "the server would be accused");
        assertEquals(0, a.served.get() + b.served.get());

        b.renewals.forEach(Runnable::run);
        a.callUntilServed(b);
        b.callUntilServed(a);
    }

    @Test
    public void aServerIsNotExcusedWithoutAnEnd() throws Exception {
        var server = b.member.getId();
        var introductions = new Introductions(a.member, a.known, CertificateValidator.NONE, Duration.ofMillis(300));
        assertTrue(introductions.isExcused(server));
        Thread.sleep(400);
        assertFalse(introductions.isExcused(server));
        introductions.proven(server);
        assertTrue(introductions.isExcused(server), "it was good meanwhile");
    }

    /** It could fill the memory of the caller */
    @Test
    public void aServerThatDoesNotReadGetsNoMoreAnswers() throws Exception {
        var asked = new AtomicInteger();
        var service = new IntroductionGrpc.IntroductionImplBase() {
            @Override
            public StreamObserver<KERL_> introduce(StreamObserver<EventsAfter> asks) {
                ((ServerCallStreamObserver<EventsAfter>) asks).disableAutoRequest();
                for (int i = 0; i < 500; i++) {
                    asks.onNext(EventsAfter.getDefaultInstance());
                }
                return new StreamObserver<>() {
                    @Override
                    public void onNext(KERL_ value) {
                    }

                    @Override
                    public void onError(Throwable t) {
                    }

                    @Override
                    public void onCompleted() {
                    }
                };
            }
        };
        var name = "introduction-" + System.nanoTime();
        var server = InProcessServerBuilder.forName(name).addService(service).intercept(new ServerInterceptor() {
            @Override
            public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                               ServerCallHandler<Q, R> next) {
                if (Introductions.isIntroduction(call.getMethodDescriptor())) {
                    return next.startCall(call, headers);
                }
                var trailers = new Metadata();
                trailers.put(Introductions.UNPROVEN, "");
                call.close(Status.UNAUTHENTICATED, trailers);
                return new ServerCall.Listener<>() {
                };
            }
        }).addService(TestItGrpc.bindService(new TestItGrpc.TestItImplBase() {
        })).build().start();
        var channel = InProcessChannelBuilder.forName(name).intercept(new ClientInterceptor() {
            @Override
            public <Q, R> ClientCall<Q, R> interceptCall(MethodDescriptor<Q, R> method, CallOptions options,
                                                         Channel next) {
                return new ForwardingClientCall.SimpleForwardingClientCall<>(next.newCall(method, options)) {
                    @Override
                    public void sendMessage(Q message) {
                        if (Introductions.isIntroduction(method)) {
                            asked.incrementAndGet();
                        }
                        super.sendMessage(message);
                    }
                };
            }
        }).build();
        channels.add(channel);
        try {
            var introductions = new Introductions(a.member, a.known, CertificateValidator.NONE);
            var ping = TestItGrpc.newBlockingStub(ClientInterceptors.intercept(channel, introductions.introducing()));
            assertThrows(StatusRuntimeException.class, () -> ping.ping(Any.getDefaultInstance()));
            assertTrue(Utils.waitForCondition(5_000, () -> asked.get() > 0));
            Thread.sleep(500);
            assertTrue(asked.get() < 10, "answers: " + asked.get());
        } finally {
            server.shutdownNow();
        }
    }

    /** From elsewhere, while others of one site have taken all the places and say nothing */
    @Test
    public void aNewcomerNeedNotWaitForThoseThatAreSilent() throws Exception {
        a.rotate(MANY);
        var introductions = new Introductions(b.member, b.known, CertificateValidator.NONE);
        var silent = new ArrayList<Asked>();
        for (int i = 0; i < Introductions.MAX_AT_ONCE; i++) {
            silent.add(new Asked(introductions, "10.0.0." + i, null));
        }
        assertTrue(Utils.waitForCondition(4_000, () -> silent.stream().allMatch(s -> s.asked.get() > 0)));

        assertEquals(Status.Code.RESOURCE_EXHAUSTED,
                     new Asked(introductions, "10.0.0.99", null).end.get(2, TimeUnit.SECONDS));
        assertEquals(Status.Code.OK,
                     new Asked(introductions, "10.0.1.1", a.member.kerl()).end.get(4, TimeUnit.SECONDS));
        assertEquals(Status.Code.RESOURCE_EXHAUSTED, silent.getLast().end.get(2, TimeUnit.SECONDS));
        assertEquals(1, silent.stream().filter(s -> s.end.isDone()).count());
    }

    /** Their threads would go on, and there would be more of them than places */
    @Test
    public void thoseWhoseLogsAreAtWorkKeepTheirPlaces() throws Exception {
        b.comparing = new CountDownLatch(1);
        var introductions = new Introductions(b.member, b.known, CertificateValidator.NONE);
        var working = new ArrayList<Asked>();
        for (int i = 0; i < Introductions.MAX_AT_ONCE; i++) {
            working.add(new Asked(introductions, "10.0.0." + i, a.member.kerl()));
        }
        assertTrue(Utils.waitForCondition(10_000, () -> b.compared.get() == Introductions.MAX_AT_ONCE));
        assertEquals(Status.Code.RESOURCE_EXHAUSTED,
                     new Asked(introductions, "10.0.1.1", null).end.get(2, TimeUnit.SECONDS));
        b.comparing.countDown();
        for (var one : working) {
            assertEquals(Status.Code.OK, one.end.get(10, TimeUnit.SECONDS));
        }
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
        caller = IntroductionGrpc.newStub(channel).introduce(new StreamObserver<>() {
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
        });
        answers.complete(caller);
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

    /** An introduction with the certificate of the one, from an address of choice */
    private class Asked implements StreamObserver<EventsAfter> {
        private final KERL_                                    answer;
        private final CompletableFuture<StreamObserver<KERL_>> answers = new CompletableFuture<>();
        private final AtomicInteger                            asked   = new AtomicInteger();
        private final CompletableFuture<Status.Code>           end     = new CompletableFuture<>();

        private Asked(Introductions introductions, String address, KERL_ answer) throws Exception {
            this.answer = answer;
            Context.current()
                   .withValues(Introductions.CALLER, a.certificate.get().getX509Certificate(), Introductions.ADDRESS,
                               (SocketAddress) new InetSocketAddress(InetAddress.getByName(address), 1))
                   .run(() -> answers.complete(introductions.introduce(this)));
        }

        @Override
        public void onNext(EventsAfter ask) {
            asked.incrementAndGet();
            if (answer != null) {
                answers.thenAccept(s -> s.onNext(ask.hasAfter() ? KERL_.getDefaultInstance() : answer));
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
    }

    private class Node {
        private final MemberCertificate                                                certificate;
        private final RouterImpl.CommonCommunications<TestItService, TestIt>      comms;
        private final AtomicInteger                                                    compared = new AtomicInteger();
        private volatile CountDownLatch                                                comparing;
        private final AtomicInteger                                                    finished = new AtomicInteger();
        private final AtomicInteger                                                    interrupted = new AtomicInteger();
        private final KnownKeys                                                        known;
        private final ControlledIdentifierMember                                       member;
        private final Router                                                           router;
        private volatile List<Runnable>                                                renewals;
        private final AtomicInteger                                                    served   = new AtomicInteger();
        private volatile Verdict                                                       verdict  = Verdict.TAKE;

        private Node(int seed) throws Exception {
            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 4, 3, (byte) seed });
            member = new ControlledIdentifierMember(
            new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier());
            certificate = new MemberCertificate(member, Duration.ofDays(1), SignatureAlgorithm.DEFAULT, Clock.systemUTC(),
                                                renewal -> {
                                                    if (renewals == null) {
                                                        Thread.startVirtualThread(renewal);
                                                    } else {
                                                        renewals.add(renewal);
                                                    }
                                                });
            known = new KnownKeys(new MemKERL(DigestAlgorithm.DEFAULT), (_, _) -> {
                compared.incrementAndGet();
                if (comparing != null) {
                    try {
                        comparing.await();
                    } catch (InterruptedException e) {
                        interrupted.incrementAndGet();
                    }
                }
                finished.incrementAndGet();
                return verdict;
            });
            var endpoint = EndpointProvider.allocatePort();
            endpoints.put(member.getId(), endpoint);
            router = new MtlsServer(member, new StandardEpProvider(endpoint, ClientAuth.REQUIRE,
                                                                   new StereotomyValidator(known),
                                                                   m -> endpoints.get(m.getId())), certificate,
                                    known).router(ServerConnectionCache.newBuilder(), () -> limit.get(), null);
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
