/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.proto.Biff;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Votes are looked for among those a member has use for, however many there are of older units.
 *
 * @author hal.hildebrand
 */
public class VotesTest {
    private static final int   EPOCH = 3;
    private static final short NPROC = 4;

    private       List<Integer> output = List.of();
    private final Votes<Long>   votes  = of(1000);

    private Votes<Long> of(int size) {
        var config = Config.newBuilder().setnProc(NPROC).setPid((short) 0).setEpochLength(2000).setSigner(mock(Signer.class)).build();
        return new Votes<>(EPOCH, config, 3, size, v -> v, v -> PreUnit.decode(v).creator() == 0, () -> output);
    }

    /** The vote is the id of its unit here */
    private static long unit(int creator, int height) {
        return PreUnit.id(height, (short) creator, EPOCH);
    }

    private static Digest name(long unit) {
        return DigestAlgorithm.DEFAULT.digest("vote " + unit);
    }

    private static void add(Votes<Long> votes, int creator, int height) {
        var unit = unit(creator, height);
        votes.all().put(name(unit), unit);
        votes.add(name(unit));
    }

    private static Set<Long> differing(Votes<Long> votes, List<Integer> output, List<Long> sums) {
        var found = new HashSet<Long>();
        votes.differing(output, sums, (name, vote) -> {
            assertEquals(name(vote), name);
            assertTrue(found.add(vote));
        });
        return found;
    }

    private static boolean has(Biff biff, long unit) {
        return BloomFilter.<Digest>from(biff).contains(name(unit));
    }

    /** One of them has started again, and holds none of the votes for what it has output */
    @Test
    public void twoAreTheSameWhateverTheyHaveOfOlderUnits() {
        output = List.of(0, 90, 90, 0);
        var again = of(1000);
        for (int height = 0; height < 92; height++) {
            add(votes, 1, height);
            if (height >= 90) {
                add(again, 1, height);
            }
        }
        assertEquals(Set.of(), differing(votes, output, Names.toSend(again.sums(output))));
        assertEquals(Set.of(), differing(again, output, Names.toSend(votes.sums(output))));

        add(votes, 2, 91);
        assertEquals(Set.of(unit(1, 91), unit(2, 91)), differing(votes, output, Names.toSend(again.sums(output))));
        assertEquals(Set.of(unit(1, 0), unit(1, 1), unit(1, 2)), differing(votes, List.of(), List.of()));
    }

    /** Votes for older units are not named again. Those for units further on are, so that they are not sent once more */
    @Test
    public void aFilterNamesWhatFollowsTheOutput() {
        for (int height = 0; height < 60; height++) {
            add(votes, 1, height);
        }
        output = List.of(0, 40, 0, 0);
        var biff = votes.filter();
        for (int height = 40; height < 55; height++) {
            assertTrue(has(biff, unit(1, height)), "height: " + height);
        }
        assertFalse(has(biff, unit(1, 39)));
        add(votes, 2, 0);
        assertTrue(has(votes.filter(), unit(2, 0)), "came after the filter was made");
    }

    /** What one hides by chance, the next does not. Nothing else tells that something was hidden */
    @Test
    public void afterAllOthersHaveSeenItTheFilterIsReplaced() {
        add(votes, 1, 0);
        var first = votes.filter();
        for (int i = 1; i < NPROC; i++) {
            assertEquals(first, votes.filter());
        }
        var second = votes.filter();
        assertNotEquals(first.getSeed(), second.getSeed());
        assertTrue(has(second, unit(1, 0)));
    }

    /** The ones evicted are not found by their unit, and those always kept are */
    @Test
    public void whatHadToGoIsNotFound() {
        var few = of(2);
        add(few, 0, 0);
        add(few, 1, 0);
        add(few, 2, 0);
        assertEquals(Set.of(unit(0, 0), unit(2, 0)), differing(few, List.of(), List.of()));
        assertFalse(has(few.filter(), unit(1, 0)));

        var one = of(1);
        add(one, 0, 0);
        add(one, 1, 0); // goes at once
        assertEquals(Set.of(unit(0, 0)), differing(one, List.of(), List.of()));
        one.clear();
        assertEquals(Set.of(), differing(one, List.of(), List.of()));
    }
}
