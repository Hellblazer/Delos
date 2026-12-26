/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.bloomFilters;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.BitSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.google.common.collect.ConcurrentHashMultiset;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.bloomFilters.Hash.BytesHasher;
import com.hellblazer.delos.bloomFilters.Hash.IntHasher;

/**
 * @author hal.hildebrand
 *
 */
public class HashTest {

    @Test
    public void avalanche() {
        IntStream.of(new int[] { 2, 4, 8, 16, 32 }).parallel().forEach(i -> {
            avalanche(i * 8);
        });
    }

    private void avalanche(Integer size) {
        ConcurrentHashMultiset<Integer> distribution = ConcurrentHashMultiset.create();
        ConcurrentHashMultiset<Integer> combined = ConcurrentHashMultiset.create();
        long seed = Entropy.nextSecureLong();
        IntStream.range(0, 10_000_000).parallel().forEach(i -> {
            BytesHasher hash = new Hash.BytesHasher(); // keeps state, so one for each thread
            byte[] a = new byte[size / 8];
            Entropy.nextSecureBytes(a);
            BitSet vector = BitSet.valueOf(a);
            hash.process(vector.toByteArray(), seed);
            long aH1 = hash.h1;
            long aH2 = hash.h2;

            vector.flip(Entropy.nextSecureInt(size));

            hash.process(vector.toByteArray(), seed);
            long bH1 = hash.h1;
            long bH2 = hash.h2;

            distribution.add(Long.bitCount(aH1 ^ bH1));
            distribution.add(Long.bitCount(aH2 ^ bH2));
            combined.add(Long.bitCount((aH1 + aH2) ^ (bH1 + bH2)));
        });
        record Maxi(int bit, int count) {}
        AtomicReference<Maxi> distMax = new AtomicReference<>(new Maxi(-1, -1));
        AtomicReference<Maxi> combMax = new AtomicReference<>(new Maxi(-1, -1));

        distribution.forEachEntry((bit, count) -> {
            if (distMax.get().count < count) {
                distMax.set(new Maxi(bit, count));
            }
        });
        combined.forEachEntry((bit, count) -> {
            if (combMax.get().count < count) {
                combMax.set(new Maxi(bit, count));
            }
        });
        assertEquals(32, distMax.get().bit, "size: " + size + " distibution: " + distribution.toString());
        assertEquals(32, combMax.get().bit, "size: " + size + "combined: " + combined.toString());
    }

    /** The bytes after the last whole 16 are part of the hash, however many there are */
    @Test
    public void everyByteCounts() {
        for (var length = 1; length <= 48; length++) {
            var key = new byte[length];
            var hash = new BytesHasher(key, 0x1638).identityHash();
            for (var at = 0; at < length; at++) {
                var other = key.clone();
                other[at] = 1;
                assertNotEquals(hash, new BytesHasher(other, 0x1638).identityHash(),
                                "byte " + at + " of " + length + " is not hashed");
            }
        }
    }

    /** Several threads look things up in one filter, so a look-up in the middle of another must not change it */
    @Test
    public void aLookUpDoesNotDisturbAnother() {
        var expected = new Hash<Long>(0x1638, 5, 10_000) {
            @Override
            protected Hasher<Long> newHasher() {
                return new Hash.LongHasher();
            }
        }.hashes(1L);

        assertArrayEquals(expected, new Interrupted().hashes(1L));
    }

    /** Hashes 2 while it hashes 1, as another thread could */
    private static class Interrupted extends Hash<Long> {
        private Interrupted() {
            super(0x1638, 5, 10_000);
        }

        @Override
        protected Hasher<Long> newHasher() {
            return new InterruptedHasher();
        }

        private class InterruptedHasher extends Hasher<Long> {
            @Override
            protected Hasher<Long> clone() {
                return new InterruptedHasher();
            }

            @Override
            void processIt(Long key) {
                if (key == 1L) {
                    hashes(2L);
                }
                process(key.longValue());
            }

            private int[] hashes(long key) {
                return Interrupted.this.hashes(key);
            }
        }
    }

    @Test
    void kIntHashes() {
        IntStream.range(3, 7).parallel().forEach(k -> {
            IntStream.of(new int[] { 80, 1500, 10_000, 100_000 }).parallel().forEach(m -> {
                intHashes(k, m);
            });
        });
    }

    private void intHashes(int k, int m) {
        ConcurrentHashMultiset<Integer> frequency = ConcurrentHashMultiset.create();
        long seed = 0x1638;

        IntStream.range(0, m * 2).parallel().forEach(i -> {
            IntHasher hash = new Hash.IntHasher();
            int[] hashes = hash.hashes(k, Entropy.nextSecureInt(), m, seed);
            IntStream.of(hashes).forEach(j -> frequency.add(j));
        });
        double missing = m - frequency.elementSet().size();
        double pc = ((missing / m) * 100.0);
        if (pc < 0.5 | missing < 2.0) {
            System.out.println(String.format("Missing: k: %s m: %s missing: %s : %s seed: %s", k, m, (int) missing, pc,
                                             seed));
        } else {
            System.out.println(String.format("OK: k: %s m: %s missing: %s : %s", k, m, (int) missing, pc));
        }
    }
}
