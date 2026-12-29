/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.db.ShortMoves;
import com.hellblazer.delos.stereotomy.db.WholeChunks;
import org.h2.mvstore.MVStore;
import org.h2.store.fs.FileBaseDefault;
import org.h2.store.fs.FilePath;
import org.h2.store.fs.FilePathWrapper;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The power fails: of what was written to the file since it was last synced, any part may be on the disk or not.
 *
 * @author hal.hildebrand
 */
public class PowerLossTest {
    private static final int     PAGE = 4096;
    private static volatile Disk disk;

    @TempDir
    private Path directory;

    @AfterEach
    public void after() {
        disk = null;
    }

    @BeforeEach
    public void before() {
        WholeChunks.name(directory.toFile());
        FilePath.register(new Lossy());
        disk = new Disk();
    }

    /** A commit has nothing to do when the thread in the background has just taken what it is for, but not written it */
    @Test
    public void whatTheBackgroundTookIsSyncedToo() throws Exception {
        var file = open(directory.resolve("blocks"));
        var store = new MVBlockStore(DigestAlgorithm.DEFAULT, file);
        store.put(block(1, 0));
        store.sync();

        disk.held = new CountDownLatch(1);
        file.<String, Integer>openMap("other").put("key", 1);
        file.tryCommit();
        assertTrue(disk.writing.await(30, TimeUnit.SECONDS));
        assertEquals(-1, file.commit(), "the commit had something to do");
        var synced = Thread.ofPlatform().start(store::sync);
        synced.join(200); // it waits, or it is wrong
        disk.held.countDown();
        assertTrue(synced.join(Duration.ofSeconds(30)));

        try (var found = new MVStore.Builder().fileName(cut(new Random(0), 0).toString()).open()) {
            assertEquals(1, found.<String, Integer>openMap("other").get("key"));
        }
        file.closeImmediately();
    }

    @Test
    public void whatWasSyncedIsThereAndTheRestIsWholeOrGone() throws Exception {
        for (int run = 0; run < 8; run++) {
            var random = new Random(run);
            disk = new Disk();
            var stored = new HashMap<Integer, byte[]>();
            var path = Files.createTempDirectory(directory, "run").resolve("blocks");
            if (run % 2 == 1) { // goes on with a store that was closed
                var file = open(path);
                put(new MVBlockStore(DigestAlgorithm.DEFAULT, file), stored, random);
                file.close();
            }
            var file = open(path);
            var store = new MVBlockStore(DigestAlgorithm.DEFAULT, file);
            int synced = stored.size();
            int last = synced + 20 + random.nextInt(150);
            while (stored.size() < last) {
                put(store, stored, random);
                if (random.nextInt(30) == 0) {
                    store.sync();
                    synced = stored.size();
                }
                if (random.nextInt(20) == 0) {
                    Thread.sleep(random.nextInt(20)); // for the thread in the background
                }
            }
            for (int cut = 0; cut < 40; cut++) {
                var left = cut(random, cut);
                try (var found = new MVStore.Builder().fileName(left.toString()).open()) {
                    var blocks = new MVBlockStore(DigestAlgorithm.DEFAULT, found);
                    int height = 1;
                    for (var bits = blocks.getBlockBits(ULong.valueOf(1)); bits != null;
                         bits = blocks.getBlockBits(ULong.valueOf(++height))) {
                        assertArrayEquals(stored.get(height), bits, "run: " + run + " cut: " + cut + " block: " + height);
                    }
                    assertTrue(height > synced, "run: %s cut: %s blocks: %s synced: %s".formatted(run, cut, height - 1,
                                                                                                  synced));
                }
                Files.delete(left);
            }
            file.closeImmediately();
        }
    }

    private void put(MVBlockStore store, Map<Integer, byte[]> stored, Random random) {
        var block = block(stored.size() + 1, random.nextInt(20_000));
        stored.put(stored.size() + 1, block.block.toByteArray());
        store.put(block);
    }

    private HashedCertifiedBlock block(int height, int size) {
        var bytes = new byte[size];
        new Random(height).nextBytes(bytes);
        return new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder()
                                                                                .setBlock(Block.newBuilder()
                                                                                               .setHeader(
                                                                                               Header.newBuilder()
                                                                                                     .setHeight(height)
                                                                                                     .setLastCheckpoint(
                                                                                                     -1)
                                                                                                     .setLastReconfig(
                                                                                                     -1))
                                                                                               .setExecutions(
                                                                                               Executions.newBuilder()
                                                                                                         .addExecutions(
                                                                                                         Transaction.newBuilder()
                                                                                                                    .setContent(
                                                                                                                    ByteString.copyFrom(
                                                                                                                    bytes)))))
                                                                                .build());
    }

    private Path cut(Random random, int kind) throws IOException {
        var path = directory.resolve("cut-" + random.nextLong());
        return Files.write(path, disk.afterPowerLoss(random, kind));
    }

    private MVStore open(Path path) {
        return ShortMoves.open(new MVStore.Builder(), "chunks:lossy:" + path, false);
    }

    private static class Disk {
        private          byte[]         durable = {};
        private volatile CountDownLatch held;
        private final    CountDownLatch writing = new CountDownLatch(1); // one that is held
        private          byte[]         written = {};

        private synchronized byte[] afterPowerLoss(Random random, int kind) {
            var chance = switch (kind % 4) {
                case 0 -> 0.0;
                case 1 -> 1.0;
                case 2 -> 0.9;
                default -> 0.5;
            };
            int pages = (Math.max(durable.length, written.length) + PAGE - 1) / PAGE;
            var found = new byte[0];
            for (int page = 0; page < pages; page++) {
                var from = random.nextDouble() < chance ? written : durable;
                int start = page * PAGE;
                int end = Math.min(start + PAGE, from.length);
                if (end > start) {
                    found = Arrays.copyOf(found, Math.max(found.length, end));
                    System.arraycopy(from, start, found, start, end - start);
                }
            }
            return found;
        }

        private synchronized void force() {
            durable = written.clone();
        }

        private synchronized int read(ByteBuffer to, long position) {
            if (position >= written.length) {
                return -1;
            }
            int length = Math.min(to.remaining(), written.length - (int) position);
            to.put(written, (int) position, length);
            return length;
        }

        private int write(ByteBuffer from, long position) throws IOException {
            var wait = held;
            if (wait != null) {
                writing.countDown();
                try {
                    wait.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }
            synchronized (this) {
                int length = from.remaining();
                written = Arrays.copyOf(written, Math.max(written.length, (int) position + length));
                from.get(written, (int) position, length);
                return length;
            }
        }
    }

    public static class Lossy extends FilePathWrapper {
        @Override
        public String getScheme() {
            return "lossy";
        }

        @Override
        public FileChannel open(String mode) {
            return new LossyFile(disk);
        }
    }

    private static class LossyFile extends FileBaseDefault {
        private final Disk disk;

        private LossyFile(Disk disk) {
            this.disk = disk;
        }

        @Override
        public void force(boolean metaData) {
            disk.force();
        }

        @Override
        public int read(ByteBuffer dst, long position) {
            return disk.read(dst, position);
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
        public int write(ByteBuffer src, long position) throws IOException {
            return disk.write(src, position);
        }

        @Override
        protected void implTruncate(long size) {
            synchronized (disk) {
                disk.written = Arrays.copyOf(disk.written, (int) size);
            }
        }
    }
}
