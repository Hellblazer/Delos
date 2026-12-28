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
import com.hellblazer.delos.cryptography.proto.Biff;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class NamesTest {
    private static final int USES = 4;

    private final List<Digest> all  = new ArrayList<>();
    private       int          made = 0;
    private       int          room = 100;
    private final Names        names = new Names(() -> room, taker -> {
        made++;
        for (int i = 0; i < all.size(); i++) {
            taker.take(all.get(i), i);
        }
    }, USES);

    private void useUp() {
        for (int i = 0; i < USES; i++) {
            names.differing(List.of(7L));
        }
    }

    private static Digest name(int i) {
        return DigestAlgorithm.DEFAULT.digest("name " + i);
    }

    private static boolean has(Biff biff, Digest name) {
        return BloomFilter.<Digest>from(biff).contains(name);
    }

    private void add(int i) {
        all.add(name(i));
        names.add(name(i), all.size() - 1);
    }

    @Test
    public void theFilterStaysWhileOthersHaveTheSame() {
        add(0);
        var first = names.filter();
        assertTrue(has(first, name(0)));
        for (int i = 0; i < 10 * USES; i++) {
            assertEquals(List.of(), which(names.differing(names.sums())));
            assertSame(first, names.filter());
        }
        assertEquals(1, made);
    }

    @Test
    public void whatIsAddedIsNamedAtOnce() {
        add(0);
        names.filter();
        add(1);
        var biff = names.filter();
        assertTrue(has(biff, name(0)));
        assertTrue(has(biff, name(1)));
        assertEquals(1, made);
    }

    /** What one hides by chance, the next does not */
    @Test
    public void theNextHasAnotherSeed() {
        add(0);
        var first = names.filter();
        useUp();
        var second = names.filter();
        assertNotEquals(first.getSeed(), second.getSeed());
        assertTrue(has(second, name(0)));
        assertEquals(2, made);
    }

    /** An overfull filter would name what this member lacks */
    @Test
    public void aFullFilterIsReplaced() {
        room = 10;
        names.filter();
        for (int i = 0; i < 10; i++) {
            add(i);
        }
        names.filter();
        assertEquals(1, made);
        room = 20;
        add(10);
        var biff = names.filter();
        assertEquals(2, made);
        all.forEach(name -> assertTrue(has(biff, name)));
    }

    @Test
    public void nothingOfWhatIsGoneIsNamed() {
        add(0);
        names.filter();
        all.clear();
        names.forget();
        assertFalse(has(names.filter(), name(0)));
    }

    private Names of(int... levels) {
        return new Names(() -> 100, taker -> {
            for (int level : levels) {
                taker.take(name(level), level);
            }
        }, USES);
    }

    private static List<Integer> which(boolean[] levels) {
        return IntStream.range(0, levels.length).filter(i -> levels[i]).boxed().toList();
    }

    @Test
    public void tellsTheLevelsWhereTwoHaveNotTheSame() {
        var one = of(0, 1, 2, 5);
        assertEquals(6, one.sums().size());
        assertEquals(List.of(), which(of(0, 1, 2, 5).differing(one.sums())));
        assertEquals(List.of(1, 3), which(of(0, 2, 3, 5).differing(one.sums())));
        assertEquals(List.of(5), which(of(0, 1, 2).differing(one.sums())));
        assertEquals(List.of(7), which(of(0, 1, 2, 5, 7).differing(one.sums())));
    }

    /** From one that sends none, or has nothing */
    @Test
    public void withoutSumsAllLevelsDiffer() {
        assertEquals(Names.SUMS, which(of(0, 1).differing(List.of())).size());
    }

    @Test
    public void whatIsAddedChangesTheSum() {
        add(0);
        names.filter();
        add(1);
        assertEquals(of(0, 1).sums(), names.sums());
        assertEquals(1, made);
        useUp();
        names.filter();
        assertEquals(of(0, 1).sums(), names.sums());
        assertEquals(2, made);
    }
}
