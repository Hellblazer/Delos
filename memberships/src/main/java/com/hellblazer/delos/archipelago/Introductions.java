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

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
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
    private static final Logger        log      = LoggerFactory.getLogger(Introductions.class);
    private static final int           EVENTS   = 100;
    private static final Duration      ANSWER   = Duration.ofSeconds(5);
    private static final Duration      ALL      = Duration.ofSeconds(30);
    private static final long          PAUSE    = Duration.ofSeconds(1).toNanos();

    /** The server call has these from the connection */
    static final Context.Key<X509Certificate> CALLER  = Context.key("introduction.certificate");
    static final Context.Key<SocketAddress>   ADDRESS = Context.key("introduction.address");

    private final Map<Object, Integer>       underWay = new HashMap<>(); // by address, guarded by itself
    private final ControlledIdentifierMember member;
    private final Map<Digest, Attempt>       servers  = new ConcurrentHashMap<>();
    private final CertificateValidator       validator;
    private final Verifiers                  verifiers;
    private       int                        all; // guarded by underWay
    private volatile Own                     own;

    Introductions(ControlledIdentifierMember member, Verifiers verifiers, CertificateValidator validator) {
        this.member = member;
        this.verifiers = verifiers;
        this.validator = validator;
    }

    static boolean isIntroduction(MethodDescriptor<?, ?> method) {
        return IntroductionGrpc.SERVICE_NAME.equals(method.getServiceName());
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
        var address = ADDRESS.get() instanceof InetSocketAddress inet ? inet.getAddress() : "local";
        var answers = new ArrayBlockingQueue<KERL_>(1);
        if (certificate == null || !enter(address)) {
            asks.onError((certificate == null ? Status.UNAUTHENTICATED : Status.RESOURCE_EXHAUSTED).asRuntimeException());
            return new Answers(answers, null);
        }
        var context = Context.current();
        var thread = Thread.ofVirtual().unstarted(context.wrap(() -> {
            try {
                var verdict = meet(certificate, asking(asks, answers));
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
        }));
        thread.start();
        return new Answers(answers, thread);
    }

    /** Introduces this member on the connection when the server has refused a call because it is not proven there */
    ClientInterceptor introducing() {
        var last = new AtomicLong(System.nanoTime() - PAUSE);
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
                                    var before = last.get();
                                    var now = System.nanoTime();
                                    if (now - before >= PAUSE && last.compareAndSet(before, now)) {
                                        introduceTo(next);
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
     * @return false if that was tried for this server before, and did not help
     */
    boolean fetch(Digest server, X509Certificate certificate, Function<CertificateValidator, MtlsClient> connect) {
        var attempt = servers.computeIfAbsent(server, _ -> new Attempt());
        if (attempt.start()) {
            Thread.startVirtualThread(() -> {
                var proven = false;
                try {
                    proven = fetch(certificate, connect);
                } catch (RuntimeException e) {
                    log.debug("Cannot get the log of: {} on: {}", server, member.getId(), e);
                } finally {
                    if (proven) {
                        servers.remove(server, attempt);
                    }
                    attempt.end(!proven);
                }
            });
        }
        return !attempt.failed;
    }

    private boolean fetch(X509Certificate certificate, Function<CertificateValidator, MtlsClient> connect) {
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
            var verdict = meet(certificate, after -> IntroductionGrpc.newBlockingStub(client.getChannel())
                                                                     .withDeadline(end)
                                                                     .events(asked(after)));
            if (verdict != FirstSight.Verdict.TAKE) {
                return false;
            }
            validator.validateServer(new X509Certificate[] { certificate });
            return true;
        } catch (CertificateException e) {
            return false;
        } finally {
            client.stop();
        }
    }

    private void introduceTo(Channel channel) {
        IntroductionGrpc.newStub(channel)
                        .withDeadlineAfter(ALL.toNanos(), TimeUnit.NANOSECONDS)
                        .introduce(new ClientResponseObserver<KERL_, EventsAfter>() {
                            private ClientCallStreamObserver<KERL_> answers;

                            @Override
                            public void beforeStart(ClientCallStreamObserver<KERL_> requestStream) {
                                answers = requestStream;
                            }

                            @Override
                            public void onNext(EventsAfter asked) {
                                answers.onNext(ownAfter(asked));
                            }

                            @Override
                            public void onError(Throwable t) {
                                log.info("Not introduced: {} : {}", member.getId(), t.toString());
                            }

                            @Override
                            public void onCompleted() {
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

    private static Function<Digest, KERL_> asking(StreamObserver<EventsAfter> asks, ArrayBlockingQueue<KERL_> answers) {
        var end = System.nanoTime() + ALL.toNanos();
        return after -> {
            asks.onNext(asked(after));
            try {
                var answer = answers.poll(Math.min(ANSWER.toNanos(), end - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (answer == null) {
                    throw Status.DEADLINE_EXCEEDED.asRuntimeException();
                }
                return answer;
            } catch (InterruptedException e) {
                throw Status.CANCELLED.asRuntimeException();
            }
        };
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

    private boolean enter(Object address) {
        synchronized (underWay) {
            if (all >= MAX_AT_ONCE || underWay.getOrDefault(address, 0) >= MAX_FROM_ONE_ADDRESS) {
                return false;
            }
            all++;
            underWay.merge(address, 1, Integer::sum);
            return true;
        }
    }

    private void leave(Object address) {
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

    private static class Attempt {
        private volatile boolean failed;
        private          boolean underWay;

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
    }

    /** One answer for each question. Whoever sends more, or goes away, ends it */
    private record Answers(ArrayBlockingQueue<KERL_> answers, Thread asking) implements StreamObserver<KERL_> {
        @Override
        public void onNext(KERL_ answer) {
            if (!answers.offer(answer)) {
                onError(null);
            }
        }

        @Override
        public void onError(Throwable t) {
            if (asking != null) {
                asking.interrupt();
            }
        }

        @Override
        public void onCompleted() {
            onError(null);
        }
    }
}
