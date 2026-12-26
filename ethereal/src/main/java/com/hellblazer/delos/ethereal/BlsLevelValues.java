/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.bls.BLSProvider;
import com.hellblazer.delos.cryptography.bls.BLSPublicKey;
import com.hellblazer.delos.cryptography.bls.BLSSecretKey;
import com.hellblazer.delos.cryptography.bls.BLSSignature;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Level values from BLS signatures. For one key and one message there is exactly one BLS signature that verifies, so the
 * hash of the signature is a value the signer cannot choose, and that others cannot compute before they see it. This
 * does not hold for Ed25519, where a signer can make many signatures of one message.
 * <p>
 * A proof is checked when a vote needs its value, which is only on the levels that have a coin. A unit whose proof is
 * wrong is an ordinary unit without a value.
 *
 * @author hal.hildebrand
 */
public class BlsLevelValues implements LevelValues {
    private static final byte[] DOMAIN     = "delos.ethereal.level-value".getBytes(StandardCharsets.UTF_8);
    private static final int    MAX_CACHED = 4096;

    private final DigestAlgorithm               algorithm;
    private final Map<Digest, Optional<Digest>> checked = new ConcurrentHashMap<>();
    private final BLSPublicKey[]                keys;
    private final short                         pid;
    private final BLSProvider                   provider;
    private final BLSSecretKey                  secret;
    private final byte[]                        seed;

    /**
     * @param pid    - the process id of this member
     * @param secret - the key of this member
     * @param keys   - the keys of the committee by process id, null for a member without one. Their proofs of possession
     *               are to have been verified
     * @param seed   - depends on the keys of all members, so that a member cannot search for a key with values it likes
     *               before it knows the other keys
     */
    public BlsLevelValues(short pid, BLSSecretKey secret, BLSPublicKey[] keys, Digest seed, DigestAlgorithm algorithm,
                          BLSProvider provider) {
        this.pid = pid;
        this.secret = secret;
        this.keys = keys.clone();
        this.seed = seed.getBytes();
        this.algorithm = algorithm;
        this.provider = provider;
    }

    @Override
    public int proofLength() {
        return BLSSignature.COMPRESSED_SIZE;
    }

    @Override
    public byte[] prove(int epoch, int level) {
        return secret.sign(message(pid, epoch, level)).compressedBytes();
    }

    @Override
    public Digest value(Unit unit) {
        var known = checked.get(unit.hash());
        if (known == null) {
            known = Optional.ofNullable(check(unit));
            if (checked.size() >= MAX_CACHED) {
                checked.clear();
            }
            checked.put(unit.hash(), known);
        }
        return known.orElse(null);
    }

    private Digest check(Unit unit) {
        var key = unit.creator() >= 0 && unit.creator() < keys.length ? keys[unit.creator()] : null;
        var proof = unit.salt();
        if (key == null || proof.length != proofLength() || !provider.verify(key.toBytesCompressed(),
                                                                             message(unit.creator(), unit.epoch(),
                                                                                     unit.level()),
                                                                             proof)) {
            return null;
        }
        return algorithm.digest(proof);
    }

    /** With the member, so that one that joins with the key of another cannot use the other's proofs */
    private byte[] message(short creator, int epoch, int level) {
        return ByteBuffer.allocate(DOMAIN.length + seed.length + 10)
                         .put(DOMAIN)
                         .put(seed)
                         .putShort(creator)
                         .putInt(epoch)
                         .putInt(level)
                         .array();
    }
}
