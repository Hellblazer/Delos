/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy.services.grpc;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.Seal.DigestSeal;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import com.hellblazer.delos.stereotomy.processing.UnmetSigningThresholdException;
import com.hellblazer.delos.stereotomy.processing.UnmetWitnessThresholdException;
import com.hellblazer.delos.stereotomy.services.grpc.kerl.KERLAdapter;
import com.hellblazer.delos.stereotomy.services.grpc.kerl.KERLClient;
import com.hellblazer.delos.stereotomy.services.grpc.kerl.KERLServer;
import com.hellblazer.delos.stereotomy.services.grpc.kerl.KERLService;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLAdapter;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLService;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class TestKerlService {
    final StereotomyKeyStore ks = new MemKeyStore();
    KERL.AppendKERL kel;
    SecureRandom    secureRandom;
    private Router clientRouter;
    private Router serverRouter;

    @AfterEach
    public void after() {
        if (serverRouter != null) {
            serverRouter.close(Duration.ofSeconds(0));
            serverRouter = null;
        }
        if (clientRouter != null) {
            clientRouter.close(Duration.ofSeconds(0));
            clientRouter = null;
        }
    }

    @BeforeEach
    public void before() throws Exception {
        secureRandom = SecureRandom.getInstance("SHA1PRNG");
        secureRandom.setSeed(new byte[] { 0 });
        kel = new MemKERL(DigestAlgorithm.DEFAULT);
    }

    @Test
    public void kerl() throws Exception {
        var context = DigestAlgorithm.DEFAULT.getLast().prefix("foo");
        var client = setup(context);

        var service = new KERLAdapter(client, DigestAlgorithm.DEFAULT);
        Stereotomy controller = new StereotomyImpl(ks, service, secureRandom);

        var i = controller.newIdentifier();

        var digest = DigestAlgorithm.BLAKE3_256.digest("digest seal".getBytes());
        var event = EventCoordinates.of(kel.getKeyEvent(i.getLastEstablishmentEvent()));
        var seals = List.of(DigestSeal.construct(digest), DigestSeal.construct(digest), Seal.construct(event));

        i.rotate();
        i.seal(InteractionSpecification.newBuilder());
        i.rotate(RotationSpecification.newBuilder().addAllSeals(seals));
        i.seal(InteractionSpecification.newBuilder().addAllSeals(seals));
        i.rotate();
        i.rotate();

        var iKerl = service.kerl(i.getIdentifier());
        assertNotNull(iKerl);
        assertEquals(7, iKerl.size());
        assertEquals(KeyEvent.INCEPTION_TYPE, iKerl.get(0).event().getIlk());
        assertEquals(KeyEvent.ROTATION_TYPE, iKerl.get(1).event().getIlk());
        assertEquals(KeyEvent.INTERACTION_TYPE, iKerl.get(2).event().getIlk());
        assertEquals(KeyEvent.ROTATION_TYPE, iKerl.get(3).event().getIlk());
        assertEquals(KeyEvent.INTERACTION_TYPE, iKerl.get(4).event().getIlk());
        assertEquals(KeyEvent.ROTATION_TYPE, iKerl.get(5).event().getIlk());
        assertEquals(KeyEvent.ROTATION_TYPE, iKerl.get(6).event().getIlk());

        var keyState = service.getKeyState(i.getIdentifier());
        assertNotNull(keyState);
        assertEquals(kel.getKeyState(i.getIdentifier()), keyState);

        keyState = service.getKeyState(i.getCoordinates());
        assertNotNull(keyState);
        assertEquals(kel.getKeyState(i.getIdentifier()), keyState);
    }

    /** The client gives null for an empty answer */
    @Test
    public void whatIsNotThereIsNotAFailure() throws Exception {
        var known = new StereotomyImpl(ks, kel, secureRandom).newIdentifier().getCoordinates();
        var unknown = new StereotomyImpl(ks, new MemKERL(DigestAlgorithm.DEFAULT), secureRandom).newIdentifier()
                                                                                                .getCoordinates();
        var service = new KERLAdapter(setup(DigestAlgorithm.DEFAULT.getLast().prefix("foo")), DigestAlgorithm.DEFAULT);

        assertNotNull(service.getKeyEvent(known));
        for (var coordinates : List.of(known, unknown)) {
            assertTrue(service.getValidations(coordinates).isEmpty());
            assertTrue(service.getAttachment(coordinates).seals().isEmpty());
            assertTrue(service.getAttachment(coordinates).endorsements().isEmpty());
        }
        assertNull(service.getKeyEvent(unknown));
        assertNull(service.getKeyState(unknown));
        assertNull(service.getKeyState(unknown.getIdentifier()));
        assertNull(service.getKeyStateWithAttachments(unknown));
        assertNull(service.getKeyStateWithEndorsementsAndValidations(unknown));
        assertTrue(service.kerl(unknown.getIdentifier()).isEmpty());
        assertNotNull(service.getKeyStateWithAttachments(known));
        assertNotNull(service.getKeyStateWithEndorsementsAndValidations(known));
    }

    /** Else whoever made the event takes it for one that may be appended, and tries it again for good */
    @Test
    public void aRefusalArrivesAsOne() throws Exception {
        var refused = new InvalidKeyEventException("refused here");
        var failure = new AtomicReference<RuntimeException>(refused);
        var log = new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public KeyState append(KeyEvent event) {
                throw failure.get();
            }

            @Override
            public List<KeyState> append(List<KeyEvent> events, List<AttachmentEvent> attachments) {
                throw failure.get();
            }
        };
        var event = kel.getKeyEvent(new StereotomyImpl(ks, kel, secureRandom).newIdentifier().getCoordinates());
        kel = log;
        var service = new KERLAdapter(setup(DigestAlgorithm.DEFAULT.getLast().prefix("foo")), DigestAlgorithm.DEFAULT);

        for (var e : List.of(refused, new UnmetSigningThresholdException(event),
                             new UnmetWitnessThresholdException(event))) {
            failure.set(e);
            assertEquals(e.getMessage(),
                         assertThrows(InvalidKeyEventException.class, () -> service.append(event)).getMessage());
            assertThrows(InvalidKeyEventException.class, () -> service.append(List.of(event), List.of()));
        }
        failure.set(new IllegalStateException("not now"));
        assertThrows(StatusRuntimeException.class, () -> service.append(event));
        assertThrows(StatusRuntimeException.class, () -> service.append(List.of(event), List.of()));
    }

    private KERLService setup(Digest context) throws Exception {
        var prefix = UUID.randomUUID().toString();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);

        var serverMember = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var clientMember = new ControlledIdentifierMember(stereotomy.newIdentifier());

        var builder = ServerConnectionCache.newBuilder();
        serverRouter = new LocalServer(prefix, serverMember).router(builder);
        clientRouter = new LocalServer(prefix, clientMember).router(builder);

        serverRouter.start();
        clientRouter.start();

        ProtoKERLService protoService = new ProtoKERLAdapter(kel);

        serverRouter.create(serverMember, context, protoService, protoService.getClass().getCanonicalName(),
                            r -> new KERLServer(r, null), null, null);

        var clientComms = clientRouter.create(clientMember, context, protoService,
                                              protoService.getClass().getCanonicalName(), r -> new KERLServer(r, null),
                                              KERLClient.getCreate(Duration.ofSeconds(10), null), null);

        var client = clientComms.connect(serverMember);
        return client;
    }
}
