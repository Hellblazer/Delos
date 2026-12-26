/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.archipelago;

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.impl.SigningMemberImpl;
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.test.proto.TestItGrpc;
import com.hellblazer.delos.test.proto.TestItGrpc.TestItBlockingStub;
import com.hellblazer.delos.test.proto.TestItGrpc.TestItImplBase;
import com.hellblazer.delos.utils.Utils;
import io.grpc.stub.StreamObserver;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import com.netflix.concurrency.limits.limit.FixedLimit;
import io.grpc.Status;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * @author hal.hildebrand
 */
public class LocalServerTest {
    private final TestItService local = new TestItService() {

        @Override
        public void close() throws IOException {
        }

        @Override
        public Member getMember() {
            return null;
        }

        @Override
        public Any ping(Any request) {
            return null;
        }
    };

    @Test
    public void smokin() throws Exception {
        final var memberA = new SigningMemberImpl(Utils.getMember(0), ULong.MIN);
        final var memberB = new SigningMemberImpl(Utils.getMember(1), ULong.MIN);
        final var ctxA = DigestAlgorithm.DEFAULT.getOrigin().prefix(0x666);
        final var prefix = UUID.randomUUID().toString();

        RouterSupplier serverA = new LocalServer(prefix, memberA);
        var routerA = serverA.router(ServerConnectionCache.newBuilder());

        CommonCommunications<TestItService, TestIt> commsA = routerA.create(memberA, ctxA, new ServerA(), "A",
                                                                            r -> new Server(r),
                                                                            c -> new TestItClient(c), local);

        RouterSupplier serverB = new LocalServer(prefix, memberB);
        var routerB = serverB.router(ServerConnectionCache.newBuilder());

        CommonCommunications<TestItService, TestIt> commsA_B = routerB.create(memberB, ctxA, new ServerB(), "B",
                                                                              r -> new Server(r),
                                                                              c -> new TestItClient(c), local);

        routerA.start();
        routerB.start();

        var clientA = commsA.connect(memberB);

        var resultA = clientA.ping(Any.getDefaultInstance());
        assertNotNull(resultA);
        assertEquals("Hello Server B", resultA.unpack(ByteMessage.class).getContents().toStringUtf8());

        var clientB = commsA_B.connect(memberA);
        var resultB = clientB.ping(Any.getDefaultInstance());
        assertNotNull(resultB);
        assertEquals("Hello Server A", resultB.unpack(ByteMessage.class).getContents().toStringUtf8());

        routerA.close(Duration.ofSeconds(0));
        routerB.close(Duration.ofSeconds(0));
    }

    @Test
    public void slowAnswersDoNotLowerTheLimit() {
        var limit = RouterImpl.defaultServerLimit();
        for (int i = 0; i < 100; i++) {
            limit.onSample(0, TimeUnit.SECONDS.toNanos(5), 100, i % 2 == 0);
        }
        assertEquals(RouterImpl.MAX_CALLS, limit.getLimit());
    }

    @Test
    public void eachCallerHasItsOwnLimit() throws Exception {
        var a = new SigningMemberImpl(Utils.getMember(0), ULong.MIN);
        var b = new SigningMemberImpl(Utils.getMember(1), ULong.MIN);
        var c = new SigningMemberImpl(Utils.getMember(2), ULong.MIN);
        var context = DigestAlgorithm.DEFAULT.getOrigin().prefix(0x666);
        var prefix = UUID.randomUUID().toString();
        var waiting = new Semaphore(0);
        var answer = new CountDownLatch(1);
        TestIt slow = (_, observer) -> {
            waiting.release();
            try {
                answer.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            observer.onNext(Any.getDefaultInstance());
            observer.onCompleted();
        };
        var routers = new ArrayList<Router>();
        var comms = new ArrayList<CommonCommunications<TestItService, TestIt>>();
        for (var member : List.of(a, b, c)) {
            var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder(), () -> FixedLimit.of(1),
                                                                null);
            comms.add(router.create(member, context, slow, "slow", Server::new, TestItClient::new, local));
            routers.add(router);
            router.start();
        }
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var first = callers.submit(() -> comms.get(0).connect(b).ping(Any.getDefaultInstance()));
                assertTrue(waiting.tryAcquire(10, TimeUnit.SECONDS));
                var second = callers.submit(() -> comms.get(0).connect(b).ping(Any.getDefaultInstance()));
                var refused = assertThrows(ExecutionException.class, () -> second.get(10, TimeUnit.SECONDS));
                assertEquals(Status.Code.RESOURCE_EXHAUSTED, Status.fromThrowable(refused).getCode());
                var other = callers.submit(() -> comms.get(2).connect(b).ping(Any.getDefaultInstance()));
                assertTrue(waiting.tryAcquire(10, TimeUnit.SECONDS), "the calls of another are counted");
                answer.countDown();
                assertNotNull(first.get(10, TimeUnit.SECONDS));
                assertNotNull(other.get(10, TimeUnit.SECONDS));
            } finally {
                answer.countDown();
            }
        } finally {
            routers.forEach(r -> r.close(Duration.ofSeconds(0)));
        }
    }

    public interface TestIt {
        void ping(Any request, StreamObserver<Any> responseObserver);
    }

    public interface TestItService extends Link {
        Any ping(Any request);
    }

    public static class Server extends TestItImplBase {
        private final RoutableService<TestIt> router;

        public Server(RoutableService<TestIt> router) {
            this.router = router;
        }

        @Override
        public void ping(Any request, StreamObserver<Any> responseObserver) {
            router.evaluate(responseObserver, (t, token) -> t.ping(request, responseObserver));
        }
    }

    public static class TestItClient implements TestItService {
        private final TestItBlockingStub   client;
        private final ManagedServerChannel connection;

        public TestItClient(ManagedServerChannel c) {
            this.connection = c;
            client = c.wrap(TestItGrpc.newBlockingStub(c));
        }

        @Override
        public void close() throws IOException {
            connection.release();
        }

        @Override
        public Member getMember() {
            return connection.getMember();
        }

        @Override
        public Any ping(Any request) {
            return client.ping(request);
        }
    }

    public class ServerA implements TestIt {
        @Override
        public void ping(Any request, StreamObserver<Any> responseObserver) {
            responseObserver.onNext(
            Any.pack(ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("Hello Server A")).build()));
            responseObserver.onCompleted();
        }
    }

    public class ServerB implements TestIt {
        @Override
        public void ping(Any request, StreamObserver<Any> responseObserver) {
            responseObserver.onNext(
            Any.pack(ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("Hello Server B")).build()));
            responseObserver.onCompleted();
        }
    }
}
