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
import com.hellblazer.delos.ethereal.proto.OrderedEpoch;
import com.hellblazer.delos.ethereal.proto.PreUnit_s;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;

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

    /**
     * Write entries 0 and up, with a sync after each of those that are named
     *
     * @return where each entry starts in the file, and where the last ends
     */
    private long[] written(Path file, int count, IntPredicate syncAfter) throws IOException {
        var starts = new long[count + 1];
        try (var log = new FileConsensusLog(file)) {
            for (int i = 0; i < count; i++) {
                starts[i] = Files.size(file);
                log.append(entry(i));
                if (syncAfter.test(i)) {
                    log.sync();
                }
            }
            starts[count] = Files.size(file);
        }
        return starts;
    }

    private static void flip(Path file, long position) throws IOException {
        var bytes = Files.readAllBytes(file);
        bytes[Math.toIntExact(position)] ^= 1;
        Files.write(file, bytes);
    }

    private static void assertDamaged(Path file) throws IOException {
        var bytes = Files.readAllBytes(file);
        assertThrows(DamagedLogException.class, () -> read(file));
        assertArrayEquals(bytes, Files.readAllBytes(file), "the file is left as it is");
        assertThrows(DamagedLogException.class, () -> read(file));
    }

    @Test
    public void damageToASyncedEntryRefusesTheLog() throws Exception {
        for (int damaged = 0; damaged < 2; damaged++) {
            var file = dir.resolve("damaged-" + damaged);
            var starts = written(file, 3, i -> true);
            flip(file, starts[damaged + 1] - 1);
            assertDamaged(file);
        }
    }

    @Test
    public void damageToALengthDoesNotHideTheEntriesAfterIt() throws Exception {
        var file = dir.resolve("log");
        var starts = written(file, 3, i -> true);
        var whole = Files.readAllBytes(file);
        var length = ByteBuffer.wrap(whole).getInt(Math.toIntExact(starts[1]));
        for (var garbage : new int[] { 0, -1, Integer.MAX_VALUE, 1 << 20, length - 1, length + 1, whole.length }) {
            var bytes = whole.clone();
            ByteBuffer.wrap(bytes).putInt(Math.toIntExact(starts[1]), garbage);
            Files.write(file, bytes);
            assertDamaged(file);
        }
    }

    /** Damage or not, whoever only reads a log leaves it as it is */
    @Test
    public void readingDoesNotChangeTheLog() throws Exception {
        var file = dir.resolve("log");
        var starts = written(file, 4, i -> i < 2);
        assertEquals(4, FileConsensusLog.read(file).size());
        flip(file, starts[3] + 20);
        var bytes = Files.readAllBytes(file);

        assertEquals(List.of(entry(0), entry(1), entry(2)), FileConsensusLog.read(file));
        assertArrayEquals(bytes, Files.readAllBytes(file));

        var none = dir.resolve("none");
        assertThrows(UncheckedIOException.class, () -> FileConsensusLog.read(none));
        assertFalse(Files.exists(none));
        try (var _ = new FileConsensusLog(file)) {
            assertThrows(UncheckedIOException.class, () -> FileConsensusLog.read(file));
        }
    }

    /** What had not been synced when the machine lost power may be damaged anywhere, and nobody was told of it */
    @Test
    public void damageToWhatWasNeverSyncedIsCutOff() throws Exception {
        for (var inLength : new boolean[] { false, true }) {
            var file = dir.resolve("unsynced-" + inLength);
            var starts = written(file, 4, i -> i == 0);
            flip(file, inLength ? starts[1] : starts[2] - 1);
            try (var log = new FileConsensusLog(file)) {
                assertEquals(List.of(entry(0)), log.entries());
                assertEquals(starts[1], Files.size(file));
                log.append(entry(9));
                log.sync();
            }
            assertEquals(List.of(entry(0), entry(9)), read(file));
        }
    }

    /** The data of a unit is chosen by others, and may look like an entry */
    @Test
    public void bytesInAnEntryAreNotTakenForOne() throws Exception {
        var other = dir.resolve("other");
        var file = dir.resolve("log");
        var end = written(file, 1, i -> true)[1];
        long[] copied;
        try (var log = new FileConsensusLog(other)) {
            // the second entry of this log says that more had been synced than the log under test has before the copy
            log.append(LogEntry.newBuilder().setNote(ByteString.copyFrom(new byte[(int) end + 100])).build());
            log.sync();
            var start = Files.size(other);
            log.append(entry(1));
            copied = new long[] { start, Files.size(other) };
        }
        var copy = Arrays.copyOfRange(Files.readAllBytes(other), (int) copied[0], (int) copied[1]);
        var data = ByteString.copyFrom(new byte[1000])
                             .concat(ByteString.copyFrom(copy))
                             .concat(ByteString.copyFrom(new byte[50]));
        try (var log = new FileConsensusLog(file)) {
            log.append(LogEntry.newBuilder().setNote(data).build());
        }
        var bytes = Files.readAllBytes(file);
        Files.write(file, Arrays.copyOf(bytes, bytes.length - 10)); // torn

        assertEquals(List.of(entry(0)), read(file));
    }

    @Test
    @Timeout(20)
    public void aLongTailOfRubbishIsReadThroughOnce() throws Exception {
        var file = dir.resolve("log");
        var starts = written(file, 2, i -> i == 0);
        flip(file, starts[2] - 1);
        var rubbish = new byte[16 * 1024 * 1024];
        new Random(666).nextBytes(rubbish);
        Files.write(file, rubbish, StandardOpenOption.APPEND);
        Files.write(file, new byte[4 * 1024 * 1024], StandardOpenOption.APPEND);

        assertEquals(List.of(entry(0)), read(file));
        assertEquals(starts[1], Files.size(file));
    }

    @Test
    public void anExistingLogIsMadeReadableByItsOwnerOnly() throws Exception {
        var file = written(1);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        read(file);
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file));
    }

    @Test
    public void aSecondInstanceCannotOpenAnOpenLog() throws Exception {
        var file = written(1);
        var link = Files.createSymbolicLink(dir.resolve("link"), file);
        try (var log = new FileConsensusLog(file)) {
            assertThrows(UncheckedIOException.class, () -> new FileConsensusLog(file).close());
            assertThrows(UncheckedIOException.class, () -> new FileConsensusLog(link).close());
            assertTrue(lockedForOthers(file), "the lock was given up with the refusal");
            log.append(entry(1));
        }
        assertFalse(lockedForOthers(file), "the lock was not released");
        assertEquals(List.of(entry(0), entry(1)), read(file));
    }

    @Test
    public void aSecondProcessCannotWriteToAnOpenLog() throws Exception {
        var file = written(1);
        var holder = probe(file, "hold");
        try {
            assertEquals("locked", new BufferedReader(
            new InputStreamReader(holder.getInputStream(), StandardCharsets.UTF_8)).readLine());
            assertThrows(UncheckedIOException.class, () -> new FileConsensusLog(file).close());
        } finally {
            holder.getOutputStream().close();
            assertTrue(holder.waitFor(60, TimeUnit.SECONDS));
        }
        assertEquals(List.of(entry(0)), read(file));
    }

    /** Whether another process is refused the lock of the file */
    private boolean lockedForOthers(Path file) throws Exception {
        var process = probe(file, "try");
        assertTrue(process.waitFor(60, TimeUnit.SECONDS));
        var exit = process.exitValue();
        assertTrue(exit == 0 || exit == 3, "the probe failed: " + exit);
        return exit == 3;
    }

    private Process probe(Path file, String mode) throws IOException {
        var source = dir.resolve("Probe.java");
        Files.writeString(source, """
        import java.nio.channels.FileChannel;
        import java.nio.file.Path;
        import java.nio.file.StandardOpenOption;

        public class Probe {
            public static void main(String[] args) throws Exception {
                try (var channel = FileChannel.open(Path.of(args[0]), StandardOpenOption.WRITE)) {
                    if (channel.tryLock() == null) {
                        System.exit(3);
                    }
                    if (args[1].equals("hold")) {
                        System.out.println("locked");
                        System.out.flush();
                        System.in.read();
                    }
                }
            }
        }
        """);
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return new ProcessBuilder(java, source.toString(), file.toString(), mode).redirectError(
        ProcessBuilder.Redirect.INHERIT).start();
    }

    @Test
    public void aFailedWriteIsToldOnce() {
        var told = new CopyOnWriteArrayList<UncheckedIOException>();
        try (var log = new FailingLog(dir.resolve("log"))) {
            log.onFailure(told::add);
            log.append(entry(0));
            log.sync();
            assertEquals(List.of(), told);

            log.failWrites = true;
            assertThrows(UncheckedIOException.class, () -> log.append(entry(1)));
            assertEquals(1, told.size());
            assertThrows(UncheckedIOException.class, () -> log.append(entry(2)));
            log.sync();
            assertEquals(1, told.size());
        }
    }

    @Test
    public void aFailedSyncIsToldOnce() {
        var told = new CopyOnWriteArrayList<UncheckedIOException>();
        try (var log = new FailingLog(dir.resolve("log"))) {
            log.onFailure(told::add);
            log.append(entry(0));
            log.failSyncs = true;
            assertThrows(UncheckedIOException.class, log::sync);
            assertEquals(1, told.size());
            assertThrows(UncheckedIOException.class, log::sync);
            assertThrows(UncheckedIOException.class, () -> log.append(entry(1)));
            assertEquals(1, told.size());
        }
    }

    @Test
    public void aListenerWhichComesAfterTheFailureIsToldAtOnce() {
        var told = new CopyOnWriteArrayList<UncheckedIOException>();
        try (var log = new FailingLog(dir.resolve("log"))) {
            log.failWrites = true;
            assertThrows(UncheckedIOException.class, () -> log.append(entry(0)));
            log.onFailure(told::add);
            assertEquals(1, told.size());
        }
    }

    @Test
    public void closingIsNoFailure() {
        var told = new CopyOnWriteArrayList<UncheckedIOException>();
        var log = new FileConsensusLog(dir.resolve("log"));
        log.onFailure(told::add);
        log.append(entry(0));
        log.close();
        assertThrows(UncheckedIOException.class, () -> log.append(entry(1)));
        assertThrows(UncheckedIOException.class, log::sync);
        assertEquals(List.of(), told);
    }

    @Test
    @Timeout(60)
    public void closingWhileASyncRunsIsNoFailure() throws Exception {
        var told = new CopyOnWriteArrayList<UncheckedIOException>();
        var thrown = new AtomicReference<Throwable>();
        var log = new FailingLog(dir.resolve("log"));
        log.onFailure(told::add);
        log.append(entry(0));
        log.entered = new CountDownLatch(1);
        var syncing = Thread.ofPlatform().start(() -> {
            try {
                log.sync();
            } catch (Throwable t) {
                thrown.set(t);
            }
        });
        assertTrue(log.entered.await(10, TimeUnit.SECONDS));
        var closing = Thread.ofPlatform().start(log::close);
        closing.join(500); // time to close under the sync, should it not wait for it
        log.release.countDown();
        syncing.join(10_000);
        closing.join(10_000);

        assertNull(thrown.get());
        assertEquals(List.of(), told);
    }

    @Test
    @Timeout(60)
    public void theListenerIsCalledWithoutTheLocksOfTheLog() {
        var held = new AtomicBoolean();
        var others = new AtomicBoolean();
        var calls = new CopyOnWriteArrayList<UncheckedIOException>();
        for (var failSync : new boolean[] { false, true }) {
            others.set(false);
            try (var log = new FailingLog(dir.resolve("log-" + failSync))) {
                log.onFailure(e -> {
                    calls.add(e);
                    held.compareAndSet(false, Thread.holdsLock(log));
                    var other = Thread.ofPlatform().daemon().start(() -> {
                        log.entries();
                        try {
                            log.sync();
                        } catch (UncheckedIOException failed) {
                            // as it has failed
                        }
                        others.set(true);
                    });
                    try {
                        other.join(5_000);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
                log.append(entry(0));
                if (failSync) {
                    log.failSyncs = true;
                    assertThrows(UncheckedIOException.class, log::sync);
                } else {
                    log.failWrites = true;
                    assertThrows(UncheckedIOException.class, () -> log.append(entry(1)));
                }
                assertTrue(others.get(), "another thread waited on the listener's");
            }
        }
        assertEquals(2, calls.size());
        assertFalse(held.get());
    }

    private static class FailingLog extends FileConsensusLog {
        private final    CountDownLatch release = new CountDownLatch(1);
        private volatile CountDownLatch entered;
        private volatile boolean        failWrites;
        private volatile boolean        failSyncs;

        private FailingLog(Path file) {
            super(file);
        }

        @Override
        void put(byte[] record) throws IOException {
            if (failWrites) {
                throw new IOException("no room");
            }
            super.put(record);
        }

        @Override
        void force() throws IOException {
            if (failSyncs) {
                throw new IOException("the device is gone");
            }
            if (entered != null) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            super.force();
        }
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

    private static LogEntry unit(int epoch, String data, boolean taken) {
        var unit = PreUnit_s.newBuilder().setData(ByteString.copyFromUtf8(data)).build();
        var entry = LogEntry.newBuilder().setEpoch(epoch);
        return (taken ? entry.setTaken(unit) : entry.setUnit(unit)).build();
    }

    private static List<LogEntry> kept(ConsensusLog log, int epoch) {
        return Arrays.stream(log.kept(epoch)).mapToObj(log::read).toList();
    }

    @Test
    public void unitsCanBeReadAgainOnceTheyAreSynced() {
        var file = dir.resolve("log");
        var one = unit(3, "one", false);
        var two = unit(3, "two", true);
        var all = LogEntry.newBuilder().setEpoch(3).setGiven(OrderedEpoch.getDefaultInstance()).build();
        var vote = LogEntry.newBuilder().setEpoch(3).setEquivocator(1).build();
        try (var log = new FileConsensusLog(file)) {
            log.append(one);
            log.append(vote);
            log.append(unit(4, "other", false));
            assertEquals(List.of(), kept(log, 3), "a loss of power can take it");
            log.sync();
            log.append(two);
            assertEquals(List.of(one), kept(log, 3));
            log.append(all);
            assertEquals(-1, log.ordered(3), "a loss of power can take it");
            log.sync();
            assertEquals(List.of(one, two), kept(log, 3));
            assertEquals(all, log.read(log.ordered(3)));
            assertEquals(List.of(), kept(log, 5));
            assertEquals(-1, log.ordered(4));
            assertEquals(-1, log.ordered(5));
        }
        try (var log = new FileConsensusLog(file)) {
            assertEquals(List.of(one, vote, unit(4, "other", false), all), log.entries());
            log.sync();
            assertEquals(List.of(one, two), kept(log, 3));
            assertEquals(all, log.read(log.ordered(3)));
        }
    }

    @Test
    public void manyEntriesOfAnEpochAreAllFound() {
        try (var log = new FileConsensusLog(dir.resolve("log"))) {
            var written = IntStream.range(0, 100).mapToObj(i -> unit(1, "unit " + i, i % 2 == 0)).toList();
            written.forEach(log::append);
            log.sync();
            assertEquals(written, kept(log, 1));
        }
    }

    /** An interrupt closes a channel, and closing any descriptor of the file gives up the lock on it */
    @Test
    public void anInterruptedReaderHarmsNothing() throws Exception {
        var file = dir.resolve("log");
        try (var log = new FileConsensusLog(file)) {
            log.append(unit(1, "one", false));
            log.sync();
            var read = new AtomicReference<List<LogEntry>>();
            var reader = new Thread(() -> {
                Thread.currentThread().interrupt();
                read.set(kept(log, 1));
            });
            reader.start();
            reader.join();
            assertEquals(List.of(unit(1, "one", false)), read.get());
            assertTrue(lockedForOthers(file));
            log.append(unit(1, "two", false));
            log.sync();
            assertEquals(2, kept(log, 1).size());
        }
    }

    @Test
    public void readsNothingOnceClosed() {
        var log = new FileConsensusLog(dir.resolve("log"));
        log.append(unit(1, "one", false));
        log.sync();
        var at = log.kept(1)[0];
        log.close();
        assertThrows(ClosedLogException.class, () -> log.read(at));
    }

    @Test
    public void refusesEntriesOnceClosed() {
        var log = new FileConsensusLog(dir.resolve("log"));
        log.append(entry(1));
        log.close();
        assertThrows(ClosedLogException.class, () -> log.append(entry(1)));
        assertThrows(ClosedLogException.class, log::sync);
    }
}
