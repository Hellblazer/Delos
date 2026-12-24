/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.ethereal.proto.LogEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class FileConsensusLogTest {

    @TempDir
    private Path dir;

    private static LogEntry entry(int i) {
        return LogEntry.newBuilder().setEpoch(i).setNote(ByteString.copyFromUtf8("entry " + i)).build();
    }

    private static List<LogEntry> read(Path file) {
        try (var log = new FileConsensusLog(file)) {
            return log.entries();
        }
    }

    private Path written(int count) {
        var file = dir.resolve("log");
        try (var log = new FileConsensusLog(file)) {
            assertEquals(List.of(), log.entries());
            for (int i = 0; i < count; i++) {
                log.append(entry(i));
            }
            log.sync();
        }
        return file;
    }

    @Test
    public void cutAnywhereItHasTheWholeEntriesBeforeTheCutAndCanBeWrittenTo() throws Exception {
        var file = written(3);
        var bytes = Files.readAllBytes(file);
        var size = bytes.length / 3; // the entries but for epoch 0, which is not encoded, are of one length
        for (int length = 0; length <= bytes.length; length++) {
            var cut = dir.resolve("cut-" + length);
            Files.write(cut, Arrays.copyOf(bytes, length));
            List<LogEntry> expected;
            try (var log = new FileConsensusLog(cut)) {
                expected = new ArrayList<>(log.entries());
                log.append(entry(9));
            }
            for (int i = 0; i < expected.size(); i++) {
                assertEquals(entry(i), expected.get(i));
            }
            assertTrue(expected.size() >= length / size - 1, "lost a whole entry at: " + length);
            expected.add(entry(9));
            assertEquals(expected, read(cut), "cut at: " + length);
        }
    }

    @Test
    public void entriesAfterADamagedOneAreNotTaken() throws Exception {
        var file = written(3);
        var bytes = Files.readAllBytes(file);
        bytes[bytes.length / 2] ^= 1;
        Files.write(file, bytes);
        assertEquals(List.of(entry(0)), read(file));
    }

    @Test
    public void onlyItsOwnerCanReadIt() throws Exception {
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(written(1)));
    }

    @Test
    public void refusesEntriesOnceClosed() {
        var log = new FileConsensusLog(dir.resolve("log"));
        log.close();
        assertThrows(UncheckedIOException.class, () -> log.append(entry(1)));
    }
}
