/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.bloomFilters;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.proto.Biff;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.bloomFilters.BloomFilter.DigestBloomFilter;

/**
 * @author hal.hildebrand
 *
 */
public class BloomFilterTest {

    @Test
    public void smoke() throws Exception {
        int max = 1_000_000;
        double target = 0.000125;
        BloomFilter<Digest> biff = new DigestBloomFilter(Entropy.nextBitsStreamLong(), max, target);

        List<Digest> added = new ArrayList<>();
        for (int i = 0; i < max; i++) {
            byte[] hash = new byte[DigestAlgorithm.DEFAULT.digestLength()];
            Entropy.nextSecureBytes(hash);
            Digest d = new Digest(DigestAlgorithm.DEFAULT, hash);
            added.add(d);
            biff.add(d);
        }

        for (Digest d : added) {
            assertTrue(biff.contains(d));
        }

        List<Digest> failed = new ArrayList<>();
        int unknownSample = max * 4;

        for (int i = 0; i < unknownSample; i++) {
            byte[] hash = new byte[DigestAlgorithm.DEFAULT.digestLength()];
            Entropy.nextSecureBytes(hash);
//            if (i % 80_000 == 0) {
//                System.out.println();
//            }
//            if (i % 1000 == 0) {
//                System.out.print('.');
//            }
            Digest d = new Digest(DigestAlgorithm.DEFAULT, hash);
            if (biff.contains(d)) {
                failed.add(d);
            }
        }
        System.out.println();
        double failureRate = (double) failed.size() / (double) unknownSample;
        DecimalFormat format = new DecimalFormat("#.#############");
        System.out.print("Target failure rate: " + format.format(target) + " measured: " + format.format(failureRate)
        + "; failed: " + failed.size() + " out of " + unknownSample + " random probes");
    }

    /** The sender chooses these, and a look-up allocates as many hashes as it says */
    @Test
    public void aFilterNoMemberCouldHaveMadeIsRefused() {
        var good = new BloomFilter.DigestBloomFilter(0x666, 100, 0.01).toBff();
        for (int k : new int[] { Integer.MIN_VALUE, -1, 0, 31, 100_000_000, Integer.MAX_VALUE }) {
            refused(good.toBuilder().setK(k));
        }
        for (int m : new int[] { Integer.MIN_VALUE, -1, 0, good.getK() - 1 }) {
            refused(good.toBuilder().setM(m));
        }
        refused(good.toBuilder().clearBits().addAllBits(Collections.nCopies((good.getM() + 63) / 64 + 1, 1L)));
    }

    @Test
    public void everyFilterMadeHereIsTaken() {
        for (int n : new int[] { 1, 2, 10, 100, 10_000 }) {
            for (double p : new double[] { 1.0, 0.5, 0.01, 1.0 / (2.0 * n), 0.000_000_01, 0.000_000_001, 0 }) {
                var filter = new BloomFilter.DigestBloomFilter(0x666, n, p);
                var digests = IntStream.range(0, n).mapToObj(i -> DigestAlgorithm.DEFAULT.digest("n: " + i)).toList();
                digests.forEach(filter::add);

                BloomFilter<Digest> read = BloomFilter.from(filter.toBff());

                assertTrue(digests.stream().allMatch(read::contains), "n: " + n + " p: " + p);
                assertTrue(filter.equivalent(read), "n: " + n + " p: " + p);
            }
        }
    }

    private static void refused(Biff.Builder biff) {
        assertThrows(IllegalArgumentException.class, () -> BloomFilter.from(biff.build()),
                     () -> "k: " + biff.getK() + " m: " + biff.getM() + " bits: " + biff.getBitsCount());
    }
}
