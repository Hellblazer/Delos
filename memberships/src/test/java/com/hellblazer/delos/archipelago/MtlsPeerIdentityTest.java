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

    private TestItService local(Member member) {
        return new Service(member);
    }

    private Router router(Member member, CertificateWithPrivateKey cert) {
        var address = new InetSocketAddress("localhost", Utils.allocatePort());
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
        var router = new MtlsServer(member, endpoints, m -> client, server).router(ServerConnectionCache.newBuilder());
        router.create(member, context, new ServiceImpl(local(member), "served"), "test", ServerImpl::new,
                      TestItClient::new, local(member));
        routers.add(router);
        return router;
    }

    private static class Service implements TestItService {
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
            return Any.getDefaultInstance();
        }
    }
}
