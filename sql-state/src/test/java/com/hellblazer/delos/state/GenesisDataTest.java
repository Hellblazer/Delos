/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.proto.Executions;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.state.proto.Txn;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The founders of a chain have to make the same genesis block, each in a process of its own
 *
 * @author hal.hildebrand
 */
public class GenesisDataTest {
    /** Prints the hash of the genesis transactions that this process makes */
    public static class Founder {
        public static void main(String[] args) {
            // each in a transaction of its own, which is either a migration or a batch
            var schema = Txn.newBuilder().setMigration(MigrationTest.bookSchemaMigration()).build();
            var table = Txn.newBuilder().setBatch(Mutator.batch("create table authors (id int)")).build();
            var transactions = Executions.newBuilder()
                                         .addAllExecutions(CHOAM.toGenesisData(List.of(schema, table)))
                                         .build();
            System.out.println("genesis: " + DigestAlgorithm.DEFAULT.digest(transactions.toByteString()));
        }
    }

    /** The clocks of the two show different times, so that the test need not wait for the time to change */
    @Test
    public void separateProcessesMakeTheSame() throws Exception {
        assertEquals(founder("Asia/Tokyo"), founder("America/Los_Angeles"));
    }

    @Test
    public void resourcesDoNotDependOnTheOrderOfTheMap() throws Exception {
        var root = MigrationTest.BOOK_RESOURCE_PATH;
        Map<Path, URL> ascending = new LinkedHashMap<>();
        Map<Path, URL> descending = new LinkedHashMap<>();
        var names = List.of("/a.xml", "/b/a.xml", "/b/b.xml", "/c.xml");
        var url = root.resolve(MigrationTest.BOOK_SCHEMA_ROOT).toUri().toURL();
        names.forEach(n -> ascending.put(Path.of(n), url));
        names.reversed().forEach(n -> descending.put(Path.of(n), url));
        assertEquals(Mutator.resourcesFrom(ascending), Mutator.resourcesFrom(descending));
        assertEquals(names, entries(ascending).stream().map(ZipEntry::getName).toList());
    }

    /** The compressed bytes depend on the zlib that a platform has */
    @Test
    public void resourcesAreNotCompressed() throws Exception {
        var url = MigrationTest.BOOK_RESOURCE_PATH.resolve(MigrationTest.BOOK_SCHEMA_ROOT).toUri().toURL();
        for (var entry : entries(Map.of(Path.of("/a.xml"), url))) {
            assertEquals(ZipEntry.STORED, entry.getMethod());
        }
    }

    /** A zip gives an entry that has no time the current one */
    @Test
    public void resourcesHaveOneTime() throws Exception {
        var url = MigrationTest.BOOK_RESOURCE_PATH.resolve(MigrationTest.BOOK_SCHEMA_ROOT).toUri().toURL();
        for (var entry : entries(Map.of(Path.of("/a.xml"), url))) {
            assertEquals(LocalDateTime.of(2000, 1, 1, 0, 0), entry.getTimeLocal());
            assertNull(entry.getExtra());
        }
    }

    private static List<ZipEntry> entries(Map<Path, URL> resources) throws IOException {
        var entries = new ArrayList<ZipEntry>();
        try (var zip = new ZipInputStream(Mutator.resourcesFrom(resources).newInput())) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                entries.add(entry);
            }
        }
        return entries;
    }

    private static String founder(String zone) throws Exception {
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                         "-Duser.timezone=" + zone, "-cp", System.getProperty("java.class.path"),
                                         Founder.class.getName()).redirectErrorStream(true).start();
        try {
            var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(process.waitFor(60, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), output);
            return output.lines().filter(l -> l.startsWith("genesis: ")).findFirst().orElseThrow();
        } finally {
            process.destroyForcibly();
        }
    }
}
