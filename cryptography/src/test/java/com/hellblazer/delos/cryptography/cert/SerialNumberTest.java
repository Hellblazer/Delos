/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography.cert;

import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Test;

import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author hal.hildebrand
 */
public class SerialNumberTest {

    /** RFC 5280, 4.1.2.2 */
    @Test
    public void serialNumbersArePositiveAndAtMostTwentyBytes() {
        var numbers = new HashSet<>();
        for (int i = 0; i < 16; i++) {
            var number = Utils.getMember(i).getX509Certificate().getSerialNumber();
            assertEquals(1, number.signum(), number.toString());
            assertTrue(number.toByteArray().length <= 20, number.toString());
            numbers.add(number);
        }
        assertEquals(16, numbers.size());
    }
}
