/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class AsidesTest {
    @Test
    public void thereAreNoMoreThanTheLimitToOneMember() {
        var asides = new Asides();
        var a = DigestAlgorithm.DEFAULT.digest("a");
        var b = DigestAlgorithm.DEFAULT.digest("b");
        var c = DigestAlgorithm.DEFAULT.digest("c");
        assertTrue(asides.begin(a, b, 2));
        assertFalse(asides.begin(a, b, 2), "there is one about it");
        assertTrue(asides.begin(a, c, 2));
        assertFalse(asides.begin(a, a, 2));
        assertTrue(asides.begin(b, a, 2), "another member");
        asides.end(a, b);
        assertTrue(asides.begin(a, a, 2));
        assertFalse(asides.begin(a, b, 2));
    }
}
