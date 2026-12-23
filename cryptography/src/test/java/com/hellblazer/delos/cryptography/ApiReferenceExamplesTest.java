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

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Digest and Signer examples of docs/API_REFERENCE.md. The text between "// example:x" and "// end:x" is the document's block "x";
 * ApiReferenceSyncTest in the model module fails when the two differ
 */
public class ApiReferenceExamplesTest {

    @Test
    public void digest() {
        // example:digest
        // Create a digest of content
        Digest d = DigestAlgorithm.DEFAULT.digest("hello".getBytes(StandardCharsets.UTF_8));

        // Store the text form in JSON
        String encoded = QualifiedBase64.qb64(d);
        String json = "{\"contentId\": \"" + encoded + "\"}";

        // Later: recreate from the text form
        Digest d2 = QualifiedBase64.digest(encoded);

        // Both are equal
        assert d.equals(d2);
        // end:digest

        assertEquals(d, d2);
    }

    @Test
    public void signer() {
        // example:signer
        // Create a key pair, a signer and a verifier
        KeyPair keys = SignatureAlgorithm.DEFAULT.generateKeyPair();
        Signer signer = new Signer.SignerImpl(keys.getPrivate(), ULong.valueOf(0)); // key event sequence number
        Verifier verifier = new Verifier.DefaultVerifier(keys.getPublic());

        // Sign content
        byte[] message = "transaction data".getBytes(StandardCharsets.UTF_8);
        JohnHancock signature = signer.sign(message);

        // Verify the signature
        if (verifier.verify(signature, message)) {
            System.out.println("Signature valid");
        }
        // end:signer

        assertTrue(verifier.verify(signature, message));
    }
}
