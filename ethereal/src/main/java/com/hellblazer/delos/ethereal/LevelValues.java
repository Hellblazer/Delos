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
import com.hellblazer.delos.utils.Entropy;

/**
 * The value that each member has for each level of an epoch. A member can compute its own, others learn it from the
 * member's unit of that level, and nobody can choose it. The vote on a timing unit takes its coin from these values.
 * <p>
 * What a unit carries is the proof, in its salt. The value follows from the proof.
 *
 * @author hal.hildebrand
 */
public interface LevelValues {

    /**
     * Values without proof, for tests and for members that trust each other: the proof is random, so a member can pick
     * its value. That can delay a decision, it cannot make two members decide differently.
     */
    static LevelValues unproven(DigestAlgorithm algorithm) {
        return new LevelValues() {
            @Override
            public int proofLength() {
                return algorithm.digestLength();
            }

            @Override
            public byte[] prove(int epoch, int level) {
                var proof = new byte[proofLength()];
                Entropy.nextSecureBytes(proof);
                return proof;
            }

            @Override
            public Digest value(Unit unit) {
                return algorithm.digest(unit.salt());
            }
        };
    }

    /** The number of bytes in a proof. A unit with a salt of another length is refused */
    int proofLength();

    /** The proof of this member's value */
    byte[] prove(int epoch, int level);

    /**
     * The value the creator of the unit has for the unit's level. It depends on the unit and the keys of the committee
     * alone, so every member gets the same answer.
     *
     * @return null if what the unit carries does not prove a value
     */
    Digest value(Unit unit);
}
