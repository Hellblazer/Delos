/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.archipelago;

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.impl.SigningMemberImpl;
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.test.proto.TestItGrpc;
import com.hellblazer.delos.test.proto.TestItGrpc.TestItBlockingStub;
import com.hellblazer.delos.test.proto.TestItGrpc.TestItImplBase;
import com.hellblazer.delos.utils.Utils;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class RouterTest {
    @Test
    public void smokin() throws Exception {
        var local = new TestItService() {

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
        var serverMember = new SigningMemberImpl(Utils.getMember(0), ULong.MIN);
        final var name = UUID.randomUUID().toString();

        var serverBuilder = InProcessServerBuilder.forName(name);
        var cacheBuilder = ServerConnectionCache.newBuilder()
                                                .setFactory(to -> InProcessChannelBuilder.forName(name).build());
        var router = new RouterImpl(serverMember, serverBuilder, cacheBuilder, null);
        final var ctxA = DigestAlgorithm.DEFAULT.getOrigin().prefix(0x666);
        RouterImpl.CommonCommunications<TestItService, TestIt> commsA = router.create(serverMember, ctxA, new ServerA(),
                                                                                      "A", r -> new Server(r),
                                                                                      c -> new TestItClient(c), local);

        final var ctxB = DigestAlgorithm.DEFAULT.getLast().prefix(0x666);
        RouterImpl.CommonCommunications<TestItService, TestIt> commsB = router.create(serverMember, ctxB, new ServerB(),
                                                                                      "A", r -> new Server(r),
                                                                                      c -> new TestItClient(c), local);

        router.start();

        var clientA = commsA.connect(new SigningMemberImpl(Utils.getMember(1), ULong.MIN));

        var resultA = clientA.ping(Any.getDefaultInstance());
        assertNotNull(resultA);
        var msg = resultA.unpack(ByteMessage.class);
        assertEquals("Hello Server A", msg.getContents().toStringUtf8());

        var clientB = commsB.connect(new SigningMemberImpl(Utils.getMember(2), ULong.MIN));
        var resultB = clientB.ping(Any.getDefaultInstance());
        assertNotNull(resultB);
        msg = resultB.unpack(ByteMessage.class);
        assertEquals("Hello Server B", msg.getContents().toStringUtf8());

        router.close(Duration.ofSeconds(0));
    }

    /** A call that is never answered has no deadline here, so only the end of a router ends it */
    @Test
    public void closingEndsTheCallsUnderWay() throws Exception {
        var ctx = DigestAlgorithm.DEFAULT.getOrigin().prefix(0x666);
        for (var closesCaller : List.of(true, false)) {
            var asked = new CountDownLatch(1);
            var name = UUID.randomUUID().toString();
            var silent = router(0, name, name);
            silent.create(new SigningMemberImpl(Utils.getMember(0), ULong.MIN), ctx, (request, observer) -> asked.countDown(),
                          "A", Server::new, TestItClient::new, null);
            var caller = router(1, UUID.randomUUID().toString(), name);
            RouterImpl.CommonCommunications<TestItService, TestIt> comms = caller.create(
            new SigningMemberImpl(Utils.getMember(1), ULong.MIN), ctx, (request, observer) -> {
            }, "A", Server::new, TestItClient::new, null);
            silent.start();
            caller.start();
            try {
                var client = comms.connect(new SigningMemberImpl(Utils.getMember(0), ULong.MIN));
                var call = new FutureTask<>(() -> client.ping(Any.getDefaultInstance()));
                Thread.ofVirtual().start(call);
                assertTrue(asked.await(10, TimeUnit.SECONDS));

                (closesCaller ? caller : silent).close(Duration.ofMillis(10));
                var failed = assertThrows(ExecutionException.class, () -> call.get(10, TimeUnit.SECONDS));
                assertInstanceOf(StatusRuntimeException.class, failed.getCause());
            } finally {
                caller.close(Duration.ZERO);
                silent.close(Duration.ZERO);
            }
        }
    }

    private static RouterImpl router(int member, String name, String peer) {
        return new RouterImpl(new SigningMemberImpl(Utils.getMember(member), ULong.MIN),
                              InProcessServerBuilder.forName(name),
                              ServerConnectionCache.newBuilder()
                                                   .setFactory(to -> InProcessChannelBuilder.forName(peer).build()),
                              null);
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
            router.evaluate(responseObserver, t -> t.ping(request, responseObserver));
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
