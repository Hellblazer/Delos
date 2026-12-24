/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography;

import org.joou.ULong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * @author hal.hildebrand
 */
public class JohnHancockTest {

    @Test
    public void everySignatureOfASigIsKept() {
        var signatures = new byte[][] { { 1, 2 }, { 3, 4 }, { 5, 6 } };
        var original = new JohnHancock(SignatureAlgorithm.DEFAULT, signatures, ULong.valueOf(7));

        var read = JohnHancock.from(original.toSig());

        assertArrayEquals(signatures, read.getBytes());
        assertEquals(original, read);
        assertEquals(original.toSig(), read.toSig());
    }
}
