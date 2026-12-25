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

import java.security.PublicKey;
import java.security.SecureRandom;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author hal.hildebrand
 */
public class VerifierTest {

    @Test
    public void nothingVerifiesWithoutKeys() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var pair = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy);
        var message = "message".getBytes();
        var signature = new Signer.SignerImpl(pair.getPrivate(), ULong.MIN).sign(message);

        assertTrue(new Verifier.DefaultVerifier(pair.getPublic()).verify(signature, message));
        var none = new Verifier.DefaultVerifier(List.<PublicKey>of());
        assertFalse(none.verify(signature, message));
        assertFalse(none.verify(SigningThreshold.unweighted(0), signature, message));
    }
}
