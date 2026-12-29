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
import org.h2.mvstore.RandomAccessStore;
import org.h2.store.fs.FileBaseDefault;
import org.h2.store.fs.FilePath;
import org.h2.store.fs.FilePathWrapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class ShortMovesTest {
    private static final long       ALL     = 38 * 1024 * 1024; // what H2 asks for
    private static final AtomicLong WRITTEN = new AtomicLong();

    @TempDir
    private Path directory;

    /** The lock of the store is held for each move, and nothing can be committed */
    @Test
    public void movesLittleAtATimeAndClosesTheGaps() throws Exception {
        FilePath.register(new Counted());
        // the background thread is to free what is not in use, and not to move anything
        var builder = new MVStore.Builder().autoCompactFillRate(0);
        try (var store = ShortMoves.open(builder, "counted:" + directory.resolve("short"), false)) {
            withGaps(store);
            var file = (RandomAccessStore) store.getFileStore();
            var before = file.getFillRate();
            assertTrue(before < 80, "no gaps: " + before);
            int rounds = 0;
            for (; file.getFillRate() < 90 && rounds < 1000; rounds++) {
                WRITTEN.set(0);
                file.compactMoveChunks(101, ALL, store);
                // Those moved, and what is in their way
                assertTrue(WRITTEN.get() < 8 * ShortMoves.MOST, "written: " + WRITTEN.get());
            }
            assertTrue(rounds > 1, "all at once");
            assertTrue(file.getFillRate() >= 90, "gaps left: " + file.getFillRate());
            check(store);
        }
        try (var store = ShortMoves.open(new MVStore.Builder(), "counted:" + directory.resolve("short"), false)) {
            check(store);
        }
    }

    @Test
    public void takesTheSettingsOfTheBuilder() {
        var name = directory.resolve("settings").toString();
        try (var store = ShortMoves.open(new MVStore.Builder().cacheSize(3), name, false)) {
            assertEquals(3, store.getCacheSize());
            store.openMap("values").put(1, "one");
        }
        try (var store = ShortMoves.open(new MVStore.Builder().readOnly(), name, true)) {
            assertTrue(store.isReadOnly());
            assertEquals("one", store.openMap("values").get(1));
        }
    }

    /** As with any other store of H2 */
    @Test
    public void onlyOneCanOpenTheFile() {
        var name = directory.resolve("locked").toString();
        try (var store = ShortMoves.open(new MVStore.Builder(), name, false)) {
            store.openMap("values").put(1, "one");
            store.commit();
            assertThrows(MVStoreException.class, () -> ShortMoves.open(new MVStore.Builder(), name, false));
        }
        ShortMoves.open(new MVStore.Builder(), name, false).close();
    }

    /** Of many chunks every other one is given up */
    private static void withGaps(MVStore store) throws InterruptedException {
        store.setAutoCommitDelay(10);
        store.setRetentionTime(0);
        for (int i = 0; i < 400; i++) {
            store.<Integer, byte[]>openMap("map " + i % 2).put(i, new byte[8_000]);
            store.commit();
        }
        store.removeMap("map 1");
        for (int i = 0; i < 1000 && store.getFileStore().getFillRate() >= 80; i++) {
            store.openMap("versions").put(i, i);
            store.commit();
            Thread.sleep(10);
        }
        store.setAutoCommitDelay(0); // ends the thread
    }

    private static void check(MVStore store) {
        var map = store.<Integer, byte[]>openMap("map 0");
        assertEquals(200, map.size());
        map.keyIterator(0).forEachRemaining(key -> assertEquals(8_000, map.get(key).length));
    }

    public static class Counted extends FilePathWrapper {
        @Override
        public String getScheme() {
            return "counted";
        }

        @Override
        public FileChannel open(String mode) throws IOException {
            var file = unwrap().open(mode);
            return new FileBaseDefault() {
                @Override
                public void force(boolean metaData) throws IOException {
                    file.force(metaData);
                }

                @Override
                public int read(ByteBuffer dst, long position) throws IOException {
                    return file.read(dst, position);
                }

                @Override
                public long size() throws IOException {
                    return file.size();
                }

                @Override
                public FileLock tryLock(long position, long size, boolean shared) throws IOException {
                    return file.tryLock(position, size, shared);
                }

                @Override
                public int write(ByteBuffer src, long position) throws IOException {
                    WRITTEN.addAndGet(src.remaining());
                    return file.write(src, position);
                }

                @Override
                protected void implCloseChannel() throws IOException {
                    file.close();
                }

                @Override
                protected void implTruncate(long size) throws IOException {
                    file.truncate(size);
                }
            };
        }
    }
}
