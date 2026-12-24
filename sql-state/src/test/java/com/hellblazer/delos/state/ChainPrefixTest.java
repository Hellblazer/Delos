/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.state.ChainPrefix.Chain;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class ChainPrefixTest {

    @Test
    public void acceptsMemberStoppedABlockEarly() {
        ChainPrefix.assertPrefixesOfTheLongest(List.of(chain("a", 0, 5), chain("b", 0, 4), chain("c", 0, 5)));
    }

    /** A member drops the blocks before its preceding checkpoint, and has reached a later one than the others */
    @Test
    public void acceptsMemberThatDroppedEarlierBlocks() {
        ChainPrefix.assertPrefixesOfTheLongest(List.of(chain("a", 3, 5), chain("b", 0, 4)));
    }

    /** The longest has reached two checkpoints since the last block of another, which a third member still has */
    @Test
    public void acceptsMemberWhoseLastBlockTheLongestHasDropped() {
        ChainPrefix.assertPrefixesOfTheLongest(List.of(chain("a", 5, 9), chain("b", 0, 4), chain("c", 3, 7)));
    }

    @Test
    public void refusesAnotherLastBlockThatTheLongestHasDropped() {
        assertRefuses("last block: 4 of: b", chain("a", 5, 9), diverged(chain("b", 0, 4), 4), chain("c", 3, 7));
    }

    @Test
    public void refusesChainThatNothingCanBeComparedWith() {
        assertRefuses("no member has a block of: b", chain("a", 5, 9), chain("b", 0, 4));
    }

    @Test
    public void refusesShorterChainWithAnotherLastBlock() {
        assertRefuses("last block: 4 of: b", chain("a", 0, 5), diverged(chain("b", 0, 4), 4));
    }

    @Test
    public void refusesEqualHeightsWithAnotherLastBlock() {
        assertRefuses("last block: 5 of: ", chain("a", 0, 5), diverged(chain("b", 0, 5), 5));
    }

    @Test
    public void refusesAnotherEarlierBlock() {
        assertRefuses("block: 2 of: b", chain("a", 0, 5), diverged(chain("b", 0, 4), 2));
    }

    private static void assertRefuses(String message, Chain... chains) {
        var error = assertThrows(AssertionFailedError.class,
                                 () -> ChainPrefix.assertPrefixesOfTheLongest(List.of(chains)));
        assertTrue(error.getMessage().startsWith(message), error.getMessage());
    }

    private static Chain chain(String member, int from, int to) {
        var hashes = new TreeMap<ULong, Digest>();
        IntStream.rangeClosed(from, to)
                 .forEach(h -> hashes.put(ULong.valueOf(h), DigestAlgorithm.DEFAULT.digest("block " + h)));
        return new Chain(member, hashes.lastKey(), hashes.lastEntry().getValue(), hashes);
    }

    private static Chain diverged(Chain chain, int height) {
        var hashes = new TreeMap<>(chain.hashes());
        hashes.put(ULong.valueOf(height), DigestAlgorithm.DEFAULT.digest("another block " + height));
        return new Chain(chain.member(), chain.height(), hashes.get(chain.height()), Map.copyOf(hashes));
    }
}
