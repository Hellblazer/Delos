/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author hal.hildebrand
 */
public class AniTest extends AbstractDhtTest {

    @Test
    public void smokin() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 7, 7, 7 });

        routers.values().forEach(lr -> lr.start());
        dhts.values().forEach(e -> e.start(Duration.ofSeconds(1)));

        var dht = dhts.firstEntry().getValue();

        Map<SigningMember, Ani> anis = dhts.entrySet()
                                           .stream()
                                           .collect(Collectors.toMap(e -> e.getKey(), e -> new Ani(e.getKey().getId(),
                                                                                                   dhts.get(e.getKey())
                                                                                                       .asKERL())));
        var ani = anis.values().stream().findFirst().get();

        // inception
        var specification = IdentifierSpecification.newBuilder();
        var initialKeyPair = specification.getSignatureAlgorithm().generateKeyPair(entropy);
        var nextKeyPair = specification.getSignatureAlgorithm().generateKeyPair(entropy);
        var inception = inception(specification, initialKeyPair, factory, nextKeyPair);

        dht.append(Collections.singletonList(inception.toKeyEvent_()));
        assertTrue(ani.eventValidation(Duration.ofSeconds(10)).validate(inception));
        // every member finds the event, the one that knows of no other member as well
        for (var each : dhts.values()) {
            assertEquals(inception.toKeyEvent_(), each.getKeyEvent(inception.getCoordinates().toEventCoords()));
        }
    }

    @Test
    public void anUnknownIdentifierIsNotValid() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var elsewhere = new MemKERL(DigestAlgorithm.DEFAULT);
        var identifier = new StereotomyImpl(new MemKeyStore(), elsewhere, entropy).newIdentifier();
        var ani = new Ani(DigestAlgorithm.DEFAULT.getOrigin(), new MemKERL(DigestAlgorithm.DEFAULT));
        var validation = ani.eventValidation(Duration.ofSeconds(10));

        assertFalse(validation.validate(identifier.getIdentifier()));
        assertFalse(validation.validate(identifier.getLastEstablishingEvent()));
    }

    /** The coordinates of an event name the one before, so two events can have the same */
    @Test
    public void anotherEventInTheSamePlaceIsNotValid() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 8, 8, 8 });
        var specification = IdentifierSpecification.newBuilder();
        var algorithm = specification.getSignatureAlgorithm();
        var next = algorithm.generateKeyPair(entropy);
        var inception = inception(specification, algorithm.generateKeyPair(entropy), factory, next);
        var digest = inception.hash(DigestAlgorithm.DEFAULT);
        var stored = rotation(next, digest, inception, algorithm.generateKeyPair(entropy), factory);
        var other = rotation(next, digest, inception, algorithm.generateKeyPair(entropy), factory);
        assertEquals(stored.getCoordinates(), other.getCoordinates());

        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        kerl.append(inception);
        kerl.append(stored);
        var validation = new Ani(DigestAlgorithm.DEFAULT.getOrigin(), kerl).eventValidation(Duration.ofSeconds(10));
        assertTrue(validation.validate(stored));
        assertFalse(validation.validate(other));
    }
}
