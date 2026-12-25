/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Verifier.Filtered;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.utils.Hex;
import org.joou.ULong;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;

/**
 * A signature
 *
 * @author hal.hildebrand
 */
public class JohnHancock {

    private final ULong              sequenceNumber;
    private final SignatureAlgorithm algorithm;
    private final byte[][]           bytes;

    /** A code that names no algorithm gives a signature that never verifies: whoever sent it chose the code */
    public JohnHancock(Sig sig) {
        this.algorithm = sig.getCode() < 0 || sig.getCode() > SignatureAlgorithm.BLS_12_381.signatureCode()
                         ? SignatureAlgorithm.NULL_SIGNATURE
                         : SignatureAlgorithm.fromSignatureCode(sig.getCode());
        bytes = new byte[sig.getSignaturesCount()][];
        sequenceNumber = ULong.valueOf(sig.getSequenceNumber());
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = sig.getSignatures(i).toByteArray();
        }
    }

    public JohnHancock(SignatureAlgorithm algorithm, byte[] bytes, ULong sequenceNumber) {
        this(algorithm, new byte[][] { bytes }, sequenceNumber);
    }

    public JohnHancock(SignatureAlgorithm algorithm, byte[][] bytes, ULong sequenceNumber) {
        this.algorithm = algorithm;
        this.bytes = bytes;
        this.sequenceNumber = sequenceNumber;
    }

    public static JohnHancock from(Sig signature) {
        return new JohnHancock(signature);
    }

    public static JohnHancock of(Sig signature) {
        return new JohnHancock(signature);
    }

    public static JohnHancock nullSignature(SignatureAlgorithm algorithm) {
        return new JohnHancock(algorithm, new byte[0][], ULong.valueOf(0));
    }

    /**
     * Constant-time equality comparison to prevent timing attacks.
     * <p>
     * Uses constant-time comparison for signature bytes to prevent
     * timing-based side-channel attacks (defense-in-depth).
     */
    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof JohnHancock other)) {
            return false;
        }
        if (algorithm != other.algorithm) {
            return false;
        }
        if (bytes.length != other.bytes.length) {
            return false;
        }
        // Compare each signature with constant-time comparison
        for (int i = 0; i < bytes.length; i++) {
            if (!Digest.constantTimeEquals(bytes[i], other.bytes[i])) {
                return false;
            }
        }
        return true;
    }

    /**
     * The signature without those that do not verify, which are left empty so that the others keep their positions. There
     * is none for a position without a key
     */
    public Filtered filter(SigningThreshold threshold, Map<Integer, PublicKey> keys, InputStream input) {
        byte[] message;
        try {
            message = input.readAllBytes(); // every signature is over the whole message
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read the message", e);
        }
        var verifiedSignatures = new ArrayList<Integer>();
        var positions = 0;
        while (positions < bytes.length && keys.get(positions) != null) {
            positions++;
        }
        byte[][] filtered = new byte[positions][0];
        for (int i = 0; i < positions; i++) {
            if (verify(keys.get(i), bytes[i], message)) {
                verifiedSignatures.add(i);
                filtered[i] = bytes[i];
            }
        }

        int[] arrIndexes = verifiedSignatures.stream().mapToInt(i -> i.intValue()).toArray();
        return new Filtered(SigningThreshold.thresholdMet(threshold, arrIndexes), arrIndexes.length,
                            new JohnHancock(algorithm, filtered, sequenceNumber));
    }

    public SignatureAlgorithm getAlgorithm() {
        return algorithm;
    }

    public byte[][] getBytes() {
        return bytes;
    }

    public ULong getSequenceNumber() {
        return sequenceNumber;
    }

    @Override
    public int hashCode() {
        final int prime = 31;
        int result = 1;
        result = prime * result + Arrays.deepHashCode(bytes);
        result = prime * result + Objects.hash(algorithm);
        return result;
    }

    public int signatureCount() {
        return bytes.length;
    }

    /**
     * The parts of the signature combined. This is not the identity of what was signed: a signer can make one signature
     * that fits several messages, and several that fit one.
     */
    public Digest toDigest(DigestAlgorithm digestAlgorithm) {
        if (digestAlgorithm.digestLength() * 2 != algorithm.signatureLength()) {
            throw new IllegalArgumentException(
            "Cannot convert to a hash, as digest and signature length are not compatible");
        }
        Digest combined = digestAlgorithm.getOrigin();
        for (byte[] segment : bytes) {
            combined = combined.xor(
            new Digest(digestAlgorithm, Arrays.copyOf(segment, digestAlgorithm.digestLength())));
            combined = combined.xor(
            new Digest(digestAlgorithm, Arrays.copyOfRange(segment, digestAlgorithm.digestLength(), segment.length)));
        }
        return combined;
    }

    public Sig toSig() {
        return Sig.newBuilder()
                  .setCode(algorithm.signatureCode())
                  .setSequenceNumber(sequenceNumber.longValue())
                  .addAllSignatures(Arrays.asList(bytes).stream().map(b -> ByteString.copyFrom(b)).toList())
                  .build();
    }

    @Override
    public String toString() {
        return "Sig[" + Arrays.asList(bytes).stream().map(b -> Hex.hexSubString(b, 12)).toList() + ":"
        + algorithm.signatureCode() + " #" + sequenceNumber + "]";
    }

    /**
     * Whether enough of the keys signed the message. A position may be empty, for a key that did not sign. Anything else
     * that does not verify is refused, also when the others are enough: it is not from the signer, and a copy of the
     * signature could carry whatever someone put there.
     */
    public boolean verify(SigningThreshold threshold, Map<Integer, PublicKey> keys, InputStream input) {
        byte[] message;
        try {
            message = input.readAllBytes(); // every signature is over the whole message
        } catch (IOException e) {
            LoggerFactory.getLogger(JohnHancock.class).error("Cannot read the message", e);
            return false;
        }
        var verifiedSignatures = new ArrayList<Integer>();
        for (int i = 0; i < bytes.length; i++) {
            var publicKey = keys.get(i);
            if (publicKey == null) {
                return false;
            }
            if (bytes[i].length == 0) {
                continue;
            }
            if (!verify(publicKey, bytes[i], message)) {
                return false;
            }
            verifiedSignatures.add(i);
        }
        return SigningThreshold.thresholdMet(threshold, verifiedSignatures.stream().mapToInt(i -> i).toArray());
    }

    /** Whether this is the key's signature, and of the algorithm that this signature says it is */
    private boolean verify(PublicKey publicKey, byte[] signature, byte[] message) {
        try {
            return SignatureAlgorithm.lookup(publicKey) == algorithm && algorithm.verify(publicKey, signature,
                                                                                         new ByteArrayInputStream(
                                                                                         message));
        } catch (IllegalArgumentException e) {
            LoggerFactory.getLogger(JohnHancock.class).debug("No signature can be verified with the key", e);
            return false;
        }
    }
}
