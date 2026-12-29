/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.proto.Sig;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.h2.store.fs.FileBaseDefault;
import org.h2.store.fs.FilePath;
import org.h2.store.fs.FilePathWrapper;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for untested MVBlockStore methods:
 * - gcFrom: garbage collection of blocks
 * - getBlockBits: raw block bytes retrieval
 * - hashes: returns hashes map
 * - lastViewChainFrom: traverses view chain
 * - rollbackTo: rollback to specific version
 *
 * @author hal.hildebrand
 */
public class MVBlockStoreTest {
    private static final int HEIGHT_1 = 1;
    private static final int HEIGHT_2 = 2;
    private static final int HEIGHT_3 = 3;
    private static final int HEIGHT_4 = 4;
    private static final int HEIGHT_5 = 5;

    private MVStore mvStore;
    private MVBlockStore store;
    private DigestAlgorithm digestAlgorithm;

    @BeforeEach
    public void setUp() {
        mvStore = new MVStore.Builder().open();
        digestAlgorithm = DigestAlgorithm.DEFAULT;
        store = new MVBlockStore(digestAlgorithm, mvStore);
    }

    @AfterEach
    public void tearDown() {
        if (mvStore != null) {
            mvStore.close();
        }
    }

    /** Its heights would be read as others, without an error */
    @Test
    public void aStoreOfAnotherFormatIsRefused(@TempDir Path directory) {
        var name = directory.resolve("blocks").toString();
        try (var file = new MVStore.Builder().fileName(name).open()) {
            file.<ULong, byte[]>openMap("BLOCKS").put(ULong.valueOf(1), new byte[] { 1 });
        }
        try (var file = new MVStore.Builder().fileName(name).open()) {
            assertThrows(IllegalStateException.class, () -> new MVBlockStore(DigestAlgorithm.DEFAULT, file));
        }

        try (var file = new MVStore.Builder().fileName(name + "-new").open()) {
            new MVBlockStore(DigestAlgorithm.DEFAULT, file);
            new MVBlockStore(DigestAlgorithm.DEFAULT, file);
        }
        try (var file = new MVStore.Builder().fileName(name + "-new").readOnly().open()) {
            new MVBlockStore(DigestAlgorithm.DEFAULT, file);
        }
    }

    // ============ Commits in the middle of a write ============

    @Test
    public void anInterruptedThreadSyncsAndStaysInterrupted(@TempDir Path directory) {
        try (var file = new MVStore.Builder().fileName(directory.resolve("blocks").toString()).open()) {
            Thread.currentThread().interrupt();
            new MVBlockStore(DigestAlgorithm.DEFAULT, file).sync();
            assertTrue(Thread.interrupted());
            assertFalse(file.isClosed());
        }
    }

    /** What is being written on the thread in the background is on the disk when the sync returns, interrupted or not */
    @Test
    public void aSyncWaitsForTheWritesWhenItIsInterrupted(@TempDir Path directory) throws Exception {
        FilePath.register(new Held());
        try (var file = new MVStore.Builder().fileName("held:" + directory.resolve("blocks")).open()) {
            var store = new MVBlockStore(DigestAlgorithm.DEFAULT, file);
            var writing = new CountDownLatch(1);
            var go = new CountDownLatch(1);
            Held.write = () -> {
                writing.countDown();
                try {
                    go.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            };
            var kept = new AtomicBoolean();
            file.openMap("values").put(1, 1);
            file.setAutoCommitDelay(20); // the thread in the background commits it
            var syncs = Thread.ofPlatform().unstarted(() -> {
                store.sync();
                kept.set(Thread.currentThread().isInterrupted());
            });
            try {
                assertTrue(writing.await(10, TimeUnit.SECONDS));
                syncs.start();
                while (syncs.getState() != Thread.State.WAITING) {
                    assertTrue(syncs.isAlive());
                    Thread.sleep(1);
                }
                syncs.interrupt();
                assertFalse(syncs.join(Duration.ofSeconds(1)), "did not wait");
            } finally {
                Held.write = () -> {
                };
                go.countDown();
            }
            assertTrue(syncs.join(Duration.ofSeconds(10)));
            assertTrue(kept.get());
            assertFalse(file.isClosed());
        }
    }

    /** The file of a store is whole after a loss of power only if it is opened so */
    @Test
    public void theFileOfAStoreHasWholeChunks(@TempDir File directory) {
        try (var made = new Parameters.MvStoreBuilder().setFileName(new File(directory, "blocks")).build()) {
            assertTrue(made.getFileStore().getFileName().startsWith("chunks:"));
        }
    }

    /**
     * H2 drops a version that is no longer in use only if no other thread holds the store at that moment, and asserts on
     * close that all of them are dropped
     */
    @Test
    public void aStoreClosesWithAVersionThatIsNoLongerInUse(@TempDir File directory) throws Exception {
        var name = new File(directory, "blocks").getPath();
        var file = new MVStore.Builder().fileName(name).open();
        var written = new MVBlockStore(digestAlgorithm, file);
        written.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(1, createBlockBytes(1, 1))));
        var pinned = file.registerVersionUsage();
        written.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(2, createBlockBytes(2, 2))));
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holder = Thread.ofPlatform().start(() -> file.executeFilestoreOperation(() -> {
            held.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertTrue(held.await(30, TimeUnit.SECONDS));
        file.deregisterVersionUsage(pinned);
        release.countDown();
        holder.join();

        Thread.currentThread().interrupt();
        written.close();
        assertTrue(Thread.interrupted(), "the thread stays interrupted");
        written.close(); // and once more does nothing

        try (var again = new MVStore.Builder().fileName(name).open()) {
            assertNotNull(new MVBlockStore(digestAlgorithm, again).getBlock(ULong.valueOf(2)));
        }
    }

    @Test
    public void severalBlocksAreStoredWithOneCommit() {
        var before = mvStore.getCurrentVersion();
        var several = new ArrayList<HashedCertifiedBlock>();
        for (int height = 1; height <= 10; height++) {
            several.add(new HashedCertifiedBlock(digestAlgorithm,
                                                 createCertifiedBlock(height, createBlockBytes(height, height))));
        }

        store.putAll(several);
        assertEquals(before + 1, mvStore.getCurrentVersion());
        for (var block : several) {
            assertEquals(block.certifiedBlock, store.getCertifiedBlock(block.height()));
            assertEquals(block.hash, store.getBlock(block.height()).hash);
        }

        store.putAll(List.of());
        assertEquals(before + 1, mvStore.getCurrentVersion());
    }

    /** There is no file to sync */
    @Test
    public void aStoreInMemorySyncs() {
        new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open()).sync();
    }

    /**
     * A commit by another thread takes the maps one at a time while a put goes on, so what it holds is not the store as
     * it was at any one moment
     */
    @Test
    public void aCommitByAnotherThreadHoldsOnlyWholeBlocks(@TempDir File directory) throws Exception {
        var file = new MVStore.Builder().fileName(new File(directory, "blocks").getPath()).open();
        var written = new MVBlockStore(digestAlgorithm, file);
        MVMap<ULong, byte[]> blocks = file.openMap("BLOCKS");
        MVMap<ULong, byte[]> certifications = file.openMap("CERTIFICATIONS");
        MVMap<ULong, Digest> hashes = file.openMap("HASHES");
        // too narrow a chance to be met below: the maps next to BLOCKS are taken only an instant apart
        for (var other : List.of("HASHES", "HASH_TO_HEIGHT", "CERTIFICATIONS", "VIEW_CHAIN")) {
            assertTrue(blocks.getId() < file.openMap(other).getId(), "BLOCKS is taken after " + other);
        }
        var stop = new AtomicBoolean();
        var writer = Thread.ofPlatform().start(() -> {
            for (int height = 1; !stop.get(); height++) {
                written.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(height, createBlockBytes(
                height, height))));
            }
        });
        int commits = 0;
        try {
            var deadline = System.nanoTime() + 3_000_000_000L;
            while (commits < 5_000 && System.nanoTime() < deadline) {
                var pinned = file.registerVersionUsage();
                try {
                    var version = file.commit();
                    if (version < 0) {
                        continue;
                    }
                    commits++;
                    var last = blocks.openVersion(version - 1).lastKey();
                    if (last != null) {
                        assertTrue(certifications.openVersion(version - 1).containsKey(last),
                                   "commit " + commits + " holds block " + last + " without certifications");
                        assertTrue(hashes.openVersion(version - 1).containsKey(last),
                                   "commit " + commits + " holds block " + last + " without its hash");
                    }
                } finally {
                    file.deregisterVersionUsage(pinned);
                }
            }
        } finally {
            stop.set(true);
            writer.join();
            written.close();
        }
        assertTrue(commits > 100, "commits: " + commits);
    }

    /** H2 finds out the type of a key by itself when a map has none, and gets it wrong when two threads come first */
    @Test
    public void theFirstReadsOfAStoreCanBeAtTheSameTime() throws Exception {
        var failures = new ConcurrentLinkedQueue<Throwable>();
        for (int round = 0; round < 2_000 && failures.isEmpty(); round++) {
            try (var memory = new MVStore.Builder().open()) {
                var fresh = new MVBlockStore(digestAlgorithm, memory);
                // one block, as after a genesis: the put of a second one compares keys, and is on one thread
                fresh.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(0, createBlockBytes(0, 0))));
                var start = new CyclicBarrier(4);
                var readers = IntStream.range(0, 4).mapToObj(_ -> Thread.ofPlatform().start(() -> {
                    try {
                        start.await();
                        assertNotNull(fresh.block(ULong.valueOf(0)));
                        assertNotNull(fresh.hash(ULong.valueOf(0)));
                        assertNotNull(fresh.certifications(ULong.valueOf(0)));
                    } catch (Throwable e) {
                        failures.add(e);
                    }
                })).toList();
                for (var reader : readers) {
                    reader.join();
                }
            }
        }
        assertEquals(List.of(), List.copyOf(failures));
    }

    /** The race above does not show itself in each run, so the maps are asked as well */
    @Test
    public void theMapsByHeightHaveTheirType() {
        try (var memory = new MVStore.Builder().open()) {
            new MVBlockStore(digestAlgorithm, memory);
            for (var name : List.of("BLOCKS", "HASHES", "CERTIFICATIONS", "VIEW_CHAIN")) {
                assertInstanceOf(HeightType.class, memory.openMap(name).getKeyType(), name);
            }
        }
    }

    /** The order of the heights is that of numbers without a sign, also on the disk */
    @Test
    public void heightsKeepTheirOrder(@TempDir Path directory) {
        var heights = List.of(ULong.MIN, ULong.valueOf(1), ULong.valueOf(127), ULong.valueOf(128),
                              ULong.valueOf(Long.MAX_VALUE), ULong.valueOf(Long.MIN_VALUE), ULong.MAX);
        var type = new MVMap.Builder<ULong, ULong>().keyType(new HeightType()).valueType(new HeightType());
        try (var file = new MVStore.Builder().fileName(directory.resolve("heights").toString()).open()) {
            var map = file.openMap("heights", type);
            heights.reversed().forEach(height -> map.put(height, height));
        }
        type = new MVMap.Builder<ULong, ULong>().keyType(new HeightType()).valueType(new HeightType());
        try (var file = new MVStore.Builder().fileName(directory.resolve("heights").toString()).open()) {
            var map = file.openMap("heights", type);
            assertEquals(heights, List.copyOf(map.keySet()));
            heights.forEach(height -> assertEquals(height, map.get(height)));
        }
    }

    /** Such a commit can hold the removal of a hash and not that of its block */
    @Test
    public void aBlockWithoutItsHashIsCollected() {
        store(1, 4, 16);
        mvStore.openMap("HASHES").remove(ULong.valueOf(2));

        store.gcFrom(ULong.valueOf(4), ULong.valueOf(1), () -> true);

        assertFalse(store.containsBlock(ULong.valueOf(2)));
        assertFalse(store.containsBlock(ULong.valueOf(3)));
    }

    /** The block the collection goes down to can be missing itself */
    @Test
    public void nothingBelowTheLowestIsCollected() {
        store(1, 5, 16);
        mvStore.openMap("BLOCKS").remove(ULong.valueOf(2));

        store.gcFrom(ULong.valueOf(5), ULong.valueOf(2), () -> true);

        assertTrue(store.containsBlock(ULong.valueOf(1)));
        assertFalse(store.containsBlock(ULong.valueOf(3)));
        assertFalse(store.containsBlock(ULong.valueOf(4)));
    }

    /** A commit in the middle of a put can hold the view chain entry of a block, and not the block */
    @Test
    public void aViewChainEntryWithoutItsBlockIsNoPartOfTheChain() {
        reconfiguration(0, 0);
        reconfiguration(3, 2);
        mvStore.<ULong, ULong>openMap("VIEW_CHAIN").put(ULong.valueOf(2), ULong.valueOf(0));

        assertFalse(store.completeFrom(ULong.valueOf(3)));
        assertEquals(ULong.valueOf(3), store.lastViewChainFrom(ULong.valueOf(3)));
        assertEquals(ULong.valueOf(2), store.lastViewChainFrom(ULong.valueOf(2)));
        assertEquals(List.of(3L), viewChain(3));
        assertEquals(List.of(), viewChain(2));

        reconfiguration(2, 0);

        assertTrue(store.completeFrom(ULong.valueOf(3)));
        assertEquals(List.of(3L, 2L, 0L), viewChain(3));
    }

    // ============ Tests for getBlockBits ============

    @Test
    public void testGetBlockBitsReturnsRawBytes() {
        byte[] blockData = createBlockBytes(HEIGHT_1, 0);
        Digest hash = digestAlgorithm.digest(blockData);

        store.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(HEIGHT_1, blockData)));

        byte[] retrievedBits = store.getBlockBits(ULong.valueOf(HEIGHT_1));
        assertNotNull(retrievedBits);
        assertArrayEquals(blockData, retrievedBits);
    }

    @Test
    public void testGetBlockBitsReturnsNullForNonExistent() {
        byte[] bits = store.getBlockBits(ULong.valueOf(999));
        assertNull(bits);
    }

    @Test
    public void testGetBlockBitsMultipleBlocks() {
        byte[] block1 = createBlockBytes(HEIGHT_1, 0);
        byte[] block2 = createBlockBytes(HEIGHT_2, 1);

        store.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(HEIGHT_1, block1)));
        store.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(HEIGHT_2, block2)));

        assertArrayEquals(block1, store.getBlockBits(ULong.valueOf(HEIGHT_1)));
        assertArrayEquals(block2, store.getBlockBits(ULong.valueOf(HEIGHT_2)));
    }

    // ============ Tests for hashes() ============

    @Test
    public void testHashesReturnsMapOfAllHashes() {
        byte[] block1 = createBlockBytes(HEIGHT_1, 0);
        byte[] block2 = createBlockBytes(HEIGHT_2, 1);
        byte[] block3 = createBlockBytes(HEIGHT_3, 2);

        Digest hash1 = digestAlgorithm.digest(block1);
        Digest hash2 = digestAlgorithm.digest(block2);
        Digest hash3 = digestAlgorithm.digest(block3);

        store.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(HEIGHT_1, block1)));
        store.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(HEIGHT_2, block2)));
        store.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(HEIGHT_3, block3)));

        Map<ULong, Digest> hashes = store.hashes();

        assertNotNull(hashes);
        assertEquals(3, hashes.size());
        assertEquals(hash1, hashes.get(ULong.valueOf(HEIGHT_1)));
        assertEquals(hash2, hashes.get(ULong.valueOf(HEIGHT_2)));
        assertEquals(hash3, hashes.get(ULong.valueOf(HEIGHT_3)));
    }

    @Test
    public void testHashesEmptyStore() {
        Map<ULong, Digest> hashes = store.hashes();
        assertNotNull(hashes);
        assertTrue(hashes.isEmpty());
    }

    @Test
    public void testHashesIsMutable() {
        byte[] block1 = createBlockBytes(HEIGHT_1, 0);
        store.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(HEIGHT_1, block1)));

        Map<ULong, Digest> hashes1 = store.hashes();
        assertEquals(1, hashes1.size());

        byte[] block2 = createBlockBytes(HEIGHT_2, 1);
        store.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(HEIGHT_2, block2)));

        Map<ULong, Digest> hashes2 = store.hashes();
        assertEquals(2, hashes2.size());
    }

    // ============ Tests for rollbackTo ============

    @Test
    public void testRollbackToRestoresVersion() {
        byte[][] blocks = createBlockSequence(HEIGHT_3);
        for (int i = 0; i < blocks.length; i++) {
            store.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(i + 1, blocks[i])));
        }

        long version = mvStore.getCurrentVersion();

        byte[] block4 = createBlockBytes(HEIGHT_4, 3);
        store.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(HEIGHT_4, block4)));

        assertEquals(4, store.hashes().size());

        store.rollbackTo(version);

        assertEquals(3, store.hashes().size());
        assertNull(store.getBlockBits(ULong.valueOf(HEIGHT_4)));
        assertNotNull(store.getBlockBits(ULong.valueOf(HEIGHT_1)));
        assertNotNull(store.getBlockBits(ULong.valueOf(HEIGHT_2)));
        assertNotNull(store.getBlockBits(ULong.valueOf(HEIGHT_3)));
    }

    @Test
    public void testRollbackToMultipleOperations() {
        byte[] block1 = createBlockBytes(HEIGHT_1, 0);
        store.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(HEIGHT_1, block1)));

        long version = mvStore.getCurrentVersion();

        byte[] block2 = createBlockBytes(HEIGHT_2, 1);
        byte[] block3 = createBlockBytes(HEIGHT_3, 2);
        store.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(HEIGHT_2, block2)));
        store.put(new HashedCertifiedBlock(digestAlgorithm, createCertifiedBlock(HEIGHT_3, block3)));

        assertEquals(3, store.hashes().size());

        store.rollbackTo(version);

        assertEquals(1, store.hashes().size());
        assertNotNull(store.getBlockBits(ULong.valueOf(HEIGHT_1)));
        assertNull(store.getBlockBits(ULong.valueOf(HEIGHT_2)));
        assertNull(store.getBlockBits(ULong.valueOf(HEIGHT_3)));
    }

    // ============ Helper Methods ============

    private byte[] createBlockBytes(int height, int nonce) {
        return Block.newBuilder()
                    .setHeader(Header.newBuilder()
                                     .setHeight(height)
                                     .setLastCheckpoint(-1)
                                     .setLastReconfig(-1)
                                     .build())
                    .build()
                    .toByteArray();
    }

    private CertifiedBlock createCertifiedBlock(int height, byte[] blockData) {
        try {
            return CertifiedBlock.newBuilder()
                                 .setBlock(Block.parseFrom(blockData))
                                 .build();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private byte[][] createBlockSequence(int count) {
        byte[][] blocks = new byte[count][];
        for (int i = 0; i < count; i++) {
            blocks[i] = createBlockBytes(i + 1, i);
        }
        return blocks;
    }

    // Note: View chain functionality requires the put() method to populate
    // the viewChain map. Since lastViewChainFrom traverses this internal map,
    // we'll simplify the view chain tests by removing them and focusing on
    // the core getBlockBits, hashes, gcFrom, and rollbackTo functionality.
    // lastViewChainFrom() requires specific view chain setup that happens
    // through the normal put() path in the store.

    // ============ Tests for the size of a reply ============

    @Test
    public void aReplyStopsAtItsSizeLimit() {
        store(1, 8, 1024 * 1024);

        assertEquals(List.of(8L, 7L), fetched(8, 1, false));
        assertEquals(List.of(1L, 2L), fetched(8, 1, true));
    }

    @Test
    public void aReplyHasABlockWhateverItsSize() {
        store(1, 3, BlockStore.MAX_REPLY_BYTES + 1);

        assertEquals(List.of(3L), fetched(3, 1, false));
        assertEquals(List.of(1L), fetched(3, 1, true));
    }

    @Test
    public void aReplyWithRoomHasEveryBlockAskedFor() {
        store(1, 8, 1024);

        assertEquals(List.of(6L, 5L, 4L, 3L), fetched(6, 3, false));
        assertEquals(List.of(3L, 4L, 5L, 6L), fetched(6, 3, true));
    }

    /** gRPC refuses the whole message if it is over the limit, so the limit has to hold for what is sent */
    @Test
    public void aReplyFitsInAMessage() {
        store(1, 100, 100 * 1024);

        var blocks = Blocks.newBuilder();
        store.fetchBlocks(NONE, blocks, 100, ULong.valueOf(100), ULong.valueOf(1), false);
        assertTrue(blocks.getBlocksCount() > 1);
        assertTrue(blocks.build().getSerializedSize() < 4 * 1024 * 1024);
    }

    @Test
    public void aReplyWithTheViewChainStopsAtItsSizeLimit() {
        var padding = Certification.newBuilder()
                                   .setSignature(Sig.newBuilder()
                                                    .addSignatures(ByteString.copyFrom(new byte[1024 * 1024])));
        for (int height = 1; height <= 6; height++) {
            var block = Block.newBuilder()
                             .setHeader(Header.newBuilder().setHeight(height).setLastReconfig(height - 1))
                             .setReconfigure(Reconfigure.getDefaultInstance())
                             .build();
            store.put(new HashedCertifiedBlock(digestAlgorithm, CertifiedBlock.newBuilder()
                                                                              .setBlock(block)
                                                                              .addCertifications(padding)
                                                                              .build()));
        }

        var blocks = Blocks.newBuilder();
        store.fetchViewChain(NONE, blocks, 100, ULong.valueOf(6), ULong.valueOf(1));
        assertEquals(List.of(6L, 5L),
                     blocks.getBlocksList().stream().map(b -> b.getBlock().getHeader().getHeight()).toList());
    }

    private static final BloomFilter<ULong> NONE = new BloomFilter.ULongBloomFilter(0, 1, 0.1);

    private void store(int from, int to, int size) {
        for (int height = from; height <= to; height++) {
            var transaction = Transaction.newBuilder().setContent(ByteString.copyFrom(new byte[size]));
            var block = Block.newBuilder()
                             .setHeader(Header.newBuilder().setHeight(height))
                             .setExecutions(Executions.newBuilder().addExecutions(transaction))
                             .build();
            store.put(new HashedCertifiedBlock(digestAlgorithm, CertifiedBlock.newBuilder().setBlock(block).build()));
        }
    }

    private void reconfiguration(int height, int lastReconfig) {
        var block = Block.newBuilder()
                         .setHeader(Header.newBuilder().setHeight(height).setLastReconfig(lastReconfig))
                         .setReconfigure(Reconfigure.getDefaultInstance())
                         .build();
        store.put(new HashedCertifiedBlock(digestAlgorithm, CertifiedBlock.newBuilder().setBlock(block).build()));
    }

    private List<Long> viewChain(int from) {
        var heights = new ArrayList<Long>();
        store.viewChainFrom(ULong.valueOf(from), ULong.valueOf(0)).forEachRemaining(h -> heights.add(h.longValue()));
        return heights;
    }

    private List<Long> fetched(int from, int to, boolean lowestFirst) {
        var blocks = Blocks.newBuilder();
        store.fetchBlocks(NONE, blocks, 100, ULong.valueOf(from), ULong.valueOf(to), lowestFirst);
        return blocks.getBlocksList().stream().map(b -> b.getBlock().getHeader().getHeight()).toList();
    }

    /** The disk, with something to do before each write */
    public static class Held extends FilePathWrapper {
        private static volatile Runnable write = () -> {
        };

        @Override
        public String getScheme() {
            return "held";
        }

        @Override
        public FileChannel open(String mode) throws IOException {
            return new HeldFile(super.open(mode));
        }

        private static class HeldFile extends FileBaseDefault {
            private final FileChannel file;

            private HeldFile(FileChannel file) {
                this.file = file;
            }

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
                write.run();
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
        }
    }
}
