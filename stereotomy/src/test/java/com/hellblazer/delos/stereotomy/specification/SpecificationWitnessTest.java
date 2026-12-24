/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy.specification;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.identifier.BasicIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The witnesses of a specification, and the builders that are cloned from one
 *
 * @author hal.hildebrand
 */
public class SpecificationWitnessTest {
    private final SecureRandom          entropy;
    private final List<BasicIdentifier> witnesses;

    public SpecificationWitnessTest() throws Exception {
        entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        witnesses = Stream.generate(
        () -> new BasicIdentifier(SignatureAlgorithm.DEFAULT.generateKeyPair(entropy).getPublic())).limit(3).toList();
    }

    @Test
    public void aBuilderMakesMoreThanOneIdentifier() {
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var specification = IdentifierSpecification.newBuilder().setWitnesses(witnesses);
        var first = stereotomy.newIdentifier(specification);
        var second = stereotomy.newIdentifier(specification);

        assertNotEquals(first.getIdentifier(), second.getIdentifier());
        for (var identifier : List.of(first, second)) {
            assertEquals(1, identifier.getKeys().size());
            assertEquals(witnesses, identifier.getWitnesses());
            assertEquals(2, identifier.getWitnessThreshold());
        }
        assertNotEquals(first.getKeys(), second.getKeys());
    }

    @Test
    public void rotationKeepsTheWitnessThreshold() {
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var identifier = stereotomy.newIdentifier(IdentifierSpecification.newBuilder().setWitnesses(witnesses));
        var specification = RotationSpecification.newBuilder();
        for (int i = 0; i < 2; i++) {
            identifier.rotate(specification);
            assertEquals(ULong.valueOf(i + 1), identifier.getSequenceNumber());
            assertEquals(witnesses, identifier.getWitnesses());
            assertEquals(2, identifier.getWitnessThreshold());
            assertEquals(1, identifier.getKeys().size());
        }
        identifier.rotate(RotationSpecification.newBuilder().setWitnessThreshold(3));
        assertEquals(3, identifier.getWitnessThreshold());
    }

    @Test
    public void aClonedInteractionHasItsOwnSeals() {
        var specification = InteractionSpecification.newBuilder();
        specification.clone().addAllSeals(List.of(Seal.DigestSeal.construct(DigestAlgorithm.DEFAULT.getLast())));
        assertTrue(specification.getSeals().isEmpty());
    }

    @Test
    public void setWitnessesReplacesTheWitnesses() {
        var specification = IdentifierSpecification.newBuilder();
        specification.setWitnesses(witnesses);
        assertEquals(witnesses, specification.getWitnesses());
        assertEquals(3, witnesses.size());

        var clone = specification.clone().setWitnesses(witnesses.subList(0, 1));
        assertEquals(witnesses.subList(0, 1), clone.getWitnesses());
        clone.setWitness(witnesses.get(2));
        assertEquals(witnesses, specification.getWitnesses());
    }
}
