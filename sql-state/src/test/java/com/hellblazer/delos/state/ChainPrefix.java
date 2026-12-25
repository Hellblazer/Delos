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
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Compares the chains of members that were stopped one after another. Those still running may have added blocks
 * meanwhile, so the chains need not end at the same height, but they must agree on every height that two of them have.
 * A member keeps only the blocks since its preceding checkpoint, and the view chain, so the longest chain may lack the
 * last block of another. A third may still have it.
 *
 * @author hal.hildebrand
 */
final class ChainPrefix {
    private ChainPrefix() {
    }

    static void assertPrefixesOfTheLongest(Collection<Chain> chains) {
        var longestFirst = chains.stream().sorted(Comparator.comparing(Chain::height).reversed()).toList();
        var known = new HashMap<ULong, Digest>();
        for (var chain : longestFirst) {
            assertEquals(chain.hashes.get(chain.height), chain.hash, "last block of: " + chain.member);
            assertTrue(known.isEmpty() || chain.hashes.keySet().stream().anyMatch(known::containsKey),
                       "no member has a block of: " + chain.member);
            chain.hashes.forEach((height, hash) -> {
                var last = height.equals(chain.height) ? "last block: " : "block: ";
                assertEquals(known.getOrDefault(height, hash), hash, last + height + " of: " + chain.member);
            });
            known.putAll(chain.hashes);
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
