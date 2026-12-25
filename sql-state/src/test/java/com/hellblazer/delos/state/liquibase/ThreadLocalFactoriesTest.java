/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state.liquibase;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ThreadLocalFactoriesTest {

    @Test
    public void theFactoriesOfThisClassPathAreOfTheirThread() {
        assertDoesNotThrow(() -> ThreadLocalFactories.require());
    }

    @Test
    public void aSharedFactoryIsRefused() {
        var shared = new Object();
        var refused = assertThrows(IllegalStateException.class,
                                   () -> ThreadLocalFactories.require(ThreadLocalFactoriesTest.class, () -> shared));
        assertTrue(refused.getMessage().contains("liquibase-modified"), refused.getMessage());
    }
}
