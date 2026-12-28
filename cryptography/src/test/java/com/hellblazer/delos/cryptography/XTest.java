/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.crypto.KeyAgreement;
import java.security.SecureRandom;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 **/
public class XTest {
    @Test
    public void testEncoding() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });

        var algorithm = EncryptionAlgorithm.X_25519;
        var pair = algorithm.generateKeyPair(entropy);
        assertNotNull(pair);
        var encodedPublic = algorithm.encode(pair.getPublic());
        assertNotNull(encodedPublic);
        var decodedPublic = algorithm.publicKey(encodedPublic);
        assertNotNull(decodedPublic);
        assertEquals(pair.getPublic(), decodedPublic);
    }

    @ParameterizedTest
    @EnumSource(EncryptionAlgorithm.class)
    public void theAlgorithmOfAKeyIsFound(EncryptionAlgorithm algorithm) {
        var pair = algorithm.generateKeyPair();
        assertEquals(algorithm, EncryptionAlgorithm.lookup(pair.getPublic()));
        assertEquals(algorithm, EncryptionAlgorithm.lookup(pair.getPrivate()));
    }

    @Test
    public void testKEM() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });

        var algorithm = EncryptionAlgorithm.X_25519;
        var pair1 = algorithm.generateKeyPair(entropy);
        assertNotNull(pair1);
        var pair2 = algorithm.generateKeyPair(entropy);
        assertNotNull(pair2);

        var encapsulated = algorithm.encapsulated(pair2.getPublic());
        assertNotNull(encapsulated);

        var secretKey = algorithm.decapsulate(pair2.getPrivate(), encapsulated.encapsulation(), "Generic");

        assertNotNull(secretKey);
        assertEquals(encapsulated.key(), secretKey);
    }

    @Test
    public void testKeyAgreement() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });

        var algorithm = EncryptionAlgorithm.X_25519;
        var pair1 = algorithm.generateKeyPair(entropy);
        assertNotNull(pair1);
        var pair2 = algorithm.generateKeyPair(entropy);
        assertNotNull(pair2);

        KeyAgreement ka = KeyAgreement.getInstance("XDH");
        KeyAgreement ka2 = KeyAgreement.getInstance("XDH");

        ka.init(pair1.getPrivate());
        ka2.init(pair2.getPrivate());

        ka.doPhase(pair2.getPublic(), true);
        ka2.doPhase(pair1.getPublic(), true);

        byte[] secret1 = ka.generateSecret();
        assertNotNull(secret1);
        byte[] secret2 = ka2.generateSecret();
        assertNotNull(secret2);

        assertArrayEquals(secret1, secret2);
    }
}
