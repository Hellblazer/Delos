/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model.stereotomy;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.SigningThreshold;
import com.hellblazer.delos.cryptography.SigningThreshold.Unweighted;
import com.hellblazer.delos.model.Domain;
import com.hellblazer.delos.state.Emulator;
import com.hellblazer.delos.state.Mutator;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.Seal.DigestSeal;
import com.hellblazer.delos.stereotomy.event.Seal.EventSeal;
import com.hellblazer.delos.stereotomy.event.protobuf.AttachmentEventImpl;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.KeyConfigurationDigester;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Hex;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static com.hellblazer.delos.stereotomy.schema.tables.Validation.VALIDATION;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * @author hal.hildebrand
 */
public class ShardedKERLTest {
    private SecureRandom secureRandom;

    @BeforeEach
    public void before() throws Exception {
        secureRandom = SecureRandom.getInstance("SHA1PRNG");
        secureRandom.setSeed(new byte[] { 0 });
    }

    @Test
    public void delegated() throws Exception {
        Duration timeout = Duration.ofSeconds(1000);
        Digest fixedBase = DigestAlgorithm.DEFAULT.getOrigin().prefix(0L);
        Emulator emmy = new Emulator(fixedBase);
        emmy.start(Domain.boostrapMigration());

        ShardedKERL kerl = new ShardedKERL(emmy.newConnector(), emmy.getMutator(), timeout, DigestAlgorithm.DEFAULT);

        var ks = new MemKeyStore();
        Stereotomy controller = new StereotomyImpl(ks, kerl, secureRandom);

        ControlledIdentifier<? extends Identifier> base = controller.newIdentifier();

        var opti2 = base.newIdentifier(IdentifierSpecification.newBuilder());
        ControlledIdentifier<? extends Identifier> identifier = opti2;

        // identifier
        assertInstanceOf(SelfAddressingIdentifier.class, identifier.getIdentifier());
        var sap = (SelfAddressingIdentifier) identifier.getIdentifier();
        assertEquals(DigestAlgorithm.DEFAULT, sap.getDigest().getAlgorithm());
        // Updated hash value for deterministic Emulator with fixed base
        assertEquals("7afeaeec412e4f1b4c6686931e00da3f585225f1fc1bf444d0479351814c13a9",
                     Hex.hex(sap.getDigest().getBytes()));

        assertEquals(1, ((Unweighted) identifier.getSigningThreshold()).getThreshold());

        // keys
        assertEquals(1, identifier.getKeys().size());
        assertNotNull(identifier.getKeys().get(0));

        EstablishmentEvent lastEstablishmentEvent = (EstablishmentEvent) kerl.getKeyEvent(
        identifier.getLastEstablishmentEvent());
        assertEquals(identifier.getKeys().get(0), lastEstablishmentEvent.getKeys().get(0));

        var keyCoordinates = KeyCoordinates.of(lastEstablishmentEvent, 0);
        var keyStoreKeyPair = ks.getKey(keyCoordinates);
        assertTrue(keyStoreKeyPair.isPresent());
        assertEquals(keyStoreKeyPair.get().getPublic(), identifier.getKeys().get(0));

        // nextKeys
        assertTrue(identifier.getNextKeyConfigurationDigest().isPresent());
        var keyStoreNextKeyPair = ks.getNextKey(keyCoordinates);
        assertTrue(keyStoreNextKeyPair.isPresent());
        var expectedNextKeys = KeyConfigurationDigester.digest(SigningThreshold.unweighted(1),
                                                               List.of(keyStoreNextKeyPair.get().getPublic()),
                                                               identifier.getNextKeyConfigurationDigest()
                                                                         .get()
                                                                         .getAlgorithm());
        assertEquals(expectedNextKeys, identifier.getNextKeyConfigurationDigest().get());

        // witnesses
        assertEquals(0, identifier.getWitnessThreshold());
        assertEquals(0, identifier.getWitnesses().size());

        // config
        assertEquals(0, identifier.configurationTraits().size());

        // lastEstablishmentEvent
        assertEquals(identifier.getIdentifier(), lastEstablishmentEvent.getIdentifier());
        assertEquals(ULong.valueOf(0), lastEstablishmentEvent.getSequenceNumber());
        assertEquals(lastEstablishmentEvent.hash(DigestAlgorithm.DEFAULT), identifier.getDigest());

        // lastEvent
        assertNull(kerl.getKeyEvent(identifier.getLastEvent()));

        // delegation
        assertTrue(identifier.getDelegatingIdentifier().isPresent());
        assertTrue(identifier.isDelegated());

        var digest = DigestAlgorithm.BLAKE3_256.digest("digest seal".getBytes());
        var event = EventCoordinates.of(kerl.getKeyEvent(identifier.getLastEstablishmentEvent()));
        var seals = List.of(DigestSeal.construct(digest), DigestSeal.construct(digest), Seal.construct(event));

        rotate(base, identifier, RotationSpecification.newBuilder());
        identifier.seal(InteractionSpecification.newBuilder());
        rotate(base, identifier, RotationSpecification.newBuilder().addAllSeals(seals));
        identifier.seal(InteractionSpecification.newBuilder().addAllSeals(seals));
        assertEquals(4, kerl.getKeyState(identifier.getIdentifier()).getSequenceNumber().intValue());
    }

    /** A delegate rotates with the seal of its delegator */
    private static void rotate(ControlledIdentifier<?> delegator, ControlledIdentifier<?> delegate,
                               RotationSpecification.Builder specification) {
        var rotation = delegate.delegateRotate(specification);
        var sealing = delegator.seal(InteractionSpecification.newBuilder().addAllSeals(List.of(
        EventSeal.construct(rotation.getIdentifier(), rotation.hash(DigestAlgorithm.DEFAULT),
                            rotation.getSequenceNumber().longValue()))));
        delegate.commit(rotation, ProtobufEventFactory.INSTANCE.attachment(rotation, new AttachmentImpl(
        EventSeal.construct(sealing.getIdentifier(), sealing.getDigest(), sealing.getSequenceNumber().longValue()))));
    }

    @Test
    public void aDelegateWithoutASealIsNotTaken() throws Exception {
        Emulator emmy = new Emulator();
        emmy.start(Domain.boostrapMigration());
        var kerl = new ShardedKERL(emmy.newConnector(), emmy.getMutator(), Duration.ofSeconds(60),
                                   DigestAlgorithm.DEFAULT);
        var delegator = new StereotomyImpl(new MemKeyStore(), kerl, secureRandom).newIdentifier();
        var claim = new StereotomyImpl(new MemKeyStore(), kerl, secureRandom).newDelegatedIdentifier(
        delegator.getIdentifier(), IdentifierSpecification.newBuilder());

        assertThrows(RuntimeException.class, () -> kerl.append(claim));
        assertThrows(RuntimeException.class, () -> kerl.append(List.of(claim), List.of()));
        assertNull(kerl.getKeyState(claim.getIdentifier()));

        delegator.seal(InteractionSpecification.newBuilder().addAllSeals(List.of(
        EventSeal.construct(claim.getIdentifier(), claim.hash(DigestAlgorithm.DEFAULT), 0))));
        assertNotNull(kerl.append(claim));
        assertNotNull(kerl.getKeyState(claim.getIdentifier()));
    }

    // Without idempotency keys, as in a group that has not enabled them
    @Test
    public void attachmentsAreStoredWithoutIdempotencyKeys() throws Exception {
        Emulator emmy = new Emulator();
        emmy.start(Domain.boostrapMigration());
        ShardedKERL kerl = new ShardedKERL(emmy.newConnector(), emmy.getMutator(), Duration.ofSeconds(60),
                                           DigestAlgorithm.DEFAULT);
        var identifier = new StereotomyImpl(new MemKeyStore(), kerl, secureRandom).newIdentifier();
        var coordinates = EventCoordinates.of(kerl.getKeyEvent(identifier.getLastEstablishmentEvent()));
        var signature = JohnHancock.nullSignature(SignatureAlgorithm.DEFAULT);
        var attachment = new AttachmentEventImpl(
        com.hellblazer.delos.stereotomy.event.proto.AttachmentEvent.newBuilder()
                                                                   .setCoordinates(coordinates.toEventCoords())
                                                                   .setAttachment(
                                                                   com.hellblazer.delos.stereotomy.event.proto.Attachment.newBuilder()
                                                                                                                         .putEndorsements(
                                                                                                                         1,
                                                                                                                         signature.toSig()))
                                                                   .build());

        kerl.append(List.of(attachment));
        assertEquals(Set.of(1), kerl.getAttachment(coordinates).endorsements().keySet());

        kerl.append(List.of(), List.of(attachment));
        assertEquals(Set.of(1), kerl.getAttachment(coordinates).endorsements().keySet());
    }

    @Test
    public void appendValidationsPersists() throws Exception {
        Duration timeout = Duration.ofSeconds(1000);
        Emulator emmy = new Emulator();
        emmy.start(Domain.boostrapMigration());

        ShardedKERL kerl = new ShardedKERL(emmy.newConnector(), emmy.getMutator(), timeout, DigestAlgorithm.DEFAULT);

        var ks = new MemKeyStore();
        Stereotomy controller = new StereotomyImpl(ks, kerl, secureRandom);
        ControlledIdentifier<? extends Identifier> identifier = controller.newIdentifier();

        // Get inception event coordinates
        EstablishmentEvent inceptionEvent = (EstablishmentEvent) kerl.getKeyEvent(
        identifier.getLastEstablishmentEvent());
        EventCoordinates coordinates = EventCoordinates.of(inceptionEvent);

        // Build a minimal validation: a single null-signature keyed by the same coordinates
        JohnHancock sig = JohnHancock.nullSignature(SignatureAlgorithm.DEFAULT);
        Map<EventCoordinates, JohnHancock> validations = Map.of(coordinates, sig);

        // Before: no validations
        try (var conn = emmy.newConnector()) {
            var dsl = DSL.using(conn, SQLDialect.H2);
            int before = dsl.selectCount().from(VALIDATION).fetchOne(0, int.class);
            assertEquals(0, before, "No validations should exist before appendValidations");
        }

        // Act: call appendValidations — must not throw and must not be a null stub
        kerl.appendValidations(coordinates, validations);

        // After: validation record persisted
        try (var conn = emmy.newConnector()) {
            var dsl = DSL.using(conn, SQLDialect.H2);
            int after = dsl.selectCount().from(VALIDATION).fetchOne(0, int.class);
            assertEquals(1, after, "appendValidations must persist validation records");
        }
    }

    @Test
    public void appendValidationsEmptyIsNoOp() throws Exception {
        Duration timeout = Duration.ofSeconds(1000);
        Emulator emmy = new Emulator();
        emmy.start(Domain.boostrapMigration());

        ShardedKERL kerl = new ShardedKERL(emmy.newConnector(), emmy.getMutator(), timeout, DigestAlgorithm.DEFAULT);

        var ks = new MemKeyStore();
        Stereotomy controller = new StereotomyImpl(ks, kerl, secureRandom);
        ControlledIdentifier<? extends Identifier> identifier = controller.newIdentifier();

        EstablishmentEvent inceptionEvent = (EstablishmentEvent) kerl.getKeyEvent(
        identifier.getLastEstablishmentEvent());
        EventCoordinates coordinates = EventCoordinates.of(inceptionEvent);

        // Empty map: should complete without error (UniKERL.appendValidations returns early)
        assertDoesNotThrow(() -> kerl.appendValidations(coordinates, Map.of()),
                           "appendValidations with empty map must not throw");

        try (var conn = emmy.newConnector()) {
            var dsl = DSL.using(conn, SQLDialect.H2);
            int count = dsl.selectCount().from(VALIDATION).fetchOne(0, int.class);
            assertEquals(0, count, "Empty validations map must not insert any records");
        }
    }

    /** An empty list of attachments is an SQL array like any other: the replicas read no Java objects */
    @Test
    public void anEmptyListOfAttachmentsIsTaken() throws Exception {
        var emmy = new Emulator();
        emmy.start(Domain.boostrapMigration());
        var kerl = new ShardedKERL(emmy.newConnector(), emmy.getMutator(), Duration.ofSeconds(10),
                                   DigestAlgorithm.DEFAULT);
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var identifier = new StereotomyImpl(new MemKeyStore(), source, secureRandom).newIdentifier();
        var inception = source.getKeyEvent(identifier.getCoordinates());

        assertDoesNotThrow(() -> kerl.append(List.<AttachmentEvent>of()));
        assertEquals(1, kerl.append(List.of(inception), List.of()).size());
        assertNotNull(kerl.getKeyState(identifier.getIdentifier()));
    }

    /** Whoever stops waiting does not know whether the log has it, and must not go on as if it had */
    @Test
    public void anInterruptedAppendIsUnanswered() throws Exception {
        var emmy = new Emulator();
        emmy.start(Domain.boostrapMigration());
        var mutator = emmy.getMutator();
        var silent = mock(Mutator.class, call -> call.getMethod().getReturnType().equals(CompletableFuture.class)
                                                 ? new CompletableFuture<>()
                                                 : call.getMethod().invoke(mutator, call.getRawArguments()));
        var kerl = new ShardedKERL(emmy.newConnector(), silent, Duration.ofSeconds(10), DigestAlgorithm.DEFAULT);
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var event = source.getKeyEvent(
        new StereotomyImpl(new MemKeyStore(), source, secureRandom).newIdentifier().getCoordinates());
        var signature = JohnHancock.nullSignature(SignatureAlgorithm.DEFAULT);

        for (Executable append : List.<Executable>of(() -> kerl.append(event), () -> kerl.append(List.of()),
                                                     () -> kerl.appendValidations(event.getCoordinates(),
                                                                                  Map.of(event.getCoordinates(),
                                                                                         signature)))) {
            Thread.currentThread().interrupt();
            try {
                assertInstanceOf(Unanswered.class, assertThrows(RuntimeException.class, append));
            } finally {
                assertTrue(Thread.interrupted(), "whoever waits further up has to know too");
            }
        }
    }

    /** Someone else has the current key and was first. The owner learns of it, and its rotation settles it */
    @Test
    public void theOwnerRotatesAfterAConflict() throws Exception {
        var emmy = new Emulator();
        emmy.start(Domain.boostrapMigration());
        var kerl = new ShardedKERL(emmy.newConnector(), emmy.getMutator(), Duration.ofSeconds(10),
                                   DigestAlgorithm.DEFAULT);
        var keys = new MemKeyStore();
        var owner = new StereotomyImpl(keys, kerl, secureRandom).newIdentifier();
        owner.seal(InteractionSpecification.newBuilder());
        var own = kerl.getKeyEvent(owner.getCoordinates());
        var key = keys.getKey(KeyCoordinates.of(owner.getLastEstablishingEvent(), 0)).orElseThrow();
        kerl.append(ProtobufEventFactory.INSTANCE.interaction(
        InteractionSpecification.newBuilder()
                                .setPriorEventDigest(own.hash(DigestAlgorithm.DEFAULT))
                                .setLastEvent(own.getCoordinates())
                                .setIdentifier(owner.getIdentifier())
                                .addAllSeals(List.of(DigestSeal.construct(DigestAlgorithm.DEFAULT.digest("other"))))
                                .setSigner(new Signer.SignerImpl(key.getPrivate(), ULong.MIN))
                                .build()));

        assertThrows(InvalidKeyEventException.class, () -> owner.seal(InteractionSpecification.newBuilder()));
        assertEquals(1, keys.getInteractions(owner.getIdentifier()).size());
        owner.rotate();
        owner.seal(InteractionSpecification.newBuilder());
        var log = kerl.kerl(owner.getIdentifier());
        assertEquals(4, log.size());
        assertEquals(own.toKeyEvent_(), log.get(1).event().toKeyEvent_());
        assertEquals(KeyEvent.ROTATION_TYPE, log.get(2).event().getIlk());
    }

    /** The other one is in the place of an interaction of the owner, which comes with the rotation */
    @Test
    public void aRotationBringsTheInteractionsOfItsOwner() throws Exception {
        var emmy = new Emulator();
        emmy.start(Domain.boostrapMigration());
        var kerl = new ShardedKERL(emmy.newConnector(), emmy.getMutator(), Duration.ofSeconds(10),
                                   DigestAlgorithm.DEFAULT);
        var keys = new MemKeyStore();
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var owner = new StereotomyImpl(keys, source, secureRandom).newIdentifier();
        var identifier = owner.getIdentifier();
        var inception = source.getKeyEvent(owner.getCoordinates());
        var key = keys.getKey(KeyCoordinates.of(owner.getLastEstablishingEvent(), 0)).orElseThrow();
        owner.seal(InteractionSpecification.newBuilder());
        var own = source.getKeyEvent(owner.getCoordinates());
        kerl.append(inception);
        kerl.append(ProtobufEventFactory.INSTANCE.interaction(
        InteractionSpecification.newBuilder()
                                .setPriorEventDigest(inception.hash(DigestAlgorithm.DEFAULT))
                                .setLastEvent(inception.getCoordinates())
                                .setIdentifier(identifier)
                                .addAllSeals(List.of(DigestSeal.construct(DigestAlgorithm.DEFAULT.digest("other"))))
                                .setSigner(new Signer.SignerImpl(key.getPrivate(), ULong.MIN))
                                .build()));

        new StereotomyImpl(keys, kerl, secureRandom).controlOf(identifier).rotate();
        var log = kerl.kerl(identifier);
        assertEquals(3, log.size());
        assertEquals(own.toKeyEvent_(), log.get(1).event().toKeyEvent_());
        assertEquals(KeyEvent.ROTATION_TYPE, log.get(2).event().getIlk());
    }

    @Test
    public void direct() throws Exception {
        Duration timeout = Duration.ofSeconds(1);
        Emulator emmy = new Emulator();
        emmy.start(Domain.boostrapMigration());

        ShardedKERL kerl = new ShardedKERL(emmy.newConnector(), emmy.getMutator(), timeout, DigestAlgorithm.DEFAULT);

        Stereotomy controller = new StereotomyImpl(new MemKeyStore(), kerl, secureRandom);

        var i = controller.newIdentifier();

        var digest = DigestAlgorithm.BLAKE3_256.digest("digest seal".getBytes());
        var event = EventCoordinates.of(kerl.getKeyEvent(i.getLastEstablishmentEvent()));
        var seals = List.of(DigestSeal.construct(digest), DigestSeal.construct(digest), Seal.construct(event));

        i.rotate();
        i.seal(InteractionSpecification.newBuilder());
        i.rotate(RotationSpecification.newBuilder().addAllSeals(seals));
        i.seal(InteractionSpecification.newBuilder().addAllSeals(seals));
        i.rotate();
        i.rotate();
        var opti = kerl.kerl(i.getIdentifier());
        assertNotNull(opti);
        assertNotNull(opti);
        var iKerl = opti;
        assertEquals(7, iKerl.size());
        assertEquals(KeyEvent.INCEPTION_TYPE, iKerl.get(0).event().getIlk());
        assertEquals(KeyEvent.ROTATION_TYPE, iKerl.get(1).event().getIlk());
        assertEquals(KeyEvent.INTERACTION_TYPE, iKerl.get(2).event().getIlk());
        assertEquals(KeyEvent.ROTATION_TYPE, iKerl.get(3).event().getIlk());
        assertEquals(KeyEvent.INTERACTION_TYPE, iKerl.get(4).event().getIlk());
        assertEquals(KeyEvent.ROTATION_TYPE, iKerl.get(5).event().getIlk());
        assertEquals(KeyEvent.ROTATION_TYPE, iKerl.get(6).event().getIlk());

    }
}
