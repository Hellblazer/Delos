/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.archipelago;

import com.google.protobuf.Any;
import com.hellblazer.delos.comm.grpc.ClientContextSupplier;
import com.hellblazer.delos.comm.grpc.ServerContextSupplier;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.ssl.CertificateValidator;
import com.hellblazer.delos.cryptography.cert.CertificateWithPrivateKey;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.impl.SigningMemberImpl;
import com.hellblazer.delos.ring.ServerImpl;
import com.hellblazer.delos.ring.ServiceImpl;
import com.hellblazer.delos.ring.TestItClient;
import com.hellblazer.delos.ring.TestItService;
import com.hellblazer.delos.utils.Utils;
import com.netflix.concurrency.limits.Limit;
import com.netflix.concurrency.limits.limit.FixedLimit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContext;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.security.Provider;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A connection to a member is only used if the server answering it holds that member's certificate
 *
 * @author hal.hildebrand
 */
public class MtlsPeerIdentityTest {
    private volatile CertificateValidator validator = CertificateValidator.NONE;


    private final Map<Digest, SocketAddress> addresses = new HashMap<>();
    private final Digest                     context   = DigestAlgorithm.DEFAULT.getOrigin();
    private final List<Router>               routers   = new ArrayList<>();
    /** The calls are answered once this is down */
    private volatile CountDownLatch          answer    = new CountDownLatch(0);
    private ExecutorService                  executor;
    private Supplier<Limit>                  limit     = RouterImpl::defaultServerLimit;
    private volatile CountDownLatch          waiting   = new CountDownLatch(0);

    @AfterEach
    public void after() {
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
    }

    @Test
    public void onlyTheDialedMemberIsAccepted() {
        var certA = Utils.getMember(0);
        var certB = Utils.getMember(1);
        var certC = Utils.getMember(2);
        var a = new SigningMemberImpl(certA, ULong.MIN);
        var b = new SigningMemberImpl(certB, ULong.MIN);
        var c = new SigningMemberImpl(certC, ULong.MIN);
        var d = new SigningMemberImpl(Utils.getMember(3), ULong.MIN);
        var client = router(a, certA);
        router(b, certB);
        router(c, certC);
        addresses.put(d.getId(), addresses.get(c.getId())); // the address held for d is answered by c

        var comms = client.create(a, context, new ServiceImpl(local(a), "a"), "test", ServerImpl::new,
                                  TestItClient::new, local(a));
        routers.forEach(Router::start);

        assertNotNull(comms.connect(b).ping(Any.getDefaultInstance()));

        var refused = assertThrows(StatusRuntimeException.class,
                                   () -> comms.connect(d).ping(Any.getDefaultInstance()));
        assertEquals(Status.Code.UNAVAILABLE, refused.getStatus().getCode());
    }

    /** The keys of the server were replaced, so a new connection has to show that it has the new ones */
    @Test
    public void aServerThatIsNotValidAnyMoreIsConnectedToAgain() {
        var certA = Utils.getMember(0);
        var certB = Utils.getMember(1);
        var replaced = new AtomicBoolean();
        var connections = new AtomicInteger();
        validator = new CertificateValidator() {
            @Override
            public void validateAgain(X509Certificate certificate) throws CertificateException {
                if (replaced.get() && certificate.equals(certB.getX509Certificate())) {
                    throw new CertificateException("replaced");
                }
            }

            @Override
            public void validateClient(X509Certificate[] chain) {
            }

            @Override
            public void validateServer(X509Certificate[] chain) {
                connections.incrementAndGet();
            }
        };
        var a = new SigningMemberImpl(certA, ULong.MIN);
        var b = new SigningMemberImpl(certB, ULong.MIN);
        var client = router(a, certA);
        router(b, certB);
        var comms = client.create(a, context, new ServiceImpl(local(a), "a"), "test", ServerImpl::new,
                                  TestItClient::new, local(a));
        routers.forEach(Router::start);
        assertNotNull(comms.connect(b).ping(Any.getDefaultInstance()));
        assertNotNull(comms.connect(b).ping(Any.getDefaultInstance()));
        assertEquals(1, connections.get());

        replaced.set(true);
        assertNotNull(comms.connect(b).ping(Any.getDefaultInstance()));
        assertEquals(2, connections.get());
    }

    /** A quick answer before does not make the slow ones look like those of a server that has too much to do */
    @Test
    public void slowCallsAreNotRefusedAfterAQuickOne() throws Exception {
        var a = new SigningMemberImpl(Utils.getMember(0), ULong.MIN);
        var b = new SigningMemberImpl(Utils.getMember(1), ULong.MIN);
        var fromA = router(a, Utils.getMember(0)).create(a, context, new ServiceImpl(local(a), "a"), "calls",
                                                         ServerImpl::new, TestItClient::new, local(a));
        router(b, Utils.getMember(1));
        routers.forEach(Router::start);
        assertNotNull(fromA.connect(b).ping(Any.getDefaultInstance()));

        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < 3; round++) {
                waiting = new CountDownLatch(100);
                answer = new CountDownLatch(1);
                var calls = new ArrayList<CompletableFuture<Any>>();
                try {
                    for (int i = 0; i < 100; i++) {
                        calls.add(CompletableFuture.supplyAsync(() -> fromA.connect(b).ping(Any.getDefaultInstance()),
                                                                callers));
                    }
                    assertTrue(waiting.await(10, TimeUnit.SECONDS), waiting.getCount() + " of 100 calls did not arrive");
                    Thread.sleep(50);
                } finally {
                    answer.countDown();
                }
                for (var call : calls) {
                    assertNotNull(call.get(10, TimeUnit.SECONDS));
                }
            }
        }
    }

    /** The calls of one that are not answered yet do not keep the calls of another from being answered */
    @Test
    public void eachCallerHasItsOwnLimit() throws Exception {
        limit = () -> FixedLimit.of(2);
        var threads = new AtomicInteger();
        executor = Executors.newThreadPerTaskExecutor(r -> {
            threads.incrementAndGet();
            return Thread.ofVirtual().unstarted(r);
        });
        var a = new SigningMemberImpl(Utils.getMember(0), ULong.MIN);
        var b = new SigningMemberImpl(Utils.getMember(1), ULong.MIN);
        var c = new SigningMemberImpl(Utils.getMember(2), ULong.MIN);
        var fromA = router(a, Utils.getMember(0)).create(a, context, new ServiceImpl(local(a), "a"), "calls",
                                                         ServerImpl::new, TestItClient::new, local(a));
        router(b, Utils.getMember(1));
        var fromC = router(c, Utils.getMember(2)).create(c, context, new ServiceImpl(local(c), "c"), "calls",
                                                         ServerImpl::new, TestItClient::new, local(c));
        routers.forEach(Router::start);

        waiting = new CountDownLatch(2);
        answer = new CountDownLatch(1);
        var calls = new ArrayList<CompletableFuture<Any>>();
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int i = 0; i < 2; i++) {
                    calls.add(CompletableFuture.supplyAsync(() -> fromA.connect(b).ping(Any.getDefaultInstance()),
                                                            callers));
                }
                assertTrue(waiting.await(10, TimeUnit.SECONDS));
                var third = CompletableFuture.supplyAsync(() -> fromA.connect(b).ping(Any.getDefaultInstance()),
                                                          callers);
                var refused = assertThrows(ExecutionException.class, () -> third.get(10, TimeUnit.SECONDS));
                assertEquals(Status.Code.RESOURCE_EXHAUSTED, Status.fromThrowable(refused).getCode());

                waiting = new CountDownLatch(1);
                calls.add(CompletableFuture.supplyAsync(() -> fromC.connect(b).ping(Any.getDefaultInstance()),
                                                        callers));
                assertTrue(waiting.await(10, TimeUnit.SECONDS), "the calls of another are counted");
            } finally {
                answer.countDown();
            }
            for (var call : calls) {
                assertNotNull(call.get(10, TimeUnit.SECONDS));
            }
        }
        // the places are free again
        for (int i = 0; i < 5; i++) {
            assertNotNull(fromA.connect(b).ping(Any.getDefaultInstance()));
        }
        assertTrue(threads.get() > 0, "the executor is not used");
    }

    private TestItService local(Member member) {
        return new Service(member);
    }

    /** A port is free again until its router starts, so the system can name the same one twice */
    private InetSocketAddress freeAddress() {
        var address = new InetSocketAddress("localhost", Utils.allocatePort());
        while (addresses.containsValue(address)) {
            address = new InetSocketAddress("localhost", Utils.allocatePort());
        }
        return address;
    }

    private Router router(Member member, CertificateWithPrivateKey cert) {
        var address = freeAddress();
        addresses.put(member.getId(), address);
        var endpoints = new EndpointProvider() {
            @Override
            public SocketAddress addressFor(Member to) {
                return addresses.get(to.getId());
            }

            @Override
            public String getAlias() {
                return "node";
            }

            @Override
            public SocketAddress getBindAddress() {
                return address;
            }

            @Override
            public ClientAuth getClientAuth() {
                return ClientAuth.REQUIRE;
            }

            @Override
            public CertificateValidator getValidator() {
                return validator;
            }
        };
        ServerContextSupplier server = new ServerContextSupplier() {
            @Override
            public SslContext forServer(ClientAuth clientAuth, String alias, CertificateValidator validator,
                                        Provider provider) {
                return MtlsServer.forServer(clientAuth, alias, cert.getX509Certificate(), cert.getPrivateKey(),
                                            validator);
            }

            @Override
            public Digest getMemberId(X509Certificate key) {
                return Member.getMemberIdentifier(key);
            }
        };
        ClientContextSupplier client = (clientAuth, alias, validator, tlsVersion) -> MtlsServer.forClient(clientAuth,
                                                                                                          alias,
                                                                                                          cert.getX509Certificate(),
                                                                                                          cert.getPrivateKey(),
                                                                                                          validator);
        var router = new MtlsServer(member, endpoints, m -> client, server).router(ServerConnectionCache.newBuilder(), limit,
                                                                                      null, List.of(), null, executor);
        router.create(member, context, new ServiceImpl(local(member), "served"), "test", ServerImpl::new,
                      TestItClient::new, local(member));
        routers.add(router);
        return router;
    }

    private class Service implements TestItService {
        private final Member member;

        private Service(Member member) {
            this.member = member;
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
            waiting.countDown();
            try {
                answer.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return Any.getDefaultInstance();
        }
    }
}
