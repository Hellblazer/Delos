/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.utils.BbBackedInputStream;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.security.PublicKey;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Verifies a signature using a given key
 *
 * @author hal.hildebrand
 */
public interface Verifier {
    Verifier NO_VERIFIER = new NoVerifier();

    default boolean verify(JohnHancock signature, byte[]... message) {
        return verify(signature, BbBackedInputStream.aggregate(message));
    }

    default boolean verify(JohnHancock signature, ByteBuffer... message) {
        return verify(signature, BbBackedInputStream.aggregate(message));
    }

    default boolean verify(JohnHancock signature, ByteString... message) {
        return verify(signature, BbBackedInputStream.aggregate(message));
    }

    boolean verify(JohnHancock signature, InputStream message);

    default boolean verify(JohnHancock signature, List<ByteBuffer> forSigning) {
        return verify(signature, BbBackedInputStream.aggregate(forSigning));
    }

    default boolean verify(JohnHancock signature, String message) {
        return verify(signature, BbBackedInputStream.aggregate(message.getBytes()));
    }

    default boolean verify(SigningThreshold threshold, JohnHancock signature, byte[]... message) {
        return verify(threshold, signature, BbBackedInputStream.aggregate(message));
    }

    default boolean verify(SigningThreshold threshold, JohnHancock signature, ByteBuffer... message) {
        return verify(threshold, signature, BbBackedInputStream.aggregate(message));
    }

    default boolean verify(SigningThreshold threshold, JohnHancock signature, ByteString... message) {
        return verify(threshold, signature, BbBackedInputStream.aggregate(message));
    }

    boolean verify(SigningThreshold threshold, JohnHancock signature, InputStream message);

    default boolean verify(SigningThreshold threshold, JohnHancock signature, List<ByteBuffer> forSigning) {
        return verify(threshold, signature, BbBackedInputStream.aggregate(forSigning));
    }

    default boolean verify(SigningThreshold threshold, JohnHancock signature, String message) {
        return verify(threshold, signature, BbBackedInputStream.aggregate(message.getBytes()));
    }

    /**
     * Get the public key for batch verification.
     * Verifiers that support batch verification should override this method.
     *
     * @return the PublicKey for batch verification, or null if not available
     */
    default PublicKey getKey() {
        return null;
    }

    /**
     * The keys that this verifies with now, all of which have to sign, so that they can be kept and used later.
     *
     * @return the keys, none if this cannot name them
     */
    default List<PublicKey> getKeys() {
        var key = getKey();
        return key == null ? List.of() : List.of(key);
    }

    class DefaultVerifier implements Verifier {
        private final Map<Integer, PublicKey> keys;

        public DefaultVerifier(List<PublicKey> keys) {
            this(mapped(keys));
        }

        public DefaultVerifier(Map<Integer, PublicKey> keys) {
            this.keys = keys;
        }

        public DefaultVerifier(PublicKey key) {
            this(mapped(new PublicKey[] { key }));
        }

        public DefaultVerifier(PublicKey[] keys) {
            this(mapped(keys));
        }

        public static Map<Integer, PublicKey> mapped(List<PublicKey> list) {
            var mapped = new HashMap<Integer, PublicKey>();
            for (int i = 0; i < list.size(); i++) {
                mapped.put(i, list.get(i));
            }
            return mapped;
        }

        public static Map<Integer, PublicKey> mapped(PublicKey[] array) {
            var mapped = new HashMap<Integer, PublicKey>();
            for (int i = 0; i < array.length; i++) {
                mapped.put(i, array[i]);
            }
            return mapped;
        }

        @Override
        public String toString() {
            return "V[" + keys.values().stream().map(k -> ":" + DigestAlgorithm.DEFAULT.digest(k.getEncoded())).toList()
            + "]";
        }

        @Override
        public boolean verify(JohnHancock signature, InputStream message) {
            return verify(SigningThreshold.unweighted(keys.size()), signature, message);
        }

        @Override
        public boolean verify(SigningThreshold threshold, JohnHancock signature, InputStream message) {
            // The threshold of no keys is met by any signature
            return !keys.isEmpty() && signature.verify(threshold, keys, message);
        }

        @Override
        public List<PublicKey> getKeys() {
            return keys.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(Map.Entry::getValue).toList();
        }

        @Override
        public PublicKey getKey() {
            // Return single key if only one exists (common case for single signer verifiers)
            if (keys.size() == 1) {
                return keys.values().iterator().next();
            }
            // Multiple keys or no keys - not suitable for simple batch operations
            return null;
        }
    }

    class NoVerifier implements Verifier {

        @Override
        public String toString() {
            return "<No Verifier>";
        }

        @Override
        public boolean verify(SigningThreshold threshold, JohnHancock signature, InputStream message) {
            return false;
        }

        @Override
        public boolean verify(JohnHancock signature, InputStream message) {
            return false;
        }
    }

    class MockVerifier implements Verifier {

        @Override
        public boolean verify(JohnHancock signature, InputStream message) {
            return true;
        }

        @Override
        public boolean verify(SigningThreshold threshold, JohnHancock signature, InputStream message) {
            return true;
        }

    }

    record Filtered(boolean verified, int validating, JohnHancock filtered) {
    }
}
