/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @author hal.hildebrand
 */
public class ParametersBoundsTest {

    /** A joiner may be given the checkpoint before the latest, so the members keep at least those two */
    @Test
    public void keepsThePrecedingCheckpoint() {
        assertThrows(IllegalArgumentException.class, () -> Parameters.newBuilder().setMaxCachedCheckpoints(1));
    }
}
