/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.archipelago;

import com.hellblazer.delos.archipelago.proto.EventsAfter;
import com.hellblazer.delos.archipelago.proto.IntroductionGrpc;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.ssl.CertificateValidator;
import com.hellblazer.delos.cryptography.ssl.UnprovenException;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.FirstSight;
import com.hellblazer.delos.stereotomy.Stereotomy;
import com.hellblazer.delos.stereotomy.StereotomyValidator;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import io.grpc.*;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Members give each other their key event logs, where a certificate does not show enough of it. The log proves itself,
 * so it can be taken from a peer that is not proven yet.
 * <p>
 * Whoever makes a certificate can name any identifier in it. So nothing here is limited by the identifier: a stranger
 * could keep the member out that has it.
 *
 * @author hal.hildebrand
 */
class Introductions extends IntroductionGrpc.IntroductionImplBase {
    /** Why a call was refused: the caller has to introduce itself */
    static final  Metadata.Key<String> UNPROVEN = Metadata.Key.of("delos-unproven", Metadata.ASCII_STRING_MARSHALLER);
    static final  int                  MAX_FROM_ONE_ADDRESS = 8;
    static final  int                  MAX_AT_ONCE          = 32;
    /** Requests for the log of this member that one connection may have open */
    static final  int                  MAX_ON_A_CONNECTION  = 8;
    private static final Logger        log      = LoggerFactory.getLogger(Introductions.class);
    private static final int           EVENTS   = 100;
    private static final Duration      ANSWER   = Duration.ofSeconds(5);
    private static final Duration      ALL      = Duration.ofSeconds(30);
    private static final long          PAUSE    = Duration.ofSeconds(1).toNanos();

    /** The server call has these from the connection */
    static final Context.Key<X509Certificate> CALLER  = Context.key("introduction.certificate");
    static final Context.Key<SocketAddress>   ADDRESS = Context.key("introduction.address");

    private final Map<Object, Integer>       underWay = new HashMap<>(); // by address, guarded by itself
    private final Duration                   excuse;
    private final ControlledIdentifierMember member;
    private final Map<Digest, Attempt>       servers  = new ConcurrentHashMap<>();
    private final CertificateValidator       validator;
    private final Verifiers                  verifiers;
    private       int                        all; // guarded by underWay
    private volatile boolean                 closed;
    private volatile Own                     own;

    Introductions(ControlledIdentifierMember member, Verifiers verifiers, CertificateValidator validator) {
        this(member, verifiers, validator, ALL);
    }

    /** @param excuse - how long a server is waited for that has not shown a good certificate */
    Introductions(ControlledIdentifierMember member, Verifiers verifiers, CertificateValidator validator,
                  Duration excuse) {
        this.excuse = excuse;
        this.member = member;
        this.verifiers = verifiers;
        this.validator = validator;
    }

    static boolean isIntroduction(MethodDescriptor<?, ?> method) {
        return IntroductionGrpc.SERVICE_NAME.equals(method.getServiceName());
    }

    /** Anyone can call this, and no limit for callers counts it. So a call that asks for nothing does not stay open */
    ServerServiceDefinition service() {
        return ServerInterceptors.intercept(this, new Bounds());
    }

    /** Those that are under way end at their next question */
    void close() {
        closed = true;
    }

    @Override
    public void events(EventsAfter request, StreamObserver<KERL_> responseObserver) {
        responseObserver.onNext(ownAfter(request));
        responseObserver.onCompleted();
    }

    /** The server asks for what it does not have, until it knows the current keys of the caller or has all */
    @Override
    public StreamObserver<KERL_> introduce(StreamObserver<EventsAfter> asks) {
        var certificate = CALLER.get();
        var address = network(ADDRESS.get());
        var answers = new Answers(asks);
        if (certificate == null || !enter(address)) {
            asks.onError((certificate == null ? Status.UNAUTHENTICATED : Status.RESOURCE_EXHAUSTED).asRuntimeException());
            return answers;
        }
        Thread.startVirtualThread(() -> {
            try {
                var verdict = meet(certificate, answers::to);
                if (verdict == FirstSight.Verdict.TAKE) {
                    validator.validateClient(new X509Certificate[] { certificate });
                    asks.onCompleted();
                } else {
                    asks.onError((verdict == FirstSight.Verdict.RETRY ? Status.UNAVAILABLE : Status.PERMISSION_DENIED)
                                 .asRuntimeException());
                }
            } catch (CertificateException e) {
                refuse(asks, Status.PERMISSION_DENIED.withDescription("The log does not lead to the certificate"));
            } catch (RuntimeException e) {
                log.debug("No introduction on: {}", member.getId(), e);
                refuse(asks, Status.fromThrowable(e));
            } finally {
                leave(address);
            }
        });
        return answers;
    }

    /** Whoever has one address of IPv6 has all of its network */
    static Object network(SocketAddress address) {
        if (!(address instanceof InetSocketAddress inet)) {
            return "local";
        }
        return inet.getAddress() instanceof Inet6Address six ? ByteBuffer.wrap(six.getAddress()).getLong()
                                                             : inet.getAddress();
    }

    /** Introduces this member on the connection when the server has refused a call because it is not proven there */
    ClientInterceptor introducing() {
        var pause = new Pause();
        return new ClientInterceptor() {
            @Override
            public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(MethodDescriptor<ReqT, RespT> method,
                                                                       CallOptions options, Channel next) {
                var call = next.newCall(method, options);
                if (isIntroduction(method)) {
                    return call;
                }
                return new ForwardingClientCall.SimpleForwardingClientCall<>(call) {
                    @Override
                    public void start(Listener<RespT> listener, Metadata headers) {
                        super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(listener) {
                            @Override
                            public void onClose(Status status, Metadata trailers) {
                                if (status.getCode() == Status.Code.UNAUTHENTICATED && trailers.containsKey(UNPROVEN)) {
                                    if (pause.start()) {
                                        introduceTo(next, pause::end);
                                    }
                                }
                                super.onClose(status, trailers);
                            }
                        }, headers);
                    }
                };
            }
        };
    }

    /**
     * Get the log of a server that is not proven. The connection for which this is asked fails, and the one after it is
     * good once the log is here.
     *
     * @param connect - a connection that takes the certificate of the server as it is
     * @return false if that was tried for this server before, and did not help. Or if the others that are asked about it
     * have not answered for long
     */
    boolean fetch(Digest server, X509Certificate certificate, Function<CertificateValidator, MtlsClient> connect) {
        var attempt = servers.computeIfAbsent(server, _ -> new Attempt());
        if (attempt.start()) {
            Thread.startVirtualThread(() -> {
                var verdict = FirstSight.Verdict.REFUSE;
                try {
                    verdict = get(certificate, connect);
                } catch (RuntimeException e) {
                    log.debug("Cannot get the log of: {} on: {}", server, member.getId(), e);
                } finally {
                    if (verdict == FirstSight.Verdict.TAKE) {
                        servers.remove(server, attempt);
                    }
                    attempt.end(verdict == FirstSight.Verdict.REFUSE);
                }
            });
        }
        return attempt.isExcused(excuse);
    }

    /** The server may show another certificate soon. It is not waited for without an end */
    boolean isExcused(Digest server) {
        return servers.computeIfAbsent(server, _ -> new Attempt()).isExcused(excuse);
    }

    /** What was tried before says nothing about the next time */
    void proven(Digest server) {
        servers.remove(server);
    }

    private FirstSight.Verdict get(X509Certificate certificate, Function<CertificateValidator, MtlsClient> connect) {
        var client = connect.apply(new CertificateValidator() {
            @Override
            public void validateClient(X509Certificate[] chain) throws CertificateException {
                throw new CertificateException();
            }

            @Override
            public void validateServer(X509Certificate[] chain) throws CertificateException {
                if (!chain[0].getPublicKey().equals(certificate.getPublicKey())) {
                    throw new CertificateException("Another certificate than the one to prove");
                }
            }
        });
        var end = Deadline.after(ALL.toNanos(), TimeUnit.NANOSECONDS);
        try {
            var verdict = meet(certificate, after -> {
                open();
                return IntroductionGrpc.newBlockingStub(client.getChannel()).withDeadline(end).events(asked(after));
            });
            if (verdict == FirstSight.Verdict.TAKE) {
                validator.validateServer(new X509Certificate[] { certificate });
            }
            return verdict;
        } catch (CertificateException e) {
            return FirstSight.Verdict.REFUSE;
        } finally {
            client.stop();
        }
    }

    private void introduceTo(Channel channel, Runnable ended) {
        IntroductionGrpc.newStub(channel)
                        .withDeadlineAfter(ALL.toNanos(), TimeUnit.NANOSECONDS)
                        .introduce(new ClientResponseObserver<KERL_, EventsAfter>() {
                            private ClientCallStreamObserver<KERL_> answers;
                            private boolean                         answered;

                            @Override
                            public void beforeStart(ClientCallStreamObserver<KERL_> requestStream) {
                                answers = requestStream;
                                answers.disableAutoRequestWithInitial(1);
                                answers.setOnReadyHandler(this::next);
                            }

                            /** One that asks and does not read the answers is not listened to */
                            private void next() {
                                if (answered && answers.isReady()) {
                                    answered = false;
                                    answers.request(1);
                                }
                            }

                            @Override
                            public void onNext(EventsAfter asked) {
                                answers.onNext(ownAfter(asked));
                                answered = true;
                                next();
                            }

                            @Override
                            public void onError(Throwable t) {
                                ended.run();
                                log.info("Not introduced: {} : {}", member.getId(), t.toString());
                            }

                            @Override
                            public void onCompleted() {
                                ended.run();
                                answers.onCompleted();
                                log.info("Introduced: {}", member.getId());
                            }
                        });
    }

    private FirstSight.Verdict meet(X509Certificate certificate, Function<Digest, KERL_> source) {
        var identifier = identifierIn(certificate);
        return verifiers.meet(identifier, source, theirs -> {
            try {
                new StereotomyValidator(theirs).validate(certificate);
                return true;
            } catch (CertificateException e) {
                return false;
            }
        });
    }

    private static Identifier identifierIn(X509Certificate certificate) {
        return Stereotomy.decode(certificate).map(Stereotomy.Decoded::identifier).orElseThrow();
    }

    private static EventsAfter asked(Digest after) {
        return after == null ? EventsAfter.getDefaultInstance()
                             : EventsAfter.newBuilder().setAfter(after.toDigeste()).build();
    }

    private static void refuse(StreamObserver<EventsAfter> asks, Status status) {
        try {
            asks.onError(status.asRuntimeException());
        } catch (RuntimeException e) {
            log.trace("The caller is gone", e);
        }
    }

    private void open() {
        if (closed) {
            throw Status.UNAVAILABLE.withDescription("Closed").asRuntimeException();
        }
    }

    boolean enter(Object address) {
        synchronized (underWay) {
            if (all >= MAX_AT_ONCE || underWay.getOrDefault(address, 0) >= MAX_FROM_ONE_ADDRESS) {
                return false;
            }
            all++;
            underWay.merge(address, 1, Integer::sum);
            return true;
        }
    }

    void leave(Object address) {
        synchronized (underWay) {
            all--;
            underWay.computeIfPresent(address, (_, n) -> n == 1 ? null : n - 1);
        }
    }

    private KERL_ ownAfter(EventsAfter asked) {
        var log = own();
        var from = asked.hasAfter() ? log.digests.indexOf(Digest.from(asked.getAfter())) + 1 : 0;
        return KERL_.newBuilder()
                    .addAllEvents(log.events.getEventsList()
                                            .subList(from, Math.min(from + EVENTS, log.events.getEventsCount())))
                    .build();
    }

    /** Anyone can ask, so the log is read once for each rotation */
    private Own own() {
        var keys = member.getIdentifier().getLastEstablishmentEvent();
        var held = own;
        if (held == null || !held.keys.equals(keys)) {
            var log = member.kerl();
            var algorithm = member.getId().getAlgorithm();
            held = new Own(keys, log, log.getEventsList()
                                         .stream()
                                         .map(e -> ProtobufEventFactory.from(e).event().hash(algorithm))
                                         .toList());
            own = held;
        }
        return held;
    }

    private record Own(EventCoordinates keys, KERL_ events, List<Digest> digests) {
    }

    /** Of the member to one server */
    private static class Attempt {
        private final long    since = System.nanoTime();
        private       boolean failed;
        private       boolean underWay;

        private synchronized boolean start() {
            if (underWay) {
                return false;
            }
            underWay = true;
            return true;
        }

        private synchronized void end(boolean failed) {
            this.failed = failed;
            underWay = false;
        }

        private synchronized boolean isExcused(Duration atMost) {
            return !failed && System.nanoTime() - since < atMost.toNanos();
        }
    }

    /** One introduction at a time on a connection, and not one after the other without a pause */
    private static class Pause {
        private long    last = System.nanoTime() - PAUSE;
        private boolean underWay;

        private synchronized boolean start() {
            var now = System.nanoTime();
            if (underWay || now - last < PAUSE) {
                return false;
            }
            last = now;
            underWay = true;
            return true;
        }

        private synchronized void end() {
            underWay = false;
        }
    }

    /**
     * One answer for each question. Whoever sends more, or goes away, ends it. The thread that asks is not interrupted:
     * it may be at work on the copy of the logs, and a file that is read by an interrupted thread is closed.
     */
    private class Answers implements StreamObserver<KERL_> {
        private final StreamObserver<EventsAfter> asks;
        private final long                        end = System.nanoTime() + ALL.toNanos();
        private       CompletableFuture<KERL_>    expected; // guarded by this
        private       boolean                     over;     // guarded by this

        private Answers(StreamObserver<EventsAfter> asks) {
            this.asks = asks;
        }

        private KERL_ to(Digest after) {
            open();
            var answer = new CompletableFuture<KERL_>();
            synchronized (this) {
                if (over) {
                    throw Status.CANCELLED.asRuntimeException();
                }
                expected = answer;
            }
            asks.onNext(asked(after));
            try {
                return answer.get(Math.min(ANSWER.toNanos(), end - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                throw Status.DEADLINE_EXCEEDED.asRuntimeException();
            } catch (ExecutionException e) {
                throw Status.CANCELLED.asRuntimeException();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw Status.CANCELLED.asRuntimeException();
            }
        }

        @Override
        public synchronized void onNext(KERL_ answer) {
            if (expected == null) {
                over = true;
            } else {
                expected.complete(answer);
                expected = null;
            }
        }

        @Override
        public synchronized void onError(Throwable t) {
            over = true;
            if (expected != null) {
                expected.completeExceptionally(Status.CANCELLED.asRuntimeException());
            }
        }

        @Override
        public void onCompleted() {
            onError(null);
        }
    }

    /** For the calls of events: how many a connection has open, and how long one may take to say what it asks */
    private static class Bounds implements ServerInterceptor {
        private final Map<SocketAddress, Integer> open = new ConcurrentHashMap<>();

        @Override
        public <Q, A> ServerCall.Listener<Q> interceptCall(ServerCall<Q, A> call, Metadata headers,
                                                           ServerCallHandler<Q, A> next) {
            var connection = call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR);
            if (connection == null || !call.getMethodDescriptor()
                                           .getFullMethodName()
                                           .equals(IntroductionGrpc.getEventsMethod().getFullMethodName())) {
                return next.startCall(call, headers);
            }
            if (open.merge(connection, 1, Integer::sum) > MAX_ON_A_CONNECTION) {
                ended(connection);
                call.close(Status.RESOURCE_EXHAUSTED, new Metadata());
                return new ServerCall.Listener<>() {
                };
            }
            var asking = new Asking<>(call, next.startCall(call, headers), () -> ended(connection));
            Thread.startVirtualThread(asking::await);
            return asking;
        }

        private void ended(SocketAddress connection) {
            open.computeIfPresent(connection, (_, n) -> n == 1 ? null : n - 1);
        }
    }

    /** The call is closed by its handler, or by the thread that waits for the question. Never by both */
    private static class Asking<Q> extends ForwardingServerCallListener.SimpleForwardingServerCallListener<Q> {
        private final CountDownLatch   asked = new CountDownLatch(1);
        private final ServerCall<Q, ?> call;
        private final Runnable         ended;
        private       boolean          over; // guarded by this

        private Asking(ServerCall<Q, ?> call, ServerCall.Listener<Q> handler, Runnable ended) {
            super(handler);
            this.call = call;
            this.ended = ended;
        }

        private void await() {
            try {
                if (asked.await(ANSWER.toNanos(), TimeUnit.NANOSECONDS)) {
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            synchronized (this) {
                if (asked.getCount() > 0) {
                    over = true;
                    try {
                        call.close(Status.DEADLINE_EXCEEDED.withDescription("No question"), new Metadata());
                    } catch (IllegalStateException e) {
                        log.trace("Closed already", e);
                    }
                }
            }
        }

        @Override
        public synchronized void onMessage(Q message) {
            if (!over) {
                super.onMessage(message);
            }
        }

        @Override
        public synchronized void onHalfClose() {
            if (!over) {
                asked.countDown();
                super.onHalfClose();
            }
        }

        @Override
        public void onCancel() {
            asked.countDown();
            ended.run();
            super.onCancel();
        }

        @Override
        public void onComplete() {
            asked.countDown();
            ended.run();
            super.onComplete();
        }
    }
}
