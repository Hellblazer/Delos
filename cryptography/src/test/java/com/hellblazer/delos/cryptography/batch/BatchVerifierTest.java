/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography.batch;

import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/**
 * @author hal.hildebrand
 */
public class BatchVerifierTest {

    private static byte[] sign(KeyPair key, byte[] message) throws Exception {
        var signature = Signature.getInstance("EdDSA");
        signature.initSign(key.getPrivate());
        signature.update(message);
        return signature.sign();
    }

    /** One signature is of another message, one by another key and one is of nothing. The others are valid */
    @Test
    public void eachSignatureOfABatchIsVerified() throws Exception {
        var generator = KeyPairGenerator.getInstance("Ed25519");
        var messages = new byte[6][];
        var signatures = new byte[6][];
        var keys = new byte[6][];
        var context = new BatchVerificationContext();
        for (int i = 0; i < 6; i++) {
            var key = generator.generateKeyPair();
            messages[i] = new byte[] { (byte) i, 1 };
            signatures[i] = switch (i) {
                case 1 -> sign(key, new byte[] { 7 });
                case 2 -> sign(generator.generateKeyPair(), messages[i]);
                case 4 -> new byte[64];
                default -> sign(key, messages[i]);
            };
            keys[i] = key.getPublic().getEncoded();
            context.add(i, messages[i], signatures[i], key.getPublic());
        }
        var expected = new boolean[] { true, false, false, true, false, true };

        assertArrayEquals(expected, context.verify());
        for (var verifier : List.of(new BouncyCastleBatchVerifier(), new FallbackBatchVerifier(),
                                    BatchVerifierFactory.createVerifier())) {
            assertArrayEquals(expected, verifier.batchVerify(messages, signatures, keys));
        }
    }

    /** Also when it is the only one */
    @Test
    public void aResultIsAtTheIndexItWasAddedWith() throws Exception {
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var message = new byte[] { 1 };
        var context = new BatchVerificationContext();
        context.add(3, message, sign(key, message), key.getPublic());

        assertArrayEquals(new boolean[] { false, false, false, true }, context.verify());
    }
}
