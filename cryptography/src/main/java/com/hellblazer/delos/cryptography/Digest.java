/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography;

import com.hellblazer.delos.bloomFilters.Hash;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.cryptography.proto.Digeste.Builder;
import com.hellblazer.delos.utils.BUZ;
import com.hellblazer.delos.utils.Hex;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.stream.Stream;

import static com.hellblazer.delos.cryptography.DigestAlgorithm.EMPTY;

/**
 * A computed digest
 *
 * @author hal.hildebrand
 */
public class Digest implements Comparable<Digest> {
    public static final Digest          NONE     = new Digest(DigestAlgorithm.NONE, new long[] { 0L }) {

        @Override
        public String toString() {
            return "[NONE]";
        }

    };
    private final       DigestAlgorithm algorithm;
    private final       long[]          hash;
    private volatile    int             hashCode = 0;

    public Digest(byte code, long[] hash) {
        algorithm = DigestAlgorithm.fromDigestCode(code);
        assert hash.length == algorithm.longLength();
        this.hash = hash;
    }

    public Digest(ByteBuffer buff) {
        algorithm = DigestAlgorithm.fromDigestCode(buff.get());
        hash = new long[algorithm.longLength()];
        for (int i = 0; i < hash.length; i++) {
            hash[i] = buff.getLong();
        }
    }

    public Digest(DigestAlgorithm algorithm, byte[] bytes) {
        assert bytes != null && algorithm != null;

        if (bytes.length != algorithm.digestLength()) {
            throw new IllegalArgumentException(
            "Invalid bytes length.  Require: " + algorithm.digestLength() + " found: " + bytes.length);
        }
        this.algorithm = algorithm;
        int length = algorithm.longLength();
        this.hash = new long[length];
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        for (int i = 0; i < length; i++) {
            hash[i] = buffer.getLong();
        }
    }

    public Digest(DigestAlgorithm algo, long[] hash) {
        if (hash.length != algo.longLength()) {
            throw new IllegalArgumentException("hash length incorrect for algorithm");
        }
        algorithm = algo;
        this.hash = hash;
    }

    public Digest(Digeste d) {
        algorithm = DigestAlgorithm.fromDigestCode(d.getType());
        if (algorithm.equals(DigestAlgorithm.NONE)) {
            hash = EMPTY;
        } else {
            if (d.getHashCount() != algorithm.longLength()) {
                throw new IllegalArgumentException(
                "A digest of: " + algorithm + " does not have the length: " + d.getHashCount());
            }
            hash = new long[d.getHashCount()];
            int i = 0;
            for (long l : d.getHashList()) {
                hash[i++] = l;
            }
        }
    }

    public static Digest combine(DigestAlgorithm algo, Digest[] digests) {
        return algo.digest(
        Stream.of(digests).map(e -> e != null ? e : algo.getOrigin()).map(e -> ByteBuffer.wrap(e.getBytes())).toList());
    }

    public static int compare(byte[] o1, byte[] o2) {
        if (o1 == null) {
            return o2 == null ? 0 : -1;
        } else if (o2 == null) {
            return 1;
        }
        if (o1.length != o2.length) {
            return o1.length - o2.length;
        }
        for (int i = 0; i < o1.length; i++) {
            final int diff = (o1[i] & 0xFF) - (o2[i] & 0xFF);
            if (diff != 0) {
                return diff;
            }
        }
        return 0;
    }

    /**
     * Constant-time comparison of two byte arrays to prevent timing attacks.
     * <p>
     * This method uses MessageDigest.isEqual() which is specifically designed
     * to perform constant-time comparison of cryptographic values. This prevents
     * attackers from using timing information to determine if byte arrays are similar.
     * <p>
     * Defense-in-depth: Even though digest comparison timing leaks are difficult
     * to exploit in practice, using constant-time comparison is a security best
     * practice for all cryptographic value comparisons.
     *
     * @param a first byte array (may be null)
     * @param b second byte array (may be null)
     * @return true if arrays are equal, false otherwise
     */
    public static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a == null) {
            return b == null;
        }
        if (b == null) {
            return false;
        }
        // MessageDigest.isEqual() is the Java standard library's constant-time comparison
        return MessageDigest.isEqual(a, b);
    }

    public static Digest from(Digeste d) {
        return new Digest(d);
    }

    public static Digest normalized(DigestAlgorithm digestAlgorithm, byte[] bs) {
        if (bs.length > digestAlgorithm.digestLength()) {
            throw new IllegalArgumentException();
        }
        byte[] hash = new byte[digestAlgorithm.digestLength()];
        System.arraycopy(bs, 0, hash, 0, bs.length);
        return new Digest(digestAlgorithm, hash);
    }

    @Override
    public int compareTo(Digest id) {
        if (id == this) {
            return 0;
        }
        if (hash.length != id.hash.length) {
            return Integer.compare(hash.length, id.hash.length);
        }
        for (int i = 0; i < hash.length; i++) {
            int compare = Long.compareUnsigned(hash[i], id.hash[i]);
            if (compare != 0) {
                return compare;
            }
        }
        // Last, as the place on a ring of what is looked up may not depend on its algorithm
        return Byte.compare(algorithm.digestCode(), id.algorithm.digestCode());
    }

    /**
     * Constant-time equality comparison to prevent timing attacks.
     * <p>
     * This method compares digest values using constant-time comparison to prevent
     * attackers from using timing information to determine if digests are similar.
     * This is a defense-in-depth security measure for all cryptographic comparisons.
     *
     * @param other the digest to compare against (may be null)
     * @return true if digests are equal, false otherwise
     */
    public boolean constantTimeEquals(Digest other) {
        if (this == other) {
            return true;
        }
        if (other == null) {
            return false;
        }
        if (algorithm != other.algorithm) {
            return false;
        }
        // Use constant-time comparison for the digest bytes
        return constantTimeEquals(this.getBytes(), other.getBytes());
    }

    public int digestCode() {
        return algorithm.digestCode();
    }

    /**
     * Constant-time equality comparison to prevent timing attacks.
     * <p>
     * Uses constant-time comparison via constantTimeEquals() to prevent
     * timing-based side-channel attacks. This is a defense-in-depth security
     * measure for cryptographic value comparisons.
     */
    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (obj instanceof Digest other) {
            return constantTimeEquals(other);
        }
        return false;
    }

    public long fold() {
        long folded = 0;
        for (var l : hash) {
            folded ^= BUZ.buzhash(l) % Hash.MERSENNE_31;
        }
        return folded;
    }

    public DigestAlgorithm getAlgorithm() {
        return algorithm;
    }

    public byte[] getBytes() {
        byte[] bytes = new byte[algorithm.digestLength()];
        if (bytes.length == 0) {
            return bytes;
        }
        ByteBuffer buff = ByteBuffer.wrap(bytes);
        for (int i = 0; i < hash.length; i++) {
            buff.putLong(hash[i]);
        }
        return bytes;
    }

    public long[] getLongs() {
        return hash;
    }

    @Override
    public int hashCode() {
        final int current = hashCode;
        if (current != 0) {
            return current;
        }
        for (long l : hash) {
            if (l != 0) {
                int proposed = (int) (BUZ.buzhash(l) % Hash.MERSENNE_31);
                return hashCode = proposed == 0 ? 31 : proposed;
            }
        }
        return hashCode = 31;
    }

    public Digest prefix(byte[]... prefixes) {
        int prefixLength = 0;
        for (byte[] p : prefixes) {
            prefixLength += p.length;
        }
        ByteBuffer buffer = ByteBuffer.allocate(hash.length * 8 + prefixLength);
        for (byte[] prefix : prefixes) {
            buffer.put(prefix);
        }
        for (long h : hash) {
            buffer.putLong(h);
        }
        buffer.flip();
        Digest d = getAlgorithm().digest(buffer);
        return new Digest(getAlgorithm(), d.getBytes());
    }

    public Digest prefix(Digest base) {
        return base.prefix(hash);
    }

    public Digest prefix(Digest id, int ring) {
        ByteBuffer buffer = ByteBuffer.allocate(hash.length * 8 + (id.getLongs().length * 8) + 4);
        for (long prefix : id.getLongs()) {
            buffer.putLong(prefix);
        }
        buffer.putInt(ring);
        for (long h : hash) {
            buffer.putLong(h);
        }
        buffer.flip();
        Digest d = getAlgorithm().digest(buffer);
        return new Digest(getAlgorithm(), d.getBytes());
    }

    public Digest prefix(long... prefixes) {
        ByteBuffer buffer = ByteBuffer.allocate(hash.length * 8 + (prefixes.length * 8));
        for (long prefix : prefixes) {
            buffer.putLong(prefix);
        }
        for (long h : hash) {
            buffer.putLong(h);
        }
        buffer.flip();
        Digest d = getAlgorithm().digest(buffer);
        return new Digest(getAlgorithm(), d.getBytes());
    }

    public Digest prefix(String prefix) {
        return prefix(prefix.getBytes());
    }

    public Digest rehash() {
        ByteBuffer buffer = ByteBuffer.allocate(hash.length * 8);
        for (long h : hash) {
            buffer.putLong(h);
        }
        buffer.flip();
        Digest d = getAlgorithm().digest(buffer);
        return new Digest(getAlgorithm(), d.getBytes());
    }

    public String shortString() {
        String hexString = Hex.hex(getBytes());
        return hexString.substring(0, Math.min(hexString.length(), 16));
    }

    public ByteBuffer toByteBuffer() {
        return ByteBuffer.wrap(getBytes());
    }

    public Digeste toDigeste() {
        Builder builder = Digeste.newBuilder().setType(algorithm.digestCode());
        for (long l : hash) {
            builder.addHash(l);
        }
        return builder.build();
    }

    public long toLong() {
        return algorithm.toLong(hash);
    }

    @Override
    public String toString() {
        String hexString = Hex.hex(getBytes());
        return "[" + hexString.substring(0, Math.min(hexString.length(), 12)) + "]";
    }

    public UUID toUUID() {
        return algorithm.toUUID(hash);
    }

    public Digest xor(Digest b) {
        if (algorithm != b.algorithm) {
            throw new IllegalArgumentException("Cannot xor digests of different algorithms");
        }
        long[] xord = new long[hash.length];

        for (int i = 0; i < hash.length; i++) {
            xord[i] = hash[i] ^ b.hash[i];
        }
        return new Digest(algorithm, xord);
    }
}
