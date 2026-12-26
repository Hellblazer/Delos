/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography;

import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author hal.hildebrand
 */
public class JohnHancockTest {

    @Test
    public void onlyTheSignaturesThatDoNotVerifyAreFilteredOut() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var keys = Stream.generate(() -> SignatureAlgorithm.DEFAULT.generateKeyPair(entropy)).limit(3).toList();
        var message = "a message".getBytes();
        var signature = new Signer.SignerImpl(keys.stream().map(KeyPair::getPrivate).toList(), ULong.MIN).sign(message);
        var publicKeys = Verifier.DefaultVerifier.mapped(keys.stream().map(KeyPair::getPublic).toList());
        publicKeys.put(1, SignatureAlgorithm.DEFAULT.generateKeyPair(entropy).getPublic());

        var filtered = signature.filter(SigningThreshold.unweighted(2), publicKeys, new ByteArrayInputStream(message));

        assertTrue(filtered.verified());
        assertEquals(2, filtered.validating());
        assertArrayEquals(new byte[][] { signature.getBytes()[0], {}, signature.getBytes()[2] },
                          filtered.filtered().getBytes());
        assertEquals(filtered.filtered(), JohnHancock.from(filtered.filtered().toSig()));
    }

    @Test
    public void everySignatureOfASigIsKept() {
        var signatures = new byte[][] { { 1, 2 }, { 3, 4 }, { 5, 6 } };
        var original = new JohnHancock(SignatureAlgorithm.DEFAULT, signatures, ULong.valueOf(7));

        var read = JohnHancock.from(original.toSig());

        assertArrayEquals(signatures, read.getBytes());
        assertEquals(original, read);
        assertEquals(original.hashCode(), read.hashCode(), "equal signatures have different hash codes");
        assertEquals(original.toSig(), read.toSig());
    }
}
