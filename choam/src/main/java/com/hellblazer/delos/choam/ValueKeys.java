/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.proto.ViewMember;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.bls.BLSKeyPair;
import com.hellblazer.delos.cryptography.bls.BLSProvider;
import com.hellblazer.delos.cryptography.bls.BLSPublicKey;
import com.hellblazer.delos.cryptography.bls.BLSSecretKey;
import com.hellblazer.delos.cryptography.bls.ProofOfPossession;
import com.hellblazer.delos.cryptography.bls.impl.TekuBLSProvider;
import com.hellblazer.delos.ethereal.BlsLevelValues;
import com.hellblazer.delos.ethereal.LevelValues;

import java.util.Map;

/**
 * The BLS keys from which the members of a committee get their values for the vote on timing units. A member makes a new
 * one with each consensus key, and its join names both.
 *
 * @author hal.hildebrand
 */
final class ValueKeys {
    private static final BLSProvider PROVIDER = TekuBLSProvider.getInstance();

    private ValueKeys() {
    }

    static BLSKeyPair generate() {
        return BLSKeyPair.generate(PROVIDER);
    }

    /** Name the key in the join */
    static ViewMember.Builder name(ViewMember.Builder join, BLSPublicKey key) {
        return join.setValueKey(ByteString.copyFrom(key.toBytesCompressed()))
                   .setValueKeyProof(ByteString.copyFrom(key.proofOfPossession().compressedSignature()));
    }

    /** The key the join names, null if it names none, or one which its member does not prove to have */
    static BLSPublicKey of(ViewMember join) {
        if (join.getValueKey().size() != BLSPublicKey.COMPRESSED_SIZE
        || join.getValueKeyProof().size() != ProofOfPossession.COMPRESSED_SIZE) {
            return null;
        }
        var key = new BLSPublicKey(join.getValueKey().toByteArray(),
                                   new ProofOfPossession(join.getValueKeyProof().toByteArray()));
        return key.verifyPoP(PROVIDER) ? key : null;
    }

    static BLSKeyPair restore(ViewMember join, ByteString secret) {
        var key = of(join);
        if (key == null || secret.size() != BLSSecretKey.SCALAR_SIZE) {
            throw new IllegalStateException("Cannot restore the value key of: " + Digest.from(join.getId()));
        }
        var pair = new BLSKeyPair(key, new BLSSecretKey(secret.toByteArray(), PROVIDER));
        var check = join.getId().toByteArray();
        if (!PROVIDER.verify(key.toBytesCompressed(), check, pair.sign(check).toBytes())) {
            throw new IllegalStateException("The secret kept is not that of the value key of: " + Digest.from(join.getId()));
        }
        return pair;
    }

    /**
     * The values of the committee that the block names. They depend on what was drawn for the view, see
     * {@link CommitteeDraw}, which nobody knows before the keys of all members are settled. So a member cannot search for a
     * key with values it likes. In the first view they depend on the hash of the genesis block, which covers all keys.
     *
     * @param roster - the process ids of the members
     * @param own    - the key of the member
     */
    static LevelValues values(HashedBlock view, Map<Digest, Short> roster, Digest member, BLSKeyPair own,
                              DigestAlgorithm algorithm) {
        final Reconfigure committee = view.block.hasGenesis() ? view.block.getGenesis().getInitialView()
                                                              : view.block.getReconfigure();
        var keys = new BLSPublicKey[roster.size()];
        for (var join : committee.getJoinsList()) {
            var vm = join.getMember().getVm();
            var pid = roster.get(Digest.from(vm.getId()));
            if (pid != null) {
                keys[pid] = of(vm);
            }
        }
        return new BlsLevelValues(roster.get(member), own.secretKey(), keys, CommitteeDraw.seed(CommitteeDraw.of(view), algorithm), algorithm,
                                  PROVIDER);
    }
}
