/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.utils;

import org.junit.jupiter.api.Test;

import java.security.SecureRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * @author hal.hildebrand
 */
public class EntropyTest {

    /** Every byte of a seed as large as the state of the generator changes what it gives */
    @Test
    public void theWholeStateIsSeeded() {
        var first = Entropy.seeded(new Fixed(-1)).nextLong();
        assertEquals(first, Entropy.seeded(new Fixed(-1)).nextLong());
        for (int i = 0; i < 20; i++) {
            assertNotEquals(first, Entropy.seeded(new Fixed(i)).nextLong(), "byte: " + i);
        }
    }

    private static class Fixed extends SecureRandom {
        private final int changed;

        private Fixed(int changed) {
            this.changed = changed;
        }

        @Override
        public void nextBytes(byte[] bytes) {
            for (int i = 0; i < bytes.length; i++) {
                bytes[i] = (byte) (i == changed ? 0x55 : 0);
            }
        }
    }
}
