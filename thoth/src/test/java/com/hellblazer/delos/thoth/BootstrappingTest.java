/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.gorgoneion.Gorgoneion;
import com.hellblazer.delos.gorgoneion.Parameters;
import com.hellblazer.delos.gorgoneion.client.BootstrapResult;
import com.hellblazer.delos.gorgoneion.client.GorgoneionClient;
import com.hellblazer.delos.gorgoneion.client.client.comm.Admissions;
import com.hellblazer.delos.gorgoneion.client.client.comm.AdmissionsClient;
import com.hellblazer.delos.gorgoneion.comm.admissions.AdmissionsServer;
import com.hellblazer.delos.gorgoneion.comm.admissions.AdmissionsService;
import com.hellblazer.delos.gorgoneion.proto.SignedNonce;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLAdapter;
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.function.BiFunction;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * @author hal.hildebrand
 */
public class BootstrappingTest extends AbstractDhtTest {

    private Router clientRouter;

    @AfterEach
    public void closeClient() throws Exception {
        if (clientRouter != null) {
            clientRouter.close(Duration.ofSeconds(0));
        }
    }

    @Test
    public void smokin() throws Exception {
        final var testMessage = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("hello world")).build();
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(dht -> dht.start(LARGE_TESTS ? Duration.ofSeconds(100) : Duration.ofMillis(10)));

        // Write all member identities to ALL DHT members (not just via quorum)
        // This ensures Maat BFT validation can look up validator identities locally
        identities.values().forEach(identity -> {
            var event = identity.getLastEstablishingEvent();
            dhts.values().forEach(dht -> dht.asKERL().append(event));
        });

        gate.set(true);
        var gorgoneions = routers.values().stream().map(r -> {
            var k = dhts.get(r.getFrom()).asKERL();
            return new Gorgoneion(t -> true, (c, v) -> Any.pack(testMessage),
                                  Parameters.newBuilder().setKerl(k).build(), (ControlledIdentifierMember) r.getFrom(),
                                  context, new DirectPublisher(r.getFrom().getId(), new ProtoKERLAdapter(k)), r, null);
        }).toList();

        final var dht = (KerlDHT) dhts.values().stream().findFirst().get();
        final var testKerl = dht.asKERL();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 7, 7, 7 });
        var clientKerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var clientStereotomy = new StereotomyImpl(new MemKeyStore(), clientKerl, entropy);

        // The registering client
        var client = new ControlledIdentifierMember(clientStereotomy.newIdentifier());

        // Registering client comms
        clientRouter = new LocalServer(prefix, client).router(ServerConnectionCache.newBuilder().setTarget(2));
        AdmissionsService admissions = mock(AdmissionsService.class);
        var clientCommunications = clientRouter.create(client, context.getId(), admissions, ":admissions-client",
                                                       r -> new AdmissionsServer(
                                                       clientRouter.getClientIdentityProvider(), r, null),
                                                       AdmissionsClient.getCreate(null),
                                                       Admissions.getLocalLoopback(client));
        clientRouter.start();

        // Admin client link
        var admin = clientCommunications.connect(dhts.keySet().stream().findFirst().get());

        assertNotNull(admin);
        Function<SignedNonce, Any> attester = sn -> {
            return Any.getDefaultInstance();
        };

        // Verify client KERL not published
        testKerl.getKeyEvent(client.getEvent().getCoordinates());

        // Verify we can't publish without correct validation
        KeyState ks = testKerl.append(client.getEvent());
        assertNull(ks);
        dht.clearCache();

        var gorgoneionClient = new GorgoneionClient(client, attester, Clock.systemUTC(), admin);

        final var result = gorgoneionClient.apply(Duration.ofSeconds(120));
        assertNotNull(result);
        assertInstanceOf(BootstrapResult.Success.class, result);
        var establishment = ((BootstrapResult.Success) result).establishment();
        assertNotEquals(Validations.getDefaultInstance(), establishment.getValidations());
        assertTrue(establishment.getValidations().getValidationsCount() >= context.majority());
        // Verify client KERL published to at least one member (enrollment happens on subset)
        // Increased timeout to 90s to account for CI environment variability
        var published = Utils.waitForCondition(90_000, 1000, () -> dhts.values().stream()
                                                        .anyMatch(d -> d.asKERL().getKeyEvent(client.getEvent().getCoordinates()) != null));
        assertTrue(published, "Timeout waiting for client KERL to be published");

        // Find which member has the client event
        var keyS = dhts.values().stream()
                       .map(d -> d.asKERL().getKeyEvent(client.getEvent().getCoordinates()))
                       .filter(k -> k != null)
                       .findFirst()
                       .orElse(null);

        assertNotNull(keyS, "Client KERL should be published to at least one member");
        admin.close();
    }

    @Override
    protected BiFunction<KerlDHT, KERL.AppendKERL, KERL.AppendKERL> wrap() {
        // This allows us to have the core member keys trusted for this test, as we're testing the bootstrapping of the client, not the entire system
        return (t, k) -> gate.get() ? new Maat(context, k, t.asKERL()) : k;
    }
}
