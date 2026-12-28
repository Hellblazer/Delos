/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.archipelago;

import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.util.concurrent.UncheckedExecutionException;
import com.netflix.concurrency.limits.Limit;
import com.netflix.concurrency.limits.MetricRegistry;
import com.netflix.concurrency.limits.grpc.server.GrpcServerRequestContext;
import com.hellblazer.delos.archipelago.server.FernetServerInterceptor;
import com.hellblazer.delos.comm.grpc.ClientContextSupplier;
import com.hellblazer.delos.comm.grpc.ServerContextSupplier;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.cert.CertificateWithPrivateKey;
import com.hellblazer.delos.cryptography.ssl.CertificateValidator;
import com.hellblazer.delos.cryptography.ssl.ReplacedException;
import com.hellblazer.delos.cryptography.ssl.UnprovenException;
import com.hellblazer.delos.cryptography.ssl.NodeKeyManagerFactory;
import com.hellblazer.delos.cryptography.ssl.NodeTrustManagerFactory;
import com.hellblazer.delos.cryptography.ssl.TlsInterceptor;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.membership.stereotomy.MemberCertificate;
import com.hellblazer.delos.stereotomy.Stereotomy;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.protocols.ClientIdentity;
import io.grpc.*;
import io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.util.MutableHandlerRegistry;
import io.netty.channel.ChannelOption;
import io.netty.handler.ssl.*;
import io.netty.handler.ssl.ApplicationProtocolConfig.Protocol;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectedListenerFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectorFailureBehavior;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import java.security.PrivateKey;
import java.security.Provider;
import java.security.Security;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * @author hal.hildebrand
 */
public class MtlsServer implements RouterSupplier {
    static final         String   TL_SV1_3      = "TLSv1.3";
    private static final Provider PROVIDER_JSSE = Security.getProvider("SunJSSE");
    private static final Logger   log           = LoggerFactory.getLogger(MtlsServer.class);

    private final LoadingCache<X509Certificate, Digest>   cachedMembership;
    private final Supplier<CertificateWithPrivateKey>     certificate;
    private final Function<Member, ClientContextSupplier> contextSupplier;
    private final EndpointProvider                        epProvider;
    private final Member                                  from;
    /** Null if this member does not get to know others by their connections */
    private final Introductions                           introductions;
    private final Context.Key<SSLSession>                 sslSessionContext = Context.key("SSLSession");
    private final ServerContextSupplier                   supplier;
    /** What the server of each connection showed */
    private final Map<ManagedChannel, AtomicReference<X509Certificate>> servers = Collections.synchronizedMap(
    new WeakHashMap<>());

    public MtlsServer(Member from, EndpointProvider epProvider, Function<Member, ClientContextSupplier> contextSupplier,
                      ServerContextSupplier supplier) {
        this(from, epProvider, contextSupplier, supplier, () -> null, null);
    }

    private MtlsServer(Member from, EndpointProvider epProvider, Function<Member, ClientContextSupplier> contextSupplier,
                       ServerContextSupplier supplier, Supplier<CertificateWithPrivateKey> certificate,
                       Introductions introductions) {
        this.introductions = introductions;
        this.certificate = certificate;
        this.from = from;
        this.epProvider = epProvider;
        this.contextSupplier = contextSupplier;
        this.supplier = supplier;
        cachedMembership = CacheBuilder.newBuilder()
                                       .expireAfterAccess(Duration.ofMinutes(10))
                                       .maximumSize(1000)
                                       .recordStats()
                                       .build(new CacheLoader<X509Certificate, Digest>() {
            @Override
            public Digest load(X509Certificate key) throws Exception {
                return supplier.getMemberId(key);
            }
        });
    }

    /**
     * The server of a member that can rotate its keys while this is running. New connections, in both directions, have
     * the certificate of the current keys, and those that this member opened with another one are not used again.
     */
    public MtlsServer(ControlledIdentifierMember from, EndpointProvider epProvider, MemberCertificate certificate) {
        this(from, epProvider, certificate, null);
    }

    /**
     * @param verifiers - the keys that the validator of the endpoint provider goes by. With them a peer that has rotated
     *                  more often than its certificate shows is asked for its key event log, and gives it to others.
     *                  The interceptors that the router is given are asked about the service for that as well
     */
    public MtlsServer(ControlledIdentifierMember from, EndpointProvider epProvider, MemberCertificate certificate,
                      Verifiers verifiers) {
        this(from, epProvider, _ -> (clientAuth, alias, validator, _) -> forClient(clientAuth, alias, certificate,
                                                                                    validator),
             new ServerContextSupplier() {
                 @Override
                 public SslContext forServer(ClientAuth clientAuth, String alias, CertificateValidator validator,
                                             Provider provider) {
                     return MtlsServer.forServer(clientAuth, alias, certificate, validator);
                 }

                 @Override
                 public Digest getMemberId(X509Certificate key) {
                     return Stereotomy.decode(key)
                                      .map(Stereotomy.Decoded::identifier)
                                      .filter(SelfAddressingIdentifier.class::isInstance)
                                      .map(id -> ((SelfAddressingIdentifier) id).getDigest())
                                      .orElseThrow(() -> new IllegalArgumentException("Not the certificate of a member"));
                 }
             }, certificate,
             verifiers == null ? null : new Introductions(from, verifiers, epProvider.getValidator()));
    }

    public static SslContext forClient(ClientAuth clientAuth, String alias, X509Certificate certificate,
                                       PrivateKey privateKey, CertificateValidator validator) {
        var constant = new CertificateWithPrivateKey(certificate, privateKey);
        return forClient(clientAuth, alias, () -> constant, validator);
    }

    /** @param certificate - asked at each handshake */
    public static SslContext forClient(ClientAuth clientAuth, String alias,
                                       Supplier<CertificateWithPrivateKey> certificate,
                                       CertificateValidator validator) {
        SslContextBuilder builder = SslContextBuilder.forClient()
                                                     .sslContextProvider(PROVIDER_JSSE)
                                                     .keyManager(
                                                     new NodeKeyManagerFactory(alias, certificate, PROVIDER_JSSE));
        GrpcSslContexts.configure(builder, SslProvider.JDK);
        builder.protocols(TL_SV1_3)
               .sslContextProvider(PROVIDER_JSSE)
               .trustManager(new NodeTrustManagerFactory(validator, PROVIDER_JSSE))
               .clientAuth(clientAuth)
               .applicationProtocolConfig(new ApplicationProtocolConfig(Protocol.ALPN,
                                                                        // NO_ADVERTISE is currently the only mode
                                                                        // supported by both OpenSsl and JDK
                                                                        // providers.
                                                                        SelectorFailureBehavior.NO_ADVERTISE,
                                                                        // ACCEPT is currently the only mode supported
                                                                        // by both OpenSsl and JDK
                                                                        // providers.
                                                                        SelectedListenerFailureBehavior.ACCEPT,
                                                                        ApplicationProtocolNames.HTTP_2,
                                                                        ApplicationProtocolNames.HTTP_1_1));
        try {
            return builder.build();
        } catch (SSLException e) {
            throw new IllegalStateException("Cannot build ssl client context", e);
        }

    }

    public static SslContext forServer(ClientAuth clientAuth, String alias, X509Certificate certificate,
                                       PrivateKey privateKey, CertificateValidator validator) {
        var constant = new CertificateWithPrivateKey(certificate, privateKey);
        return forServer(clientAuth, alias, () -> constant, validator);
    }

    /** @param certificate - asked at each handshake */
    public static SslContext forServer(ClientAuth clientAuth, String alias,
                                       Supplier<CertificateWithPrivateKey> certificate,
                                       CertificateValidator validator) {
        SslContextBuilder builder = SslContextBuilder.forServer(
        new NodeKeyManagerFactory(alias, certificate, PROVIDER_JSSE));
        GrpcSslContexts.configure(builder, SslProvider.JDK);
        builder.protocols(TL_SV1_3)
               .sslContextProvider(PROVIDER_JSSE)
               .trustManager(new NodeTrustManagerFactory(validator, PROVIDER_JSSE))
               .clientAuth(clientAuth)
               .applicationProtocolConfig(new ApplicationProtocolConfig(Protocol.ALPN,
                                                                        // NO_ADVERTISE is currently the only mode
                                                                        // supported by both OpenSsl and JDK
                                                                        // providers.
                                                                        SelectorFailureBehavior.NO_ADVERTISE,
                                                                        // ACCEPT is currently the only mode supported
                                                                        // by both OpenSsl and JDK
                                                                        // providers.
                                                                        SelectedListenerFailureBehavior.ACCEPT,
                                                                        ApplicationProtocolNames.HTTP_2,
                                                                        ApplicationProtocolNames.HTTP_1_1));
        try {
            return builder.build();
        } catch (SSLException e) {
            throw new IllegalStateException("Cannot build ssl client context", e);
        }

    }

    @Override
    public RouterImpl router(ServerConnectionCache.Builder cacheBuilder, Supplier<Limit> serverLimit,
                             MetricRegistry limitsRegistry, List<ServerInterceptor> interceptors,
                             Predicate<FernetServerInterceptor.HashedToken> validator, ExecutorService executor) {
        ClientIdentity identity = new ClientIdentity() {

            @Override
            public Digest getFrom() {
                try {
                    var cert = getCert();
                    return cert == null ? null : cachedMembership.get(cert);
                } catch (ExecutionException e) {
                    throw new IllegalStateException("Unable to derive member id from cert", e.getCause());
                }
            }

            @Override
            public boolean isProven() {
                return epProvider.getValidator() != CertificateValidator.NONE;
            }
        };
        NettyServerBuilder serverBuilder = NettyServerBuilder.forAddress(epProvider.getBindAddress())
                                                             .withOption(ChannelOption.SO_REUSEADDR, true)
                                                             .sslContext(supplier.forServer(ClientAuth.REQUIRE,
                                                                                            epProvider.getAlias(),
                                                                                            forClients(),
                                                                                            PROVIDER_JSSE))
                                                             .fallbackHandlerRegistry(new MutableHandlerRegistry())
                                                             .withChildOption(ChannelOption.TCP_NODELAY, true)
                                                             .intercept(CallerLimits.interceptor(call -> caller(call, identity), serverLimit,
                                                                                                 limitsRegistry))
                                                             .intercept(new TlsInterceptor(sslSessionContext))
                                                             .intercept(EnableCompressionInterceptor.SINGLETON);
        if (executor != null) {
            serverBuilder.executor(executor);
        }
        interceptors.forEach(i -> {
            serverBuilder.intercept(i);
        });
        serverBuilder.intercept(currentKeys()); // the last one is asked first
        if (introductions != null) {
            serverBuilder.addService(introductions.service());
        }
        return new RouterImpl(from, serverBuilder, cacheBuilder.setFactory(factory()), identity, c -> {
        }, validator) {
            @Override
            public void close(Duration await) {
                if (introductions != null) {
                    introductions.close();
                }
                super.close(await);
            }
        };
    }

    private ServerConnectionCache.ServerConnectionFactory factory() {
        return new ServerConnectionCache.ServerConnectionFactory() {
            @Override
            public ManagedChannel connectTo(Member to) {
                return MtlsServer.this.connectTo(to);
            }

            @Override
            public boolean isDistrusted(ManagedChannel channel) {
                var shown = servers.get(channel);
                var server = shown == null ? null : shown.get();
                return server != null && !isValid(server);
            }

            @Override
            public Object identity() {
                return certificate.get();
            }

            @Override
            public String endpointFor(Member to) {
                return epProvider.endpointFor(to);
            }

            @Override
            public boolean isNowhere(Member to) {
                return epProvider.isNowhere(to);
            }
        };
    }

    private ManagedChannel connectTo(Member to) {
        var address = epProvider.addressFor(to);
        log.debug("Connecting to: {} address: {} on: {}", to.getId(), address, from.getId());
        var shown = new AtomicReference<X509Certificate>();
        var channel = new MtlsClient(address, epProvider.getClientAuth(), epProvider.getAlias(),
                                     contextSupplier.apply(from),
                                     expecting(to, epProvider.getValidator(), shown),
                                     introductions == null ? List.of() : List.of(
                                     introductions.introducing())).getChannel();
        servers.put(channel, shown);
        return channel;
    }

    private boolean isValid(X509Certificate certificate) {
        try {
            epProvider.getValidator().validateAgain(certificate);
            return true;
        } catch (CertificateException e) {
            log.debug("Certificate of: {} is not valid any more on: {}", certificate.getSubjectX500Principal(),
                     from.getId());
            return false;
        }
    }

    /** Refuse the calls on a connection, or a resumed one, that was made with keys replaced since */
    private ServerInterceptor currentKeys() {
        return new ServerInterceptor() {
            @Override
            public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
                                                                         ServerCallHandler<ReqT, RespT> next) {
                var session = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
                var trailers = new Metadata();
                try {
                    if (session != null) {
                        var certificate = (X509Certificate) session.getPeerCertificates()[0];
                        var introduction = introductions != null && Introductions.isIntroduction(
                        call.getMethodDescriptor());
                        try {
                            epProvider.getValidator().validateAgain(certificate);
                            if (!introduction) {
                                return next.startCall(call, headers);
                            }
                        } catch (UnprovenException e) {
                            if (!introduction) {
                                trailers.put(Introductions.UNPROVEN, "");
                                throw e;
                            }
                        }
                        return Contexts.interceptCall(Context.current()
                                                             .withValues(Introductions.CALLER, certificate,
                                                                         Introductions.ADDRESS, call.getAttributes()
                                                                                                    .get(
                                                                                                    Grpc.TRANSPORT_ATTR_REMOTE_ADDR)),
                                                      call, headers, next);
                    }
                } catch (SSLPeerUnverifiedException e) {
                    log.debug("No certificate on: {}", from.getId(), e);
                } catch (CertificateException e) {
                    log.debug("Refused a call on: {} : {}", from.getId(), e.getMessage());
                }
                call.close(Status.UNAUTHENTICATED.withDescription("Not the current keys"), trailers);
                return new ServerCall.Listener<>() {
                };
            }
        };
    }

    /**
     * One that is not proven can connect to introduce itself. And one with replaced keys, which would take a refused
     * connection for a failure of this server. Their other calls are refused, see {@link #currentKeys}
     */
    private CertificateValidator forClients() {
        var validator = epProvider.getValidator();
        if (introductions == null) {
            return validator;
        }
        return new CertificateValidator() {
            @Override
            public void validateClient(X509Certificate[] chain) throws CertificateException {
                try {
                    validator.validateClient(chain);
                } catch (UnprovenException | ReplacedException e) {
                    log.debug("Not the current keys: {} on: {}", chain[0].getSubjectX500Principal(), from.getId());
                }
            }

            @Override
            public void validateServer(X509Certificate[] chain) throws CertificateException {
                validator.validateServer(chain);
            }
        };
    }

    /**
     * The validator, with the further requirement that the server's certificate identifies the member being connected to
     */
    private CertificateValidator expecting(Member to, CertificateValidator validator,
                                           AtomicReference<X509Certificate> shown) {
        return new CertificateValidator() {
            @Override
            public void validateClient(X509Certificate[] chain) throws CertificateException {
                validator.validateClient(chain);
            }

            @Override
            public void validateServer(X509Certificate[] chain) throws CertificateException {
                final Digest actual;
                try {
                    actual = cachedMembership.get(chain[0]);
                } catch (ExecutionException | UncheckedExecutionException e) {
                    throw new CertificateException("Unable to derive member id from server certificate", e.getCause());
                }
                if (!to.getId().equals(actual)) {
                    throw new CertificateException("Server is: " + actual + ", expected: " + to.getId());
                }
                try {
                    validator.validateServer(chain);
                    if (introductions != null) {
                        introductions.proven(to.getId());
                    }
                } catch (UnprovenException e) {
                    if (introductions == null || !introductions.fetch(to.getId(), chain[0], taking -> new MtlsClient(
                    epProvider.addressFor(to), epProvider.getClientAuth(), epProvider.getAlias(),
                    contextSupplier.apply(from), taking))) {
                        throw new CertificateException(e.getMessage()); // no reason to wait for it any more
                    }
                    throw e;
                } catch (ReplacedException e) {
                    if (introductions != null && introductions.isExcused(to.getId())) {
                        throw new UnprovenException(e.getMessage());
                    }
                    throw e;
                }
                shown.set(chain[0]);
            }
        };
    }

    /**
     * Those that introduce themselves are not proven to be who they say. Whoever fills the places of a name, or of an
     * address, could keep the member out that has it. {@link Introductions} has bounds of its own where it has to wait
     */
    private static Object caller(GrpcServerRequestContext call, ClientIdentity identity) {
        return Introductions.isIntroduction(call.getCall().getMethodDescriptor()) ? CallerLimits.NOT_COUNTED
                                                                                  : identity.getFrom();
    }

    private X509Certificate getCert() {
        try {
            var sslSession = sslSessionContext.get();
            if (sslSession == null) {
                return null;
            }
            return (X509Certificate) sslSession.getPeerCertificates()[0];
        } catch (SSLPeerUnverifiedException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Currently grpc-java doesn't return compressed responses, even if the client has sent a compressed payload. This
     * turns on gzip compression for all responses.
     */
    public static class EnableCompressionInterceptor implements ServerInterceptor {
        public final static EnableCompressionInterceptor SINGLETON = new EnableCompressionInterceptor();

        @Override
        public <ReqT, RespT> io.grpc.ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
                                                                             Metadata headers,
                                                                             ServerCallHandler<ReqT, RespT> next) {
            call.setCompression("gzip");
            return next.startCall(call, headers);
        }
    }
}
