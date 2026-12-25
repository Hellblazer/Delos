/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @author hal.hildebrand
 */
public class ParametersBoundsTest {

    /** A joiner whose checkpoint the members have dropped asks again, so one is enough */
    @Test
    public void keepsAsFewAsOneCheckpoint() {
        assertEquals(1, Parameters.newBuilder().setMaxCachedCheckpoints(1).getMaxCachedCheckpoints());
        assertThrows(IllegalArgumentException.class, () -> Parameters.newBuilder().setMaxCachedCheckpoints(0));
    }
}
