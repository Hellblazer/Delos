/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy.db;

import org.h2.mvstore.MVStore;
import org.h2.mvstore.MVStoreException;
import org.h2.store.fs.FileBaseDefault;
import org.h2.store.fs.FilePath;
import org.h2.store.fs.FilePathWrapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The power fails while a database is in use: of what was written to its file since it was last synced, any part may be
 * on the disk or not.
 *
 * @author hal.hildebrand
 */
public class WholeChunksTest {
    private static final int     PAGE = 4096;
    private static volatile Disk disk;

    @TempDir
    private Path directory;

    @Test
    public void aSyncedDatabaseHasAllThatWasCommitted() throws Exception {
        cut(true);
    }

    @Test
    public void aDatabaseIsWhole() throws Exception {
        cut(false);
    }

    /** The disk may keep the header, and not what was written before it */
    @Test
    public void whatTheHeaderNamesIsThereBeforeIt() throws Exception {
        FilePath.register(new Lossy());
        disk = new Disk(new byte[2 * PAGE]);
        var name = WholeChunks.name(directory.resolve("a.mv.db").toFile()).replace("chunks:", "chunks:lossy:");
        for (int pages : new int[] { 1, 3 }) {
            var chunk = new byte[pages * PAGE];
            Arrays.fill(chunk, (byte) pages);
            try (var file = FilePath.get(name).open("rw")) {
                file.write(ByteBuffer.wrap(chunk), 2 * PAGE);
                file.write(ByteBuffer.allocate(2 * PAGE), 0);
            }
            assertArrayEquals(chunk, Arrays.copyOfRange(disk.durable, 2 * PAGE, (2 + pages) * PAGE));
        }
    }

    /**
     * The power fails between any two writes and syncs, and again after the store was opened with what that had left. The
     * store uses its space again
     */
    @Test
    public void aStoreIsWholeWheneverThePowerFails() throws Exception {
        FilePath.register(new Lossy());
        var name = WholeChunks.name(directory.resolve("store.mv.db").toFile()).replace("chunks:", "chunks:lossy:");
        for (int seed = 0; seed < 8; seed++) {
            var random = new Random(seed);
            var size = new int[] { 60, 600, 6000, 20000 }[seed % 4]; // some commits are a chunk of one block
            var values = new HashMap<Integer, byte[]>();
            var left = new byte[0];
            for (int life = 0; life < 3; life++) {
                disk = new Disk(left);
                left = live(name, values, size, random, "seed: " + seed + " life: " + life);
            }
        }
    }

    /** @return what one of the last cuts has left */
    private byte[] live(String name, Map<Integer, byte[]> values, int size, Random random, String at) {
        var cuts = new ArrayList<byte[]>();
        var synced = new HashSet<Integer>();
        var watched = disk;
        try (var store = new MVStore.Builder().fileName(name).autoCommitDisabled().open()) {
            store.setRetentionTime(0);
            var map = store.<Integer, byte[]>openMap("values");
            synced.addAll(map.keySet());
            watched.changing = () -> {
                if (random.nextInt(4) == 0) {
                    var cut = watched.afterPowerLoss(random, random.nextInt(4));
                    cuts.add(cut);
                    whole(cut, synced, values, at + " cut: " + cuts.size());
                }
            };
            for (int i = 0; i < 60; i++) {
                int key = values.size();
                var value = new byte[1 + random.nextInt(size)];
                random.nextBytes(value);
                values.put(key, value);
                map.put(key, value);
                store.commit();
                if (map.size() > 25) {
                    var old = map.getKey(random.nextInt(12));
                    synced.remove(old);
                    map.remove(old);
                    store.commit();
                }
                if (random.nextInt(12) == 0) {
                    store.sync();
                    synced.clear();
                    synced.addAll(map.keySet());
                }
            }
            watched.changing = null;
            store.closeImmediately();
        }
        return cuts.get(cuts.size() - 1 - random.nextInt(5));
    }

    private void whole(byte[] cut, Set<Integer> synced, Map<Integer, byte[]> values, String at) {
        var before = disk;
        disk = new Disk(cut);
        try (var store = new MVStore.Builder().fileName("chunks:lossy:" + directory.resolve("cut.mv.db"))
                                              .autoCommitDisabled()
                                              .open()) {
            var map = store.<Integer, byte[]>openMap("values");
            assertTrue(map.keySet().containsAll(synced), at);
            map.forEach((key, value) -> assertArrayEquals(values.get(key), value, at));
            store.closeImmediately();
        } catch (MVStoreException e) {
            throw new AssertionError(at, e);
        } finally {
            disk = before;
        }
    }

    @Test
    public void onlyADatabaseWithAFileOfItsOwnHereGetsAnotherUrl() {
        assertEquals("jdbc:h2:chunks:/a/b", WholeChunks.url("jdbc:h2:file:/a/b"));
        assertEquals("jdbc:h2:chunks:~/b;USER=x", WholeChunks.url("jdbc:h2:~/b;USER=x"));
        assertEquals("jdbc:h2:chunks:C:/b", WholeChunks.url("jdbc:h2:C:/b"));
        assertEquals("jdbc:h2:synced:/a/b;USER=x;WRITE_DELAY=0", WholeChunks.syncedUrl("jdbc:h2:file:/a/b;USER=x"));
        assertEquals("jdbc:h2:synced:/a/b;write_delay=10", WholeChunks.syncedUrl("jdbc:h2:file:/a/b;write_delay=10"));
        for (var other : new String[] { "jdbc:h2:mem:", "jdbc:h2:mem:a;DB_CLOSE_DELAY=-1", "jdbc:h2:tcp://host/~/a",
                                        "jdbc:h2:split:/a/b", "jdbc:postgresql://host/a" }) {
            assertEquals(other, WholeChunks.url(other));
            assertEquals(other, WholeChunks.syncedUrl(other));
        }
    }

    private void cut(boolean synced) throws Exception {
        FilePath.register(new Lossy());
        for (int run = 0; run < 2; run++) {
            var random = new Random(run);
            var file = directory.resolve("run-" + synced + run);
            // made before, as what is lost of a database that was never synced can be all of it
            try (var connection = DriverManager.getConnection("jdbc:h2:file:" + file)) {
                connection.createStatement().execute("create table e(id int primary key, d varbinary(2000) not null)");
            }
            disk = new Disk(Files.readAllBytes(Path.of(file + ".mv.db")));
            var url = "jdbc:h2:file:" + file;
            url = synced ? WholeChunks.syncedUrl(url) : WholeChunks.url(url);
            url = url.replace("chunks:", "chunks:lossy:").replace("synced:", "synced:lossy:");
            try (var connection = DriverManager.getConnection(url)) {
                connection.setAutoCommit(false);
                int id = 0;
                for (int cut = 0; cut < 25; cut++) {
                    for (int i = random.nextInt(20); i >= 0; i--) {
                        insert(connection, ++id);
                        Thread.sleep(random.nextInt(synced ? 2 : 8)); // for the thread in the background
                    }
                    check("run: " + run + " cut: " + cut, disk.afterPowerLoss(random, cut), synced ? id : 0);
                }
            }
        }
    }

    private void check(String at, byte[] left, int committed) throws Exception {
        var name = directory.resolve("cut");
        Files.write(Path.of(name + ".mv.db"), left);
        try (var connection = DriverManager.getConnection("jdbc:h2:file:" + name + ";TRACE_LEVEL_FILE=0");
             var rows = connection.createStatement().executeQuery("select id, d from e order by id")) {
            int found = 0;
            while (rows.next()) {
                assertEquals(++found, rows.getInt(1), at);
                assertArrayEquals(content(found), rows.getBytes(2), at);
            }
            assertTrue(found >= committed, at + " found: " + found + " of: " + committed);
        }
    }

    private static byte[] content(int id) {
        var bytes = new byte[200 + id % 700];
        new Random(id).nextBytes(bytes);
        return bytes;
    }

    private static void insert(Connection connection, int id) throws Exception {
        try (var insert = connection.prepareStatement("insert into e values(?, ?)")) {
            insert.setInt(1, id);
            insert.setBytes(2, content(id));
            insert.execute();
        }
        connection.commit();
    }

    private static class Disk {
        private byte[] durable;
        private byte[] written;
        private volatile Runnable changing;

        private Disk(byte[] content) {
            durable = content;
            written = content.clone();
        }

        private void changes() {
            if (changing != null) {
                changing.run();
            }
        }

        private synchronized byte[] afterPowerLoss(Random random, int kind) {
            var chance = new double[] { 0.0, 1.0, 0.9, 0.5 }[kind % 4];
            var found = new byte[0];
            for (int start = 0; start < Math.max(durable.length, written.length); start += PAGE) {
                var from = random.nextDouble() < chance ? written : durable;
                int end = Math.min(start + PAGE, from.length);
                if (end > start) {
                    found = Arrays.copyOf(found, Math.max(found.length, end));
                    System.arraycopy(from, start, found, start, end - start);
                }
            }
            return found;
        }
    }

    /** The database file is in memory, other files are where they are */
    public static class Lossy extends FilePathWrapper {
        @Override
        public String getScheme() {
            return "lossy";
        }

        @Override
        public boolean canWrite() {
            return true;
        }

        @Override
        public FileChannel open(String mode) throws IOException {
            return name.endsWith(".mv.db") ? new LossyFile(disk) : super.open(mode);
        }
    }

    private static class LossyFile extends FileBaseDefault {
        private final Disk disk;

        private LossyFile(Disk disk) {
            this.disk = disk;
        }

        @Override
        public void force(boolean metaData) {
            synchronized (disk) {
                disk.changes();
                disk.durable = disk.written.clone();
            }
        }

        @Override
        public int read(ByteBuffer dst, long position) {
            synchronized (disk) {
                if (position >= disk.written.length) {
                    return -1;
                }
                int length = Math.min(dst.remaining(), disk.written.length - (int) position);
                dst.put(disk.written, (int) position, length);
                return length;
            }
        }

        @Override
        public long size() {
            synchronized (disk) {
                return disk.written.length;
            }
        }

        @Override
        public FileLock tryLock(long position, long size, boolean shared) {
            return new FileLock(this, position, size, shared) {
                @Override
                public boolean isValid() {
                    return true;
                }

                @Override
                public void release() {
                }
            };
        }

        @Override
        public int write(ByteBuffer src, long position) {
            synchronized (disk) {
                int length = src.remaining();
                disk.written = Arrays.copyOf(disk.written, Math.max(disk.written.length, (int) position + length));
                src.get(disk.written, (int) position, length);
                disk.changes();
                return length;
            }
        }

        @Override
        protected void implTruncate(long size) {
            synchronized (disk) {
                disk.written = Arrays.copyOf(disk.written, (int) size);
            }
        }
    }
}
