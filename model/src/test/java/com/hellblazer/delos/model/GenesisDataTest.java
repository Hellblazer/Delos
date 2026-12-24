/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The founders of a domain have to make the same genesis block, each in a process of its own
 *
 * @author hal.hildebrand
 */
public class GenesisDataTest {
    /** Prints the hash of the migration that this process makes */
    public static class Founder {
        public static void main(String[] args) {
            System.out.println("migration: " + DigestAlgorithm.DEFAULT.digest(Domain.boostrapMigration().toByteString()));
        }
    }

    /** The clocks of the two show different times, so that the test need not wait for the time to change */
    @Test
    public void separateProcessesMakeTheSameMigration() throws Exception {
        assertEquals(founder("Asia/Tokyo"), founder("America/Los_Angeles"));
    }

    private static String founder(String zone) throws Exception {
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                         "-Duser.timezone=" + zone, "-cp", System.getProperty("java.class.path"),
                                         Founder.class.getName()).redirectErrorStream(true).start();
        try {
            var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(process.waitFor(60, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), output);
            return output.lines().filter(l -> l.startsWith("migration: ")).findFirst().orElseThrow();
        } finally {
            process.destroyForcibly();
        }
    }
}
