/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.utils;

import org.junit.jupiter.api.Test;

import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author hal.hildebrand
 */
public class UtilsTest {

    /** The system gives those from 32768 on to others, and then the server cannot start */
    @Test
    public void aPortIsNotOneOfThoseThatTheSystemGivesOut() {
        for (int i = 0; i < 100; i++) {
            var port = Utils.allocatePort();
            assertTrue(port >= 10_000 && port < 32_768, "port: " + port);
        }
    }

    /** Those who ask for some ports, and only then listen on them, need a different one each time */
    @Test
    public void noPortIsGivenTwice() {
        var given = new HashSet<Integer>();
        for (int i = 0; i < 2_000; i++) {
            var port = Utils.allocatePort();
            assertTrue(port > 0 && given.add(port), "port: " + port + " after: " + i);
        }
    }
}
