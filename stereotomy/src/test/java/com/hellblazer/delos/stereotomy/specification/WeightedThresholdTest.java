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
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.SigningThreshold;
import com.hellblazer.delos.cryptography.SigningThreshold.Weighted.Weight;
import com.hellblazer.delos.stereotomy.event.InceptionEvent;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.KeyConfigurationDigester;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.SecureRandom;
import java.util.List;
import java.util.stream.Stream;

import static com.hellblazer.delos.cryptography.SigningThreshold.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Identifiers whose keys have weights
 *
 * @author hal.hildebrand
 */
public class WeightedThresholdTest {
    private final SecureRandom  entropy;
    private final List<KeyPair> keys;

    public WeightedThresholdTest() throws Exception {
        entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        keys = Stream.generate(() -> SignatureAlgorithm.DEFAULT.generateKeyPair(entropy)).limit(3).toList();
    }

    @Test
    public void aWeightedIdentifierIsAppended() {
        for (var threshold : List.of(weighted("1/2", "1/2", "1/2"), weighted("1", "1/3", "2/3"),
                                     weighted(group("1/2", "1/2"), group("1")))) {
            var event = inception(threshold, 3);
            var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
            assertNotNull(kerl.append(event));

            var state = kerl.getKeyState(event.getIdentifier());
            assertEquals(threshold, state.getSigningThreshold());
            assertArrayEquals(KeyConfigurationDigester.signingThresholdRepresentation(threshold),
                              KeyConfigurationDigester.signingThresholdRepresentation(state.getSigningThreshold()));
        }
    }

    @Test
    public void tooLittleWeightIsRefused() {
        // the first two of the keys sign
        var signer = signer(2);
        for (var enough : List.of(true, false)) {
            var event = inception(enough ? weighted("1/2", "1/2", "1/2") : weighted("1/4", "1/4", "1/2"), 3);
            var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
            var state = kerl.append(event);
            var next = new ProtobufEventFactory().interaction(InteractionSpecification.newBuilder()
                                                                                      .setLastEvent(state.getCoordinates())
                                                                                      .setIdentifier(state.getIdentifier())
                                                                                      .setSigner(signer)
                                                                                      .setPriorEventDigest(state.getDigest())
                                                                                      .build());
            if (enough) {
                assertNotNull(kerl.append(next));
            } else {
                assertThrows(InvalidKeyEventException.class, () -> kerl.append(next));
            }
        }
    }

    @Test
    public void weightsThatCannotBeMetAreRefused() {
        for (var threshold : List.of(of(1, 4, 1, 4, 1, 4), of(-1, 2, 2, 1, 1, 1), of(1, -2, 2, 1, 1, 1),
                                     of(0, 1, 1, 1, 1, 1), of(1, MAX_DENOMINATOR + 1, 1, 1, 1, 1))) {
            var event = inception(threshold, 3);
            assertThrows(InvalidKeyEventException.class, () -> new MemKERL(DigestAlgorithm.DEFAULT).append(event));
        }
    }

    @Test
    public void aThresholdThatNeedsNoSignatureIsRefused() {
        var event = inception(SigningThreshold.unweighted(0), 1);
        assertThrows(InvalidKeyEventException.class, () -> new MemKERL(DigestAlgorithm.DEFAULT).append(event));
    }

    @Test
    public void aRepeatedKeyIsRefused() {
        var key = keys.getFirst();
        var specification = IdentifierSpecification.newBuilder()
                                                   .setKeys(List.of(key.getPublic(), key.getPublic()))
                                                   .setNextKeys(List.of(key.getPublic()))
                                                   .setSigningThreshold(SigningThreshold.unweighted(2))
                                                   .setSigner(new Signer.SignerImpl(
                                                   List.of(key.getPrivate(), key.getPrivate()), ULong.MIN))
                                                   .build();
        var event = new ProtobufEventFactory().inception(Identifier.NONE, specification);
        assertThrows(InvalidKeyEventException.class, () -> new MemKERL(DigestAlgorithm.DEFAULT).append(event));
    }

    @Test
    public void theNextThresholdIsForTheNextKeys() {
        var one = List.of(keys.getFirst().getPublic());
        var three = keys.stream().map(KeyPair::getPublic).toList();
        var threshold = weighted("1/2", "1/2", "1/2");
        // one key now, three next
        IdentifierSpecification.newBuilder()
                               .setKeys(one)
                               .setNextKeys(three)
                               .setNextSigningThreshold(threshold)
                               .setSigner(signer(1))
                               .build();
        // three keys now, one next
        assertThrows(IllegalArgumentException.class, () -> IdentifierSpecification.newBuilder()
                                                                                  .setKeys(three)
                                                                                  .setNextKeys(one)
                                                                                  .setNextSigningThreshold(threshold)
                                                                                  .setSigner(signer(3))
                                                                                  .build());
        assertThrows(IllegalArgumentException.class, () -> IdentifierSpecification.newBuilder()
                                                                                  .setKeys(three)
                                                                                  .setNextKeys(one)
                                                                                  .setNextSigningThreshold(2)
                                                                                  .setSigner(signer(3))
                                                                                  .build());
    }

    /** One key is rotated to three, which have to sign the next event as their threshold says */
    @Test
    public void aRotationTakesAThresholdForMoreKeys() {
        var first = keys.getFirst();
        var three = keys.stream().map(KeyPair::getPublic).toList();
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var state = kerl.append(new ProtobufEventFactory().inception(Identifier.NONE, IdentifierSpecification.newBuilder()
            .setKeys(List.of(first.getPublic()))
            .setNextKeys(List.of(first.getPublic()))
            .setSigner(signer(1))
            .build()));
        var rotation = RotationSpecification.newBuilder()
                                            .setSigningThreshold(SigningThreshold.unweighted(1))
                                            .setIdentifier(state.getIdentifier())
                                            .setDigestAlgorithm(DigestAlgorithm.DEFAULT)
                                            .setCurrentCoords(state.getCoordinates())
                                            .setCurrentDigest(state.getDigest())
                                            .setKey(first.getPublic())
                                            .setNextKeys(three)
                                            .setNextSigningThreshold(weighted("1/2", "1/2", "1/2"))
                                            .setSigner(signer(1));
        assertNotNull(kerl.append(new ProtobufEventFactory().rotation(rotation.build(), false)));

        var fewer = rotation.clone().setNextKeys(three.subList(0, 2));
        assertThrows(IllegalArgumentException.class, fewer::build);
    }

    @Test
    public void weightsWhoseCommonDenominatorIsLargeAreSummed() {
        // more than an int holds
        var threshold = of(1, 997, 1, 991, 1, 983, 976, 977);
        assertTrue(satisfiable(threshold));
        assertTrue(thresholdMet(threshold, new int[] { 0, 1, 2, 3 }));
        assertFalse(thresholdMet(threshold, new int[] { 0, 1, 2 }));
    }

    // Weights as another member may send them, which the factory methods refuse
    private static Weighted of(int... fractions) {
        var weights = new Weight[fractions.length / 2];
        for (int i = 0; i < weights.length; i++) {
            weights[i] = new Weight.WeightImpl(fractions[2 * i], fractions[2 * i + 1]);
        }
        return new Weighted.WeightedImpl(new Weight[][] { weights });
    }

    private InceptionEvent inception(SigningThreshold threshold, int signing) {
        var specification = IdentifierSpecification.newBuilder()
                                                   .setKeys(keys.stream().map(KeyPair::getPublic).toList())
                                                   .setNextKeys(List.of(keys.getFirst().getPublic()))
                                                   .setSigningThreshold(threshold)
                                                   .setSigner(signer(signing))
                                                   .build();
        return new ProtobufEventFactory().inception(Identifier.NONE, specification);
    }

    private Signer signer(int signing) {
        return new Signer.SignerImpl(keys.subList(0, signing).stream().map(KeyPair::getPrivate).toList(), ULong.MIN);
    }
}
