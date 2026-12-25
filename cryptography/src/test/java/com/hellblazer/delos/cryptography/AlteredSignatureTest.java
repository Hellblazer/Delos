/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.cryptography.proto.Sig;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/** Whoever passes a signature on can change it. Only what the signer made is taken */
public class AlteredSignatureTest {
    private static final byte[] MESSAGE = "Give me food or give me slack or kill me".getBytes();

    private PublicKey[]  keys;
    private PrivateKey[] secrets;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var pairs = IntStream.range(0, 3)
                             .mapToObj(_ -> SignatureAlgorithm.ED_25519.generateKeyPair(entropy))
                             .toArray(KeyPair[]::new);
        keys = new PublicKey[] { pairs[0].getPublic(), pairs[1].getPublic(), pairs[2].getPublic() };
        secrets = new PrivateKey[] { pairs[0].getPrivate(), pairs[1].getPrivate(), pairs[2].getPrivate() };
    }

    @Test
    public void aSignatureWithoutAKeyIsRefused() {
        var signature = sign(secrets[0]);
        var verifier = new DefaultVerifier(keys[0]);
        assertTrue(verifier.verify(JohnHancock.from(signature), MESSAGE));

        for (var more : new ByteString[] { ByteString.EMPTY, ByteString.copyFrom(new byte[64]),
                                           signature.getSignatures(0) }) {
            var altered = signature.toBuilder().addSignatures(more).build();
            assertFalse(verifier.verify(JohnHancock.from(altered), MESSAGE), "with one more of size: " + more.size());
        }
    }

    @Test
    public void aSignatureOfAnotherAlgorithmIsRefused() {
        var signature = sign(secrets[0]);
        var verifier = new DefaultVerifier(keys[0]);
        for (int code : new int[] { -1, 0, 1, 3, 4, 5, 99 }) {
            var altered = signature.toBuilder().setCode(code).build();
            assertFalse(verifier.verify(JohnHancock.from(altered), MESSAGE), "code: " + code);
        }
    }

    /** Two of three signatures are enough, and the third may be missing, but it may not be something else */
    @Test
    public void whatIsNotASignatureIsRefusedWhenTheOthersAreEnough() {
        var threshold = SigningThreshold.unweighted(2);
        var signature = sign(secrets);
        var verifier = new DefaultVerifier(keys);
        assertTrue(verifier.verify(threshold, JohnHancock.from(signature), MESSAGE));

        var missing = signature.toBuilder().setSignatures(1, ByteString.EMPTY).build();
        assertTrue(verifier.verify(threshold, JohnHancock.from(missing), MESSAGE));
        assertFalse(verifier.verify(threshold, JohnHancock.from(missing.toBuilder()
                                                                       .setSignatures(2, ByteString.EMPTY)
                                                                       .build()), MESSAGE));

        for (var other : new ByteString[] { ByteString.copyFrom(new byte[64]), ByteString.copyFrom(new byte[3]) }) {
            var altered = signature.toBuilder().setSignatures(1, other).build();
            assertFalse(verifier.verify(threshold, JohnHancock.from(altered), MESSAGE));
        }
    }

    /** What is left verifies again */
    @Test
    public void onlySignaturesOfTheKeysAreLeftByTheFilter() {
        var threshold = SigningThreshold.unweighted(2);
        var altered = sign(secrets).toBuilder()
                                   .setSignatures(1, ByteString.copyFrom(new byte[64]))
                                   .addSignatures(ByteString.copyFrom(new byte[64]))
                                   .build();
        var filtered = JohnHancock.from(altered)
                                  .filter(threshold, DefaultVerifier.mapped(keys), new ByteArrayInputStream(MESSAGE));
        assertTrue(filtered.verified());
        assertEquals(2, filtered.validating());
        assertEquals(3, filtered.filtered().signatureCount());
        assertTrue(new DefaultVerifier(keys).verify(threshold, filtered.filtered(), MESSAGE));
    }

    @Test
    public void aKeyThatIsNoPointVerifiesNothing() {
        var signature = JohnHancock.from(sign(secrets[0]));
        var refused = 0;
        for (byte b = 2; b < 12; b++) {
            var raw = new byte[32];
            raw[0] = b;
            assertFalse(new DefaultVerifier(SignatureAlgorithm.ED_25519.publicKey(raw)).verify(signature, MESSAGE));
            refused++;
        }
        assertEquals(10, refused);
    }

    @Test
    public void aDigestHasTheLengthOfItsAlgorithm() {
        var digest = DigestAlgorithm.DEFAULT.digest("slack").toDigeste();
        assertThrows(IllegalArgumentException.class, () -> Digest.from(digest.toBuilder().addHash(1).build()));
        assertThrows(IllegalArgumentException.class,
                     () -> Digest.from(Digeste.newBuilder().setType(digest.getType()).build()));
    }

    private static Sig sign(PrivateKey... with) {
        return SignatureAlgorithm.ED_25519.sign(ULong.MIN, with, new ByteArrayInputStream(MESSAGE)).toSig();
    }
}
