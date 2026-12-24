package com.hellblazer.delos.archipelago;

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.macasaet.fernet.Key;
import com.macasaet.fernet.StringValidator;
import com.macasaet.fernet.Token;
import com.hellblazer.delos.archipelago.client.FernetCallCredentials;
import com.hellblazer.delos.archipelago.server.FernetServerInterceptor;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.impl.SigningMemberImpl;
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.test.proto.TestItGrpc;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Collections;
import java.util.UUID;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Test Token Auth via Fernet Tokens
 *
 * @author hal.hildebrand
 **/
public class FernetTest {
    public static final String        HELLO_WORLD = "Hello, world!";
    private final       TestItService local       = new TestItService() {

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
    private             Token         token;
    private             Key           key;

    @BeforeEach
    public void before() {
        final SecureRandom deterministicRandom = new SecureRandom() {
            private static final long serialVersionUID = 3075400891983079965L;

            public void nextBytes(final byte[] bytes) {
                for (int i = bytes.length; --i >= 0; bytes[i] = 1)
                    ;
            }
        };
        key = Key.generateKey(deterministicRandom);

        token = Token.generate(deterministicRandom, key, HELLO_WORLD);
    }

    @Test
    public void smokin() throws Exception {
        var creds = FernetCallCredentials.blocking(() -> token);
        final var memberA = new SigningMemberImpl(Utils.getMember(0), ULong.MIN);
        final var memberB = new SigningMemberImpl(Utils.getMember(1), ULong.MIN);
        final var ctxA = DigestAlgorithm.DEFAULT.getOrigin().prefix(0x666);
        final var prefix = UUID.randomUUID().toString();
        Predicate<FernetServerInterceptor.HashedToken> validator = t -> {
            assertNotNull(t, "Token is null");
            var result = token.validateAndDecrypt(key, new StringValidator() {
            });
            return result.equals(HELLO_WORLD);
        };

        RouterSupplier serverA = new LocalServer(prefix, memberA);
        var routerA = serverA.router(ServerConnectionCache.newBuilder().setCredentials(creds),
                                     () -> RouterImpl.defaultServerLimit(), null,
                                     Collections.singletonList(new FernetServerInterceptor()), validator);
        RouterImpl.CommonCommunications<TestItService, TestIt> commsA = routerA.create(memberA, ctxA, new ServerA(),
                                                                                       "A", r -> new Server(r),
                                                                                       c -> new TestItClient(c), local);

        RouterSupplier serverB = new LocalServer(prefix, memberB);
        var routerB = serverB.router(ServerConnectionCache.newBuilder().setCredentials(creds),
                                     () -> RouterImpl.defaultServerLimit(), null,
                                     Collections.singletonList(new FernetServerInterceptor()));

        RouterImpl.CommonCommunications<TestItService, TestIt> commsA_B = routerB.create(memberB, ctxA, new ServerB(),
                                                                                         "B", r -> new Server(r),
                                                                                         c -> new TestItClient(c),
                                                                                         local, validator);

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

    /** A service registered again with no validator of its own is still held to the router's */
    @Test
    public void registeringWithoutAValidatorKeepsTheRoutersValidator() throws Exception {
        final var memberA = new SigningMemberImpl(Utils.getMember(0), ULong.MIN);
        final var memberB = new SigningMemberImpl(Utils.getMember(1), ULong.MIN);
        final var context = DigestAlgorithm.DEFAULT.getOrigin().prefix(0x666);
        final var prefix = UUID.randomUUID().toString();

        var routerA = new LocalServer(prefix, memberA).router(ServerConnectionCache.newBuilder(),
                                                              () -> RouterImpl.defaultServerLimit(), null,
                                                              Collections.singletonList(new FernetServerInterceptor()),
                                                              _ -> false);
        var routerB = new LocalServer(prefix, memberB).router(
        ServerConnectionCache.newBuilder().setCredentials(FernetCallCredentials.blocking(() -> token)));
        try {
            RouterImpl.CommonCommunications<TestItService, TestIt> commsA = routerA.create(memberA, context,
                                                                                           new ServerA(), "A",
                                                                                           r -> new Server(r),
                                                                                           c -> new TestItClient(c),
                                                                                           local);
            commsA.register(context, new ServerA(), null);
            RouterImpl.CommonCommunications<TestItService, TestIt> commsB = routerB.create(memberB, context,
                                                                                           new ServerB(), "A",
                                                                                           r -> new Server(r),
                                                                                           c -> new TestItClient(c),
                                                                                           local);
            routerA.start();
            routerB.start();

            var refused = assertThrows(StatusRuntimeException.class,
                                       () -> commsB.connect(memberA).ping(Any.getDefaultInstance()));
            assertEquals(Status.Code.UNAUTHENTICATED, refused.getStatus().getCode());
        } finally {
            routerA.close(Duration.ofSeconds(0));
            routerB.close(Duration.ofSeconds(0));
        }
    }

    public interface TestIt {
        void ping(Any request, StreamObserver<Any> responseObserver);
    }

    public interface TestItService extends Link {
        Any ping(Any request);
    }

    public static class Server extends TestItGrpc.TestItImplBase {
        private final RoutableService<TestIt> router;

        public Server(RoutableService<TestIt> router) {
            this.router = router;
        }

        @Override
        public void ping(Any request, StreamObserver<Any> responseObserver) {
            router.evaluate(responseObserver, (t, token) -> {
                assertNotNull(token, "No token!");
                t.ping(request, responseObserver);
            });
        }
    }

    public static class TestItClient implements TestItService {
        private final TestItGrpc.TestItBlockingStub client;
        private final ManagedServerChannel          connection;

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
