/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SigningThreshold;
import com.hellblazer.delos.cryptography.SigningThreshold.Unweighted;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.Seal.DigestSeal;
import com.hellblazer.delos.stereotomy.event.Seal.EventSeal;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.KeyConfigurationDigester;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Hex;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class KerlTest extends AbstractDhtTest {
    private SecureRandom secureRandom;

    @BeforeEach
    public void beforeIt() throws Exception {
        secureRandom = SecureRandom.getInstance("SHA1PRNG");
        secureRandom.setSeed(new byte[] { 0 });
    }

    @Test
    public void delegated() throws Exception {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(dht -> dht.start(Duration.ofSeconds(1)));

        var kerl = dhts.firstEntry().getValue().asKERL();

        var ks = new MemKeyStore();
        Stereotomy controller = new StereotomyImpl(ks, kerl, secureRandom);

        ControlledIdentifier<? extends Identifier> base = controller.newIdentifier();

        var opti2 = base.newIdentifier(IdentifierSpecification.newBuilder());
        ControlledIdentifier<? extends Identifier> delegated = opti2;

        // identifier
        assertInstanceOf(SelfAddressingIdentifier.class, delegated.getIdentifier());
        var sap = (SelfAddressingIdentifier) delegated.getIdentifier();
        assertEquals(DigestAlgorithm.DEFAULT, sap.getDigest().getAlgorithm());
        assertNotNull(sap.getDigest().getBytes());
        assertTrue(sap.getDigest().getBytes().length > 0, "Identifier hash should not be empty");

        assertEquals(1, ((Unweighted) delegated.getSigningThreshold()).getThreshold());

        // keys
        assertEquals(1, delegated.getKeys().size());
        assertNotNull(delegated.getKeys().get(0));

        EstablishmentEvent lastEstablishmentEvent = (EstablishmentEvent) kerl.getKeyEvent(
        delegated.getLastEstablishmentEvent());
        assertEquals(delegated.getKeys().get(0), lastEstablishmentEvent.getKeys().get(0));

        var keyCoordinates = KeyCoordinates.of(lastEstablishmentEvent, 0);
        var keyStoreKeyPair = ks.getKey(keyCoordinates);
        assertTrue(keyStoreKeyPair.isPresent());
        assertEquals(keyStoreKeyPair.get().getPublic(), delegated.getKeys().get(0));

        // nextKeys
        assertTrue(delegated.getNextKeyConfigurationDigest().isPresent());
        var keyStoreNextKeyPair = ks.getNextKey(keyCoordinates);
        assertTrue(keyStoreNextKeyPair.isPresent());
        var expectedNextKeys = KeyConfigurationDigester.digest(SigningThreshold.unweighted(1),
                                                               List.of(keyStoreNextKeyPair.get().getPublic()),
                                                               delegated.getNextKeyConfigurationDigest()
                                                                        .get()
                                                                        .getAlgorithm());
        assertEquals(expectedNextKeys, delegated.getNextKeyConfigurationDigest().get());

        // witnesses
        assertEquals(0, delegated.getWitnessThreshold());
        assertEquals(0, delegated.getWitnesses().size());

        // config
        assertEquals(0, delegated.configurationTraits().size());

        // lastEstablishmentEvent
        assertEquals(delegated.getIdentifier(), lastEstablishmentEvent.getIdentifier());
        assertEquals(ULong.valueOf(0), lastEstablishmentEvent.getSequenceNumber());
        assertEquals(lastEstablishmentEvent.hash(DigestAlgorithm.DEFAULT), delegated.getDigest());

        // lastEvent
        assertNull(kerl.getKeyEvent(delegated.getLastEvent()));

        // delegation
        assertTrue(delegated.getDelegatingIdentifier().isPresent());
        assertNotEquals(Identifier.NONE, delegated.getDelegatingIdentifier().get());
        assertTrue(delegated.isDelegated());

        var digest = DigestAlgorithm.BLAKE3_256.digest("digest seal".getBytes());
        var event = EventCoordinates.of(kerl.getKeyEvent(delegated.getLastEstablishmentEvent()));
        var seals = List.of(DigestSeal.construct(digest), DigestSeal.construct(digest), Seal.construct(event));

        rotate(base, delegated, RotationSpecification.newBuilder());
        delegated.seal(InteractionSpecification.newBuilder());
        rotate(base, delegated, RotationSpecification.newBuilder().addAllSeals(seals));
        delegated.seal(InteractionSpecification.newBuilder().addAllSeals(seals));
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
    public void direct() throws Exception {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(dht -> dht.start(Duration.ofSeconds(1)));

        var kerl = dhts.firstEntry().getValue().asKERL();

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
        var iKerl = kerl.kerl(i.getIdentifier());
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
