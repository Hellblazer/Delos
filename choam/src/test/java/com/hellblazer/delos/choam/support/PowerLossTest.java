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
import com.hellblazer.delos.cryptography.Digest;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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

    /**
     * The old blocks are removed in steps, while others commit, and so in the middle of a step too. Whatever is left then,
     * the blocks that are to stay are there, each block has its hash and its certifications, and the next removal finds the
     * rest.
     */
    @Test
    public void whatIsLeftOfOldBlocksIsWholeAndRemovedTheNextTime() throws Exception {
        // checkpoints at 2, 350 and 700, each after the block of its view, and the genesis
        final var kept = Set.of(0, 1, 2, 349, 350, 699);
        final var old = IntStream.range(0, 700).boxed().filter(height -> !kept.contains(height)).toList();
        int halfway = 0;
        int withoutBlock = 0;
        for (int run = 0; run < 4; run++) {
            var random = new Random(run);
            disk = new Disk();
            var file = open(Files.createTempDirectory(directory, "run").resolve("blocks"));
            var store = new MVBlockStore(DigestAlgorithm.DEFAULT, file);
            store.putAll(IntStream.rangeClosed(0, 720).mapToObj(this::old).toList());
            store.sync();

            var left = new ArrayList<byte[]>();
            disk.forced = () -> {
                for (int kind = 0; kind < 4; kind++) {
                    left.add(disk.afterPowerLoss(random, kind));
                }
            };
            var removing = new AtomicBoolean(true);
            var stores = run % 2 == 1;
            var others = Thread.ofPlatform().start(() -> {
                for (int height = 721; removing.get(); height++) {
                    if (stores) {
                        store.put(old(height));
                    } else {
                        file.commit();
                    }
                }
            });
            try {
                remove(store);
            } finally {
                removing.set(false);
                others.join();
                disk.forced = null;
            }
            assertEquals(kept, heights(file, "HASHES"));
            file.closeImmediately();

            for (var image : left) {
                var path = Files.write(directory.resolve("left"), image);
                try (var found = new MVStore.Builder().fileName(path.toString()).open()) {
                    var blocks = new MVBlockStore(DigestAlgorithm.DEFAULT, found);
                    var there = heights(found, "BLOCKS");
                    assertTrue(there.containsAll(kept), () -> "has: " + there);
                    int gone = 700 - there.size();
                    assertTrue(old.subList(0, gone).stream().noneMatch(there::contains), "not the lowest are gone");
                    for (int height : IntStream.rangeClosed(0, 720).filter(h -> h >= 700 || there.contains(h)).toArray()) {
                        var block = blocks.getCertifiedBlock(ULong.valueOf(height));
                        assertEquals(1, block.getCertificationsCount(), "certifications of: " + height);
                        assertEquals(old(height).hash, blocks.hash(ULong.valueOf(height)), "hash of: " + height);
                    }
                    halfway += gone > 0 && gone < old.size() ? 1 : 0;
                    withoutBlock += heights(found, "HASHES").size() > there.size() ? 1 : 0;

                    remove(blocks);
                    for (var map : List.of("BLOCKS", "HASHES", "CERTIFICATIONS")) {
                        assertEquals(kept, heights(found, map), map);
                    }
                    // not those of new blocks: a cut in the middle of storing one leaves a part, and not the block
                    assertEquals(kept, found.<Digest, ULong>openMap("HASH_TO_HEIGHT")
                                            .values()
                                            .stream()
                                            .map(ULong::intValue)
                                            .filter(height -> height < 700)
                                            .collect(Collectors.toSet()));
                }
                Files.delete(path);
            }
        }
        assertTrue(halfway > 0 && withoutBlock > 0, "halfway: %s without: %s".formatted(halfway, withoutBlock));
    }

    /** What a member does with the checkpoint after that at 700 */
    private void remove(MVBlockStore store) {
        var manager = mock(CheckpointManagerImpl.class);
        when(manager.holds(any())).thenReturn(true);
        new OldBlocks(store, manager, Runnable::run, () -> true, DigestAlgorithm.DEFAULT.getOrigin()).collectBelow(old(700));
    }

    private Set<Integer> heights(MVStore file, String map) {
        return file.<ULong, Object>openMap(map)
                   .keySet()
                   .stream()
                   .map(ULong::intValue)
                   .filter(height -> height < 700)
                   .collect(Collectors.toSet());
    }

    private HashedCertifiedBlock old(int height) {
        var header = Header.newBuilder()
                           .setHeight(height)
                           .setLastCheckpoint(height > 700 ? 700 : height > 350 ? 350 : height > 2 ? 2 : 0)
                           .setLastReconfig(height > 699 ? 699 : height > 349 ? 349 : height > 1 ? 1 : 0);
        var block = Block.newBuilder().setHeader(header);
        switch (height) {
        case 0 -> block.setGenesis(Genesis.getDefaultInstance());
        case 1, 349, 699 -> block.setReconfigure(Reconfigure.getDefaultInstance());
        case 2, 350, 700 -> block.setCheckpoint(Checkpoint.getDefaultInstance());
        default -> block.setExecutions(Executions.getDefaultInstance());
        }
        var id = DigestAlgorithm.DEFAULT.digest("a member").toDigeste();
        return new HashedCertifiedBlock(DigestAlgorithm.DEFAULT,
                                        CertifiedBlock.newBuilder()
                                                      .setBlock(block)
                                                      .addCertifications(Certification.newBuilder().setId(id))
                                                      .build());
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
        private volatile Runnable       forced; // called before each sync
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
            if (forced != null) {
                forced.run();
            }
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
