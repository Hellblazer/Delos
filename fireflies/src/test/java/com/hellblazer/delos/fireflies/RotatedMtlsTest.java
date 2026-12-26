/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.archipelago.EndpointProvider;
import com.hellblazer.delos.archipelago.MtlsClient;
import com.hellblazer.delos.archipelago.MtlsServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.archipelago.StandardEpProvider;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.cert.CertificateWithPrivateKey;
import com.hellblazer.delos.cryptography.ssl.CertificateValidator;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.View.Seed;
import com.hellblazer.delos.fireflies.proto.FirefliesGrpc;
import com.hellblazer.delos.fireflies.proto.Ping;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.membership.stereotomy.MemberCertificate;
import com.hellblazer.delos.stereotomy.EventValidation;
import com.hellblazer.delos.stereotomy.FirstSight.Verdict;
import com.hellblazer.delos.stereotomy.KnownKeys;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.StereotomyValidator;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.netty.handler.ssl.ClientAuth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Members with mutual TLS that check the certificates of each other with the keys they know, and rotate their own while
 * they run
 *
 * @author hal.hildebrand
 */
public class RotatedMtlsTest {
    private static final int CARDINALITY = 5;

    private final List<MemberCertificate>          certificates = new ArrayList<>();
    private final List<Router>                     comms        = new ArrayList<>();
    private final List<String>                     endpoints    = new ArrayList<>();
    private final List<KnownKeys>                  known        = new ArrayList<>();
    private final List<ControlledIdentifierMember> members      = new ArrayList<>();
    private final List<View>                       views        = new ArrayList<>();
    private       ExecutorService                  executor;

    @AfterEach
    public void after() {
        views.forEach(View::stop);
        comms.forEach(c -> c.close(Duration.ofSeconds(1)));
        executor.shutdown();
    }

    @BeforeEach
    public void before() throws Exception {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        for (int i = 0; i < CARDINALITY; i++) {
            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 6, 2, (byte) i });
            var member = new ControlledIdentifierMember(
            new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier());
            members.add(member);
            var keys = new KnownKeys(new MemKERL(DigestAlgorithm.DEFAULT), (_, _) -> Verdict.TAKE);
            known.add(keys);
            var endpoint = EndpointProvider.allocatePort();
            endpoints.add(endpoint);
            var certificate = new MemberCertificate(member, Duration.ofDays(1));
            certificates.add(certificate);
            var provider = new StandardEpProvider(endpoint, ClientAuth.REQUIRE, new StereotomyValidator(keys),
                                                  m -> ((Participant) m).endpoint());
            var router = new MtlsServer(member, provider, certificate, keys).router(ServerConnectionCache.newBuilder(),
                                                                                    executor);
            router.start();
            comms.add(router);
            DynamicContext<Participant> context = DynamicContext.<Participant>newBuilder()
                                                                .setBias(3)
                                                                .setpByz(0.1)
                                                                .setCardinality(CARDINALITY)
                                                                .build();
            views.add(new View(context, member, endpoint, EventValidation.NONE, keys, router,
                               Parameters.newBuilder().build(), DigestAlgorithm.DEFAULT, null));
        }
    }

    /** One after the other, each is a member with its new keys for the others, without a restart or another view */
    @Test
    public void allRotateWhileTheyRun() throws Exception {
        members.get(1).getIdentifier().rotate(); // nobody has heard of that when it connects
        form();
        var view = views.getFirst().getCurrentViewId();
        for (int i = 0; i < CARDINALITY; i++) {
            var member = members.get(i);
            var before = certificates.get(i).get();
            assertEquals(before.getX509Certificate(), shownBy(endpoints.get(i), before));
            var other = endpoints.get((i + 1) % CARDINALITY);
            var open = connected(other, before);
            assertNotEquals(Status.Code.UNAUTHENTICATED, call(open));

            member.getIdentifier().rotate();
            var expected = member.getEvent().getSequenceNumber().longValue();
            assertTrue(Utils.waitForCondition(30_000, () -> views.stream()
                                                                .allMatch(v -> v.getContext()
                                                                                .getMember(member.getId())
                                                                                .getNote()
                                                                                .getEstablishment()
                                                                                .sequenceNumber() == expected)),
                       "the note with the new keys of: " + i + " is not everywhere");
            var certificate = certificates.get(i);
            assertTrue(Utils.waitForCondition(10_000, () -> certificate.get() != before));
            var after = certificate.get();
            assertNotEquals(before.getX509Certificate(), after.getX509Certificate());
            assertEquals(after.getX509Certificate(), shownBy(endpoints.get(i), after));

            // whoever has the old key reaches nothing any more
            shownBy(other, after);
            var late = connected(other, before);
            assertEquals(Status.Code.UNAUTHENTICATED, call(late));
            late.shutdownNow();
            assertEquals(Status.Code.UNAUTHENTICATED, call(open));
            open.shutdownNow();
        }
        views.forEach(v -> assertEquals(CARDINALITY, v.getContext().activeCount()));
        views.forEach(v -> assertEquals(view, v.getCurrentViewId()));
    }

    /** Their certificates do not show all, the first is the one that the others join by */
    @Test
    public void membersWithManyRotationsFormAView() throws Exception {
        for (var member : List.of(members.getFirst(), members.getLast())) {
            for (int i = 0; i < 60; i++) {
                member.getIdentifier().rotate();
            }
        }
        form();
        var view = views.getFirst().getCurrentViewId();
        // and one that the others know is far ahead of them all at once
        var member = members.get(2);
        for (int i = 0; i < 60; i++) {
            member.getIdentifier().rotate();
        }
        var expected = member.getEvent().getSequenceNumber().longValue();
        assertTrue(Utils.waitForCondition(30_000, () -> views.stream()
                                                            .allMatch(v -> v.getContext()
                                                                            .getMember(member.getId())
                                                                            .getNote()
                                                                            .getEstablishment()
                                                                            .sequenceNumber() == expected)));
        views.forEach(v -> assertEquals(CARDINALITY, v.getContext().activeCount()));
        views.forEach(v -> assertEquals(view, v.getCurrentViewId()));
    }

    private static ManagedChannel connected(String endpoint, CertificateWithPrivateKey certificate) {
        return new MtlsClient(EndpointProvider.reify(endpoint), ClientAuth.REQUIRE, "node",
                              (auth, alias, validator, _) -> MtlsServer.forClient(auth, alias, () -> certificate,
                                                                                  validator),
                              CertificateValidator.NONE).getChannel();
    }

    /** @return how the server answers a call without a context, which nobody serves */
    private static Status.Code call(ManagedChannel channel) {
        return assertThrows(StatusRuntimeException.class, () -> FirefliesGrpc.newBlockingStub(channel)
                                                                             .withDeadlineAfter(10, TimeUnit.SECONDS)
                                                                             .ping(Ping.getDefaultInstance()))
               .getStatus()
               .getCode();
    }

    private void form() throws Exception {
        var gossip = Duration.ofMillis(5);
        var alone = new CountDownLatch(1);
        views.getFirst().start(alone::countDown, gossip, List.of());
        assertTrue(alone.await(30, TimeUnit.SECONDS), "did not start");
        var seeds = List.of(new Seed(members.getFirst().getIdentifier().getIdentifier(), endpoints.getFirst()));
        var joined = new CountDownLatch(CARDINALITY - 1);
        views.subList(1, CARDINALITY).forEach(view -> view.start(joined::countDown, gossip, seeds));
        assertTrue(joined.await(60, TimeUnit.SECONDS), "did not form");
        assertTrue(Utils.waitForCondition(30_000, () -> views.stream()
                                                            .allMatch(v -> v.getContext().activeCount() == CARDINALITY
                                                            && v.getCurrentViewId()
                                                                .equals(views.getFirst().getCurrentViewId()))),
                   "the views differ");
    }

    /**
     * Connect with the certificate
     *
     * @return the certificate of the server
     * @throws IOException if the server refuses it
     */
    private static X509Certificate shownBy(String endpoint, CertificateWithPrivateKey certificate) throws Exception {
        var keys = KeyStore.getInstance("PKCS12");
        keys.load(null, null);
        keys.setKeyEntry("a", certificate.getPrivateKey(), new char[0],
                         new X509Certificate[] { certificate.getX509Certificate() });
        var factory = javax.net.ssl.KeyManagerFactory.getInstance("PKIX");
        factory.init(keys, new char[0]);
        var shown = new ArrayList<X509Certificate>();
        var context = SSLContext.getInstance("TLSv1.3");
        context.init(factory.getKeyManagers(), new X509TrustManager[] { new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException {
                throw new CertificateException();
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String type) {
                shown.add(chain[0]);
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        } }, null);
        var address = (InetSocketAddress) EndpointProvider.reify(endpoint);
        try (var socket = (SSLSocket) context.getSocketFactory()
                                             .createSocket(address.getHostString(), address.getPort())) {
            var parameters = socket.getSSLParameters();
            parameters.setApplicationProtocols(new String[] { "h2" });
            socket.setSSLParameters(parameters);
            socket.setSoTimeout(10_000);
            socket.startHandshake();
            // the server sends its settings once it has accepted the certificate
            if (socket.getInputStream().read() < 0) {
                throw new IOException("closed");
            }
        }
        return shown.getFirst();
    }
}
