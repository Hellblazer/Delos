/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.gorgoneion.client;

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.gorgoneion.Gorgoneion;
import com.hellblazer.delos.gorgoneion.Parameters;
import com.hellblazer.delos.gorgoneion.client.client.comm.Admissions;
import com.hellblazer.delos.gorgoneion.client.client.comm.AdmissionsClient;
import com.hellblazer.delos.gorgoneion.comm.admissions.AdmissionsServer;
import com.hellblazer.delos.gorgoneion.comm.admissions.AdmissionsService;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.services.proto.ProtoEventObserver;
import com.hellblazer.delos.test.proto.ByteMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Enrolment of members that have rotated their keys since inception
 */
public class RotatedKeyEnrolmentTest {

    private final List<Router>     routers     = new ArrayList<>();
    private final List<Gorgoneion> gorgoneions = new ArrayList<>();

    @AfterEach
    public void after() {
        gorgoneions.forEach(Gorgoneion::close);
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
    }

    @Test
    public void rotatedClientEnrols() throws Exception {
        enrol(false, false);
    }

    @Test
    public void rotatedClientEnrolsWithRotatedMembers() throws Exception {
        enrol(true, false);
    }

    /** The members have never seen the client, and learn of its rotation from the log it presents */
    @Test
    public void unknownRotatedClientEnrols() throws Exception {
        enrol(false, true);
    }

    private void enrol(boolean rotateMembers, boolean unknown) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 7 });
        final var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        final var prefix = UUID.randomUUID().toString();
        final var members = IntStream.range(0, 7)
                                     .mapToObj(i -> new ControlledIdentifierMember(stereotomy.newIdentifier()))
                                     .toList();
        var builder = DynamicContext.<Member>newBuilder();
        builder.setCardinality(members.size());
        var context = builder.build();
        members.forEach(context::activate);
        if (rotateMembers) {
            members.forEach(m -> m.getIdentifier().rotate());
        }

        var observer = mock(ProtoEventObserver.class);
        final var testMessage = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("hello")).build();
        final var parameters = Parameters.newBuilder().setKerl(kerl).build();
        for (var m : members) {
            var router = new LocalServer(prefix, m).router(ServerConnectionCache.newBuilder().setTarget(2));
            router.start();
            routers.add(router);
            gorgoneions.add(new Gorgoneion(t -> true, (c, v) -> Any.pack(testMessage), parameters, m, context,
                                           observer, router, null));
        }

        var clients = unknown ? new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy)
                              : stereotomy;
        var client = new ControlledIdentifierMember(clients.newIdentifier());
        client.getIdentifier().rotate();

        var clientRouter = new LocalServer(prefix, client).router(ServerConnectionCache.newBuilder().setTarget(2));
        routers.add(clientRouter);
        var communications = clientRouter.create(client, context.getId(), mock(AdmissionsService.class), ":admissions",
                                                 r -> new AdmissionsServer(clientRouter.getClientIdentityProvider(), r,
                                                                           null), AdmissionsClient.getCreate(null),
                                                 Admissions.getLocalLoopback(client));
        clientRouter.start();

        var gorgoneionClient = new GorgoneionClient(client, _ -> Any.getDefaultInstance(), parameters.clock(),
                                                    communications.connect(members.getFirst()));
        var result = gorgoneionClient.apply(Duration.ofSeconds(30));

        assertInstanceOf(BootstrapResult.Success.class, result, () -> String.valueOf(result));
        var validations = ((BootstrapResult.Success) result).establishment().getValidations();
        assertTrue(validations.getValidationsCount() >= context.majority(),
                   "validations: " + validations.getValidationsCount());

        // Every validation is over the client's current establishment event, under the validator's current keys
        var presented = client.kerl();
        var latest = ProtobufEventFactory.from(presented.getEvents(presented.getEventsCount() - 1)).event();
        assertEquals(latest.getCoordinates(), EventCoordinates.from(validations.getCoordinates()));
        for (var validation : validations.getValidationsList()) {
            var validator = EventCoordinates.from(validation.getValidator());
            var current = kerl.getKeyState(validator.getIdentifier());
            assertTrue(new DefaultVerifier(current.getKeys()).verify(JohnHancock.from(validation.getSignature()),
                                                                     latest.getSignedBytes()),
                       "Validation does not cover the latest establishment event");
        }
        Mockito.verify(observer, Mockito.timeout(5_000).atLeast(context.majority()))
               .publish(Mockito.any(), Mockito.anyList());
    }
}
