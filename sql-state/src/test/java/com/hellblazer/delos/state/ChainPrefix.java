/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.cryptography.Digest;
import org.joou.ULong;

import java.util.Collection;
import java.util.Comparator;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Compares the chains of members that were stopped one after another. Those still running may have added a block
 * meanwhile, so the chains need not end at the same height, but each must be the beginning of the longest.
 *
 * @author hal.hildebrand
 */
final class ChainPrefix {
    private ChainPrefix() {
    }

    static void assertPrefixesOfTheLongest(Collection<Chain> chains) {
        var longest = chains.stream().max(Comparator.comparing(Chain::height)).orElseThrow();
        for (var chain : chains) {
            assertEquals(longest.hashes.get(chain.height), chain.hash,
                         "last block: " + chain.height + " of: " + chain.member + " is not in the longest chain");
            chain.hashes.forEach((height, hash) -> {
                var expected = longest.hashes.get(height);
                // a member keeps only the blocks since its preceding checkpoint, and the view chain
                if (expected != null) {
                    assertEquals(expected, hash, "block: " + height + " of: " + chain.member);
                }
            });
        }
    }

    /**
     * @param height the last block the member has applied
     * @param hash   the hash of that block
     * @param hashes the blocks the member has stored
     */
    record Chain(Object member, ULong height, Digest hash, Map<ULong, Digest> hashes) {
    }
}
