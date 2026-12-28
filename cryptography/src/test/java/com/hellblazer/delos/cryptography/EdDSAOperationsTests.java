/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography;

import com.hellblazer.delos.utils.Hex;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.EdECPrivateKey;
import java.security.interfaces.EdECPublicKey;
import java.security.spec.EdECPoint;
import java.security.spec.EdECPrivateKeySpec;
import java.security.spec.EdECPublicKeySpec;
import java.security.spec.NamedParameterSpec;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

public class EdDSAOperationsTests {

    @Test
    public void everyKeySignsTheWholeMessage() throws GeneralSecurityException {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        // longer than the buffer the message is read through
        var message = new byte[4096];
        entropy.nextBytes(message);
        for (var algorithm : List.of(SignatureAlgorithm.ED_25519, SignatureAlgorithm.ED_448)) {
            var keys = Stream.generate(() -> algorithm.generateKeyPair(entropy)).limit(3).toList();
            var signature = new Signer.SignerImpl(keys.stream().map(KeyPair::getPrivate).toList(), ULong.MIN).sign(
            message);
            var verifier = new Verifier.DefaultVerifier(keys.stream().map(KeyPair::getPublic).toList());

            assertEquals(3, signature.signatureCount());
            assertTrue(verifier.verify(SigningThreshold.unweighted(3), signature, message));
            assertFalse(verifier.verify(SigningThreshold.unweighted(1), signature, new byte[0]));

            var received = JohnHancock.from(signature.toSig());
            assertEquals(signature, received);
            assertTrue(verifier.verify(SigningThreshold.unweighted(3), received, message));
        }
    }

    /** What is kept of a key to sign with is for that key alone, also with several threads */
    @Test
    public void eachKeyMakesItsOwnSignatures() throws GeneralSecurityException {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        for (var algorithm : List.of(SignatureAlgorithm.ED_25519, SignatureAlgorithm.ED_448)) {
            var keys = Stream.generate(() -> algorithm.generateKeyPair(entropy)).limit(8).toList();
            var good = IntStream.range(0, 400).parallel().filter(i -> {
                var pair = keys.get(i % 8);
                var message = new byte[] { (byte) i, (byte) (i >> 8) };
                try {
                    var signature = EdDSAOperations.sign(pair.getPrivate(), message);
                    return EdDSAOperations.verify(pair.getPublic(), signature, message)
                    && !EdDSAOperations.verify(keys.get((i + 1) % 8).getPublic(), signature, message);
                } catch (InvalidKeyException e) {
                    throw new IllegalStateException(e);
                }
            }).count();
            assertEquals(400, good);
        }
    }

    /** The signatures are those of the JDK, so whoever checks one with the JDK takes it */
    @Test
    public void signaturesAreThoseOfTheJdk() throws GeneralSecurityException {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        for (var algorithm : List.of(SignatureAlgorithm.ED_25519, SignatureAlgorithm.ED_448)) {
            for (int length : new int[] { 0, 1, 90, 4096 }) {
                var message = new byte[length];
                entropy.nextBytes(message);
                var keys = algorithm.generateKeyPair(entropy);
                var jdk = Signature.getInstance("EdDSA");
                jdk.initSign(keys.getPrivate());
                jdk.update(message);
                var expected = jdk.sign();

                assertArrayEquals(expected, EdDSAOperations.sign(keys.getPrivate(), message));
                assertTrue(EdDSAOperations.verify(keys.getPublic(), expected, message));
                for (int i = 0; i < expected.length; i += 7) {
                    var altered = expected.clone();
                    altered[i] ^= 4;
                    assertFalse(EdDSAOperations.verify(keys.getPublic(), altered, message), algorithm + " byte: " + i);
                }
                assertFalse(EdDSAOperations.verify(keys.getPublic(), Arrays.copyOf(expected, expected.length - 1), message));
                assertFalse(EdDSAOperations.verify(keys.getPublic(), Arrays.copyOf(expected, expected.length + 1), message));
                assertFalse(EdDSAOperations.verify(keys.getPublic(), new byte[0], message));
                assertFalse(EdDSAOperations.verify(algorithm.generateKeyPair(entropy).getPublic(), expected, message));
            }
        }
    }

    /** With the neutral point as the key, one signature is right for every message */
    @Test
    public void keyThatSignsAnythingIsRefused() throws GeneralSecurityException {
        var neutral = new byte[32];
        neutral[0] = 1;
        var key = SignatureAlgorithm.ED_25519.publicKey(neutral);
        var signature = Arrays.copyOf(neutral, 64); // R is the neutral point, S is 0
        for (var message : List.of("one", "another")) {
            var jdk = Signature.getInstance("EdDSA");
            jdk.initVerify(key);
            jdk.update(message.getBytes());
            assertTrue(jdk.verify(signature), "the JDK takes it");
            assertFalse(EdDSAOperations.verify(key, signature, message.getBytes()));
        }
    }

    @Test
    public void otherKeysNeitherSignNorCheck() throws GeneralSecurityException {
        var keys = KeyPairGenerator.getInstance("X25519").generateKeyPair();
        assertFalse(EdDSAOperations.verify(keys.getPublic(), new byte[64], new byte[1]));
        assertThrows(InvalidKeyException.class, () -> EdDSAOperations.sign(keys.getPrivate(), new byte[1]));
    }

    @Test
    public void test_ED25519_decode() {
        var encoded = Hex.unhex("0c7f50c3260bf7ede3e6cafbf0a5b096c853bdd112117cc44f3498671fe69107");

        var ops = SignatureAlgorithm.ED_25519;
        var result = (EdECPublicKey) ops.publicKey(encoded);

        assertEquals("EdDSA", result.getAlgorithm());
        assertEquals(NamedParameterSpec.ED25519.getName(), result.getParams().getName());

        var expectedPoint = new EdECPoint(false, new BigInteger(
        "791e61f6798344fc47c1112d1bd53c896b0a5f0fbcae6e3edf70b26c3507f0c", 16));
        assertEquals(expectedPoint.isXOdd(), result.getPoint().isXOdd());
        assertEquals(expectedPoint.getY(), result.getPoint().getY());
    }

    @Test
    public void test_ED25519_decodeEncodeRoundtrip() {
        var encoded = Hex.unhex("0c7f50c3260bf7ede3e6cafbf0a5b096c853bdd112117cc44f3498671fe69107");

        var ops = SignatureAlgorithm.ED_25519;
        var publicKey = ops.publicKey(encoded);
        var bytes = ops.encode(publicKey);

        assertArrayEquals(encoded, bytes);
    }

    @Test
    public void test_ED25519_encode() throws GeneralSecurityException {
        var point = new EdECPoint(false,
                                  new BigInteger("791e61f6798344fc47c1112d1bd53c896b0a5f0fbcae6e3edf70b26c3507f0c",
                                                 16));
        var keyFactory = KeyFactory.getInstance("Ed25519");
        var spec = new EdECPublicKeySpec(NamedParameterSpec.ED25519, point);
        var publicKey = (EdECPublicKey) keyFactory.generatePublic(spec);

        var ops = SignatureAlgorithm.ED_25519;
        var result = ops.encode(publicKey);

        var expected = Hex.unhex("0c7f50c3260bf7ede3e6cafbf0a5b096c853bdd112117cc44f3498671fe69107");
        assertArrayEquals(expected, result);
    }

    @Test
    public void test_ED25519_encodeDecodeRoundtrip() throws GeneralSecurityException {
        final var ecPointY = new BigInteger("791e61f6798344fc47c1112d1bd53c896b0a5f0fbcae6e3edf70b26c3507f0c", 16);
        var point = new EdECPoint(false, ecPointY);
        var keyFactory = KeyFactory.getInstance("Ed25519");
        var spec = new EdECPublicKeySpec(NamedParameterSpec.ED25519, point);
        var publicKey = (EdECPublicKey) keyFactory.generatePublic(spec);

        var ops = SignatureAlgorithm.ED_25519;

        var bytes = ops.encode(publicKey);
        var decoding = (EdECPublicKey) ops.publicKey(bytes);

        assertEquals("EdDSA", decoding.getAlgorithm());
        assertEquals(NamedParameterSpec.ED25519.getName(), decoding.getParams().getName());

        var expectedPoint = new EdECPoint(false, ecPointY);
        assertEquals(expectedPoint.isXOdd(), decoding.getPoint().isXOdd());
        assertEquals(expectedPoint.getY(), decoding.getPoint().getY());
    }

    @Test
    public void test_ED25519_generateKeyPair() {
        var ops = SignatureAlgorithm.ED_25519;
        var result = ops.generateKeyPair();

        assertEquals("EdDSA", result.getPrivate().getAlgorithm());
        assertEquals("EdDSA", result.getPublic().getAlgorithm());
    }

    @Test
    public void test_ED25519_signVerify() throws GeneralSecurityException {
        var skb = Hex.unhex("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb");
        var pkb = Hex.unhex("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c");
        var msg = Hex.unhex("72");
        var expectedSig = Hex.unhex("92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da"
                                    + "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00");

        var privateKeySpec = new EdECPrivateKeySpec(NamedParameterSpec.ED25519, skb);
        var kf = KeyFactory.getInstance("EdDSA");
        var privateKey = (EdECPrivateKey) kf.generatePrivate(privateKeySpec);

        var ops = SignatureAlgorithm.ED_25519;
        var sig = ops.sign(ULong.valueOf(666), privateKey, msg);

        assertArrayEquals(expectedSig, sig.getBytes()[0]);

        var publicKey = ops.publicKey(pkb);
        assertTrue(ops.verify(publicKey, sig, msg));
    }

    @Test
    public void test_ED448_decode() {
        var encoded = Hex.unhex(
        "af9bf36a4bb8f12144f1459972bd05db22d6c318ebda9637f5a804dbf0fca2793fd8e78d646542fce6b16d6285b3b33d6fca0d64ca3d06c580");

        var ops = SignatureAlgorithm.ED_448;
        var result = (EdECPublicKey) ops.publicKey(encoded);

        assertEquals("EdDSA", result.getAlgorithm());
        assertEquals(NamedParameterSpec.ED448.getName(), result.getParams().getName());

        var expectedPoint = new EdECPoint(true, new BigInteger(
        "c5063dca640dca6f3db3b385626db1e6fc4265648de7d83f79a2fcf0db04a8f53796daeb18c3d622db05bd729945f14421f1b84b6af39baf",
        16));
        assertEquals(expectedPoint.isXOdd(), result.getPoint().isXOdd());
        assertEquals(expectedPoint.getY(), result.getPoint().getY());
    }

    @Test
    public void test_ED448_decodeEncodeRoundtrip() {
        var encoded = Hex.unhex(
        "f35ec70547678147cd6fc0bec2e31a35b37adfba1fee705372f3586ceea6a82236d32a2da37eaca4e30b6e3e6926c1de98d4583cfcff243500");

        var ops = SignatureAlgorithm.ED_448;
        var publicKey = ops.publicKey(encoded);
        var bytes = ops.encode(publicKey);

        assertArrayEquals(encoded, bytes);
    }

    @Test
    public void test_ED448_encode() throws GeneralSecurityException {
        var point = new EdECPoint(true, new BigInteger(
        "c5063dca640dca6f3db3b385626db1e6fc4265648de7d83f79a2fcf0db04a8f53796daeb18c3d622db05bd729945f14421f1b84b6af39baf",
        16));
        var keyFactory = KeyFactory.getInstance("Ed448");
        var spec = new EdECPublicKeySpec(NamedParameterSpec.ED448, point);
        var publicKey = (EdECPublicKey) keyFactory.generatePublic(spec);

        var ops = SignatureAlgorithm.ED_448;
        var result = ops.encode(publicKey);

        var expected = Hex.unhex(
        "af9bf36a4bb8f12144f1459972bd05db22d6c318ebda9637f5a804dbf0fca2793fd8e78d646542fce6b16d6285b3b33d6fca0d64ca3d06c580");
        assertArrayEquals(expected, result);
    }

    @Test
    public void test_ED448_encodeDecodeRoundtrip() throws GeneralSecurityException {
        final var ecPointY = new BigInteger(
        "c5063dca640dca6f3db3b385626db1e6fc4265648de7d83f79a2fcf0db04a8f53796daeb18c3d622db05bd729945f14421f1b84b6af39baf",
        16);
        var point = new EdECPoint(true, ecPointY);
        var keyFactory = KeyFactory.getInstance("Ed448");
        var spec = new EdECPublicKeySpec(NamedParameterSpec.ED448, point);
        var publicKey = (EdECPublicKey) keyFactory.generatePublic(spec);

        var ops = SignatureAlgorithm.ED_448;

        var bytes = ops.encode(publicKey);
        var decoding = (EdECPublicKey) ops.publicKey(bytes);

        assertEquals("EdDSA", decoding.getAlgorithm());
        assertEquals(NamedParameterSpec.ED448.getName(), decoding.getParams().getName());

        var expectedPoint = new EdECPoint(true, ecPointY);
        assertEquals(expectedPoint.isXOdd(), decoding.getPoint().isXOdd());
        assertEquals(expectedPoint.getY(), decoding.getPoint().getY());
    }

    @Test
    public void test_ED448_generateKeyPair() {
        var ops = SignatureAlgorithm.ED_448;
        var result = ops.generateKeyPair();

        assertEquals("EdDSA", result.getPrivate().getAlgorithm());
        assertEquals("EdDSA", result.getPublic().getAlgorithm());
    }

    @Test
    public void test_ED448_signVerify() throws GeneralSecurityException {
        var skb = Hex.unhex(
        "61768c7a6fb18b9c257e72fdc8f4e40c62dec41380ec87f30f1865e156838c7694b7ce53dd6882d882559447fde7fcc86f3928fa8d8ac81b22");
        var pkb = Hex.unhex(
        "af9bf36a4bb8f12144f1459972bd05db22d6c318ebda9637f5a804dbf0fca2793fd8e78d646542fce6b16d6285b3b33d6fca0d64ca3d06c580");
        var msg = Hex.unhex("72");
        var expectedSig = Hex.unhex(
        "c969c2fc411332b79e91a8e39a18749fea17e1b1676814aca11de2990db1234807299dfb6e95514811d23264edafe42a4afc9b447d7ef1c000c2d9c5c65ec14c3f65acc66d2abb57996c11c252acccce76841a3b7bc8fd18cdb3073ece73d7cfb12d3fc2f51c68e5d6f1fd6a980111a00000");

        var privateKeySpec = new EdECPrivateKeySpec(NamedParameterSpec.ED448, skb);
        var kf = KeyFactory.getInstance("EdDSA");
        var privateKey = (EdECPrivateKey) kf.generatePrivate(privateKeySpec);

        var ops = SignatureAlgorithm.ED_448;
        var sig = ops.sign(ULong.valueOf(666), privateKey, msg);

        assertArrayEquals(expectedSig, sig.getBytes()[0]);

        var publicKey = ops.publicKey(pkb);
        assertTrue(ops.verify(publicKey, sig, msg));
    }

}
