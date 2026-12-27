/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Digests of several algorithms have one order, which agrees with equals
 *
 * @author hal.hildebrand
 */
public class DigestOrderTest {

    @Test
    public void digestsOfAllAlgorithmsHaveOneOrder() {
        var random = new Random(0x1638);
        var digests = new ArrayList<Digest>();
        for (var algorithm : DigestAlgorithm.values()) {
            digests.add(algorithm.getOrigin());
            if (algorithm != DigestAlgorithm.NONE) {
                digests.add(algorithm.getLast());
                for (int i = 0; i < 5; i++) {
                    digests.add(algorithm.random(random));
                }
            }
        }
        for (var a : digests) {
            for (var b : digests) {
                assertEquals(Integer.signum(a.compareTo(b)), -Integer.signum(b.compareTo(a)), a + " and " + b);
                assertEquals(a.equals(b), a.compareTo(b) == 0,
                             "%s %s and %s %s".formatted(a.getAlgorithm(), a, b.getAlgorithm(), b));
            }
        }
        var sorted = new ArrayList<>(new TreeSet<>(digests));
        assertEquals(digests.size(), sorted.size());
        for (int i = 0; i < 20; i++) {
            Collections.shuffle(digests, random);
            assertEquals(sorted, new ArrayList<>(new TreeSet<>(digests)));
        }
    }
}
