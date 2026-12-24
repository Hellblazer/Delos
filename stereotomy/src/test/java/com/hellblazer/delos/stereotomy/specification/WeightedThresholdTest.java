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
