/*
 * Copyright (c) 2020, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static com.hellblazer.delos.choam.support.HashedBlock.height;

/**
 * H2 MVStore-backed implementation of BlockStore interface.
 * Provides persistent block storage using H2's MVStore for CHOAM consensus operations.
 *
 * @author hal.hildebrand
 */
public class MVBlockStore implements BlockStore {

    private static final String BLOCKS              = "BLOCKS";
    private static final String CERTIFICATIONS      = "CERTIFICATIONS";
    private static final String CHECKPOINT_TEMPLATE = "CHECKPOINT-%s";
    private static final int    FORMAT              = 1; // the heights have a type of their own. Before, 0
    private static final int    GC_STEP             = 100; // blocks looked at for each commit
    private static final String HASH_TO_HEIGHT      = "HASH_TO_HEIGHT";
    private static final String HASHES              = "HASHES";
    private static final Logger log                 = LoggerFactory.getLogger(MVBlockStore.class);
    private static final String JOINING             = "JOINING";
    private static final String VIEW_CHAIN          = "VIEW_CHAIN";

    private final MVMap<ULong, byte[]>                   blocks;
    private final MVMap<ULong, byte[]>                   certifications;
    private final Map<ULong, MVMap<Integer, byte[]>>     checkpoints = new ConcurrentHashMap<>();
    private final DigestAlgorithm                        digestAlgorithm;
    private final MVMap<ULong, Digest>                   hashes;
    private final MVMap<Digest, ULong>                   hashToHeight;
    private final MVMap<Integer, Boolean>                joining;
    private final MVMap<ULong, ULong>                    viewChain;

    /**
     * Creates a new MVBlockStore backed by the specified H2 MVStore.
     *
     * @param digestAlgorithm the digest algorithm for block hashing
     * @param store the H2 MVStore backend
     * @throws IllegalStateException if the store has blocks in another format
     */
    public MVBlockStore(DigestAlgorithm digestAlgorithm, MVStore store) {
        this.digestAlgorithm = digestAlgorithm;
        // Read as if it were of this format, one of another gives wrong heights and no error
        if (store.hasMap(BLOCKS)) {
            if (store.getStoreVersion() != FORMAT) {
                throw new IllegalStateException(
                "The block store is of format: %s, this build reads: %s".formatted(
                store.getStoreVersion(), FORMAT));
            }
        } else if (!store.isReadOnly()) {
            store.setStoreVersion(FORMAT);
        }
        // Opened first, for the sake of a commit by another thread. Such a commit takes the maps one at a time, in the
        // order of their ids, while a put goes on. With BLOCKS taken before the maps that a put writes ahead of it, a
        // commit that holds a block has all of that block.
        // All with a type for the heights: without one two threads which are the first to read a map can fail
        blocks = store.openMap(BLOCKS, new MVMap.Builder<ULong, byte[]>().keyType(new HeightType()));
        hashes = store.openMap(HASHES, new MVMap.Builder<ULong, Digest>().keyType(new HeightType())
                                                                         .valueType(new DigestType()));
        hashToHeight = store.openMap(HASH_TO_HEIGHT, new MVMap.Builder<Digest, ULong>().keyType(new DigestType())
                                                                                       .valueType(new HeightType()));
        certifications = store.openMap(CERTIFICATIONS, new MVMap.Builder<ULong, byte[]>().keyType(new HeightType()));
        viewChain = store.openMap(VIEW_CHAIN, new MVMap.Builder<ULong, ULong>().keyType(new HeightType())
                                                                                .valueType(new HeightType()));
        joining = store.openMap(JOINING);
    }

    @Override
    public byte[] block(Digest hash) {
        ULong height = hashToHeight.get(hash);
        return height == null ? null : blocks.get(height);
    }

    @Override
    public byte[] block(ULong height) {
        return blocks.get(height);
    }

    @Override
    public Iterator<ULong> blocksFrom(ULong from, ULong to, int max) {
        return new Iterator<>() {
            ULong next;
            int   remaining = max;

            {
                next = from == null ? ULong.valueOf(0) : from;
                while (!blocks.containsKey(next) && remaining > 0 && next.compareTo(to) > 0) {
                    next = next.subtract(1);
                    remaining--;
                }
                if (next.compareTo(to) < 0 || !blocks.containsKey(next)) {
                    next = null;
                }
            }

            @Override
            public boolean hasNext() {
                return next != null;
            }

            @Override
            public ULong next() {
                if (next == null) {
                    throw new NoSuchElementException();
                }
                remaining--;
                ULong returned = next;

                if (next.equals(ULong.valueOf(0))) {
                    next = null;
                } else if (next.compareTo(to) >= 0 && remaining > 0) {
                    next = next.subtract(1);
                    while (!blocks.containsKey(next) && remaining > 0 && next.compareTo(to) >= 0) {
                        next = next.subtract(1);
                        remaining--;
                    }
                    if (next.compareTo(to) < 0 || !blocks.containsKey(next)) {
                        next = null;
                    }
                } else {
                    next = null;
                }
                return returned;
            }
        };
    }

    @Override
    public List<Certification> certifications(ULong height) {
        byte[] bs = certifications.get(height);
        if (bs == null) {
            return null;
        }
        try {
            return Certifications.parseFrom(bs).getCertsList();
        } catch (InvalidProtocolBufferException e) {
            log.error("Could not deserialize certifications for {}", height);
            return Collections.emptyList();
        }
    }

    @Override
    public boolean completeFrom(ULong from) {
        return lastViewChainFrom(from).equals(ULong.valueOf(0));
    }

    @Override
    public ULong lowestFrom(ULong from) {
        return blocks.ceilingKey(from);
    }

    @Override
    public boolean containsBlock(ULong l) {
        return blocks.containsKey(l);
    }

    @Override
    public MVMap<Integer, byte[]> createCheckpoint(ULong blockHeight) {
        return blocks.store.openMap(String.format(CHECKPOINT_TEMPLATE, blockHeight));
    }

    @Override
    public void fetchBlocks(BloomFilter<ULong> blocksBff, Blocks.Builder replication, int max, ULong from, ULong to,
                            boolean lowestFirst) throws IllegalStateException {
        var heights = blocksFrom(from, to, max);
        if (lowestFirst) {
            var ascending = new ArrayList<ULong>();
            heights.forEachRemaining(ascending::addFirst);
            heights = ascending.iterator();
        }
        fill(replication, heights, blocksBff);
    }

    @Override
    public void fetchViewChain(BloomFilter<ULong> chainBff, Blocks.Builder replication, int maxChainCount,
                               ULong incompleteStart, ULong target) throws IllegalStateException {
        fill(replication, viewChainFrom(incompleteStart, target), chainBff);
    }

    @Override
    public ULong firstGap(ULong from, ULong to) {
        ULong current = from;
        while (current.compareTo(to) > 0) {
            if (blocks.containsKey(current)) {
                current = current.subtract(1);
            } else {
                break;
            }
        }
        return current;
    }

    @Override
    public boolean gcFrom(ULong from, ULong to, BooleanSupplier goOn) {
        log.debug("GC'ing Store from: {} to: {}", from, to);
        var removed = List.<ULong>of(); // of these the blocks are gone, and that is committed
        var next = nextHeld(to.add(1), from);
        while (next != null && goOn.getAsBoolean()) {
            final var before = removed;
            final var heights = new ArrayList<ULong>();
            for (int looked = 0; next != null && looked < GC_STEP; looked++) {
                if (viewChain.containsKey(next)) {
                    log.trace("Retaining reconfiguration: {}", next);
                } else {
                    heights.add(next);
                }
                next = nextHeld(next.add(1), from);
            }
            // The blocks of a step go one commit ahead of their hashes and certifications, as no commit may hold a block
            // without these
            transactionally(() -> {
                before.forEach(this::forget);
                heights.forEach(blocks::remove);
            });
            removed = heights;
        }
        if (!removed.isEmpty()) {
            final var last = removed;
            transactionally(() -> last.forEach(this::forget));
        }
        return next == null;
    }

    /** The lowest height from the first and below the end of which there is a block, or what is left of one */
    private ULong nextHeld(ULong first, ULong end) {
        var block = blocks.ceilingKey(first);
        var hash = hashes.ceilingKey(first);
        var next = block == null ? hash : hash == null || block.compareTo(hash) < 0 ? block : hash;
        return next == null || next.compareTo(end) >= 0 ? null : next;
    }

    @Override
    public HashedBlock getBlock(ULong height) {
        byte[] block = block(height);
        try {
            return block == null ? null : new HashedBlock(hash(height), Block.parseFrom(block));
        } catch (InvalidProtocolBufferException e) {
            log.error("Cannot deserialize block height: {}", height, e);
            return null;
        }
    }

    @Override
    public byte[] getBlockBits(ULong height) {
        return blocks.get(height);
    }

    @Override
    public CertifiedBlock getCertifiedBlock(ULong height) {
        CertifiedBlock.Builder builder = CertifiedBlock.newBuilder();
        HashedBlock block = getBlock(height);
        if (block != null) {
            builder.setBlock(block.block);
        } else {
            return null;
        }
        List<Certification> certs = certifications(height);
        if (certs != null) {
            builder.addAllCertifications(certs);
        }
        return builder.build();
    }

    @Override
    public HashedCertifiedBlock getLastBlock() {
        ULong lastBlock = blocks.lastKey();
        return lastBlock == null ? null : new HashedCertifiedBlock(digestAlgorithm, getCertifiedBlock(lastBlock));
    }

    @Override
    public Digest hash(ULong height) {
        return hashes.get(height);
    }

    @Override
    public Map<ULong, Digest> hashes() {
        return hashes;
    }

    @Override
    public ULong lastViewChainFrom(ULong height) {
        ULong last = height;
        ULong next = inViewChain(height) ? viewChain.get(height) : null;
        while (next != null && next.compareTo(ULong.valueOf(0)) >= 0) {
            if (!inViewChain(next)) {
                return last;
            }
            last = next;
            if (next.equals(ULong.valueOf(0))) {
                break;
            }
            next = viewChain.get(next);
        }
        return next == null ? last : next;
    }

    @Override
    public void put(HashedCertifiedBlock cb) {
        transactionally(() -> putCertified(cb));
    }

    @Override
    public void putAll(Collection<HashedCertifiedBlock> several) {
        if (!several.isEmpty()) {
            transactionally(() -> several.forEach(this::putCertified));
        }
    }

    @Override
    public MVMap<Integer, byte[]> putCheckpoint(ULong blockHeight, File state, Checkpoint checkpoint) {
        try {
            return transactionally(() -> {
                MVMap<Integer, byte[]> cp = checkpoints.get(blockHeight);
                if (cp != null) {
                    return cp;
                }
                cp = createCheckpoint(blockHeight);

                byte[] buffer = new byte[checkpoint.getSegmentSize()];
                try (FileInputStream fis = new FileInputStream(state)) {
                    int i = 0;
                    for (int read = fis.read(buffer); read > 0; read = fis.read(buffer)) {
                        cp.put(i++, Arrays.copyOf(buffer, read));
                    }
                } catch (IOException e) {
                    throw new IllegalStateException("Error storing checkpoint " + blockHeight, e);
                }
                assert cp.size() == checkpoint.getCount() : "Invalid number of segments: " + cp.size() + " should be: "
                + checkpoint.getCount();
                checkpoints.put(blockHeight, cp);
                return cp;
            });
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
    }

    @Override
    public void remove(ULong height) {
        transactionally(() -> {
            blocks.remove(height);
            certifications.remove(height);
            viewChain.remove(height);
            var digest = hashes.remove(height);
            if (digest != null) {
                hashToHeight.remove(digest);
            }
        });
    }

    @Override
    public void rollbackTo(long version) {
        blocks.store.rollbackTo(version);
    }

    @Override
    public void validate(ULong from, ULong to) throws IllegalStateException {
        AtomicReference<Digest> prevHash = new AtomicReference<>();
        blocks.cursor(to, from, false).forEachRemaining(l -> {
            if (l.equals(to)) {
                Digest k = hash(l);
                if (k == null) {
                    throw new IllegalStateException(String.format("Invalid chain (%s, %s) missing: %s", from, to, l));
                }
                prevHash.set(k);
            } else {
                HashedBlock current = getBlock(l);
                if (current == null) {
                    throw new IllegalStateException(String.format("Invalid chain (%s, %s) missing: %s", from, to, l));
                } else {
                    Digest pointer = new Digest(current.block.getHeader().getPrevious());
                    if (!prevHash.get().equals(pointer)) {
                        throw new IllegalStateException(
                        String.format("Invalid chain (%s, %s) block: %s has invalid previous hash: %s, expected: %s",
                                      from, to, l, pointer, prevHash.get()));
                    } else {
                        prevHash.set(current.hash);
                    }
                }
            }
        });
    }

    @Override
    public void validateViewChain(ULong from) throws IllegalStateException {
        HashedBlock current = getBlock(from);
        if (current == null) {
            throw new IllegalStateException(String.format("Invalid view chain (%s, %s) missing: %s", from, 0, from));
        }
        while (!current.height().equals(ULong.valueOf(0))) {
            var header = current.block.getHeader();
            var below = ULong.valueOf(header.getLastReconfig());
            if (below.compareTo(current.height()) >= 0) {
                throw new IllegalStateException(
                String.format("Invalid view chain (%s, %s) block: %s names a view above it: %s", from, 0,
                              current.height(), below));
            }
            HashedBlock next = getBlock(below);
            if (next == null) {
                throw new IllegalStateException(
                String.format("Invalid view chain (%s, %s) missing: %s", from, 0, below));
            }
            var pointer = new Digest(header.getLastReconfigHash());
            if (!pointer.equals(next.hash)) {
                throw new IllegalStateException(
                String.format("Invalid view chain (%s, %s) invalid: %s expected: %s have: %s", from, 0, below, pointer,
                              next.hash));
            }
            current = next;
        }
    }

    /**
     * Validates the checkpoint block that the given block references.
     * Ensures that the lastCheckpointHash correctly references a valid checkpoint block
     * at the height specified by lastCheckpoint.
     * <p>
     * During bootstrap, prior checkpoints in the chain may not be present (only the most recent
     * checkpoint is fetched). This method validates available checkpoint references without
     * requiring the full historical checkpoint chain.
     *
     * @param from the starting block height to validate from
     * @throws IllegalStateException if the referenced checkpoint is invalid
     */
    @Override
    public void validateCheckpointChain(ULong from) throws IllegalStateException {
        HashedBlock current = getBlock(from);
        if (current == null) {
            throw new IllegalStateException(
            String.format("Invalid checkpoint chain from: %s - block missing", from));
        }

        var lastCheckpointHeight = ULong.valueOf(current.block.getHeader().getLastCheckpoint());
        if (lastCheckpointHeight.equals(ULong.valueOf(0))) {
            // No checkpoint in chain, valid by definition
            log.debug("Checkpoint chain validated from: {} - no prior checkpoints", from);
            return;
        }

        var lastCheckpointHash = new Digest(current.block.getHeader().getLastCheckpointHash());
        HashedBlock checkpointBlock = getBlock(lastCheckpointHeight);

        if (checkpointBlock == null) {
            // Prior checkpoint not present - acceptable during bootstrap
            log.debug("Checkpoint chain from: {} - prior checkpoint at {} not present (bootstrap scenario)",
                      from, lastCheckpointHeight);
            return;
        }

        if (!checkpointBlock.hash.equals(lastCheckpointHash)) {
            throw new IllegalStateException(
            String.format("Invalid checkpoint chain from: %s - checkpoint hash mismatch at height %s: expected %s, found %s",
                          from, lastCheckpointHeight, lastCheckpointHash, checkpointBlock.hash));
        }

        // Verify the checkpoint block actually contains a checkpoint
        if (!checkpointBlock.block.hasCheckpoint()) {
            throw new IllegalStateException(
            String.format("Invalid checkpoint chain from: %s - block at height %s is not a checkpoint block",
                          from, lastCheckpointHeight));
        }

        // Validate checkpoint's own reference if the prior checkpoint is present
        var priorCheckpointHeight = ULong.valueOf(checkpointBlock.block.getHeader().getLastCheckpoint());
        if (!priorCheckpointHeight.equals(ULong.valueOf(0))) {
            HashedBlock priorCheckpoint = getBlock(priorCheckpointHeight);
            if (priorCheckpoint != null) {
                var priorCheckpointHash = new Digest(checkpointBlock.block.getHeader().getLastCheckpointHash());
                if (!priorCheckpoint.hash.equals(priorCheckpointHash)) {
                    throw new IllegalStateException(
                    String.format("Invalid checkpoint chain from: %s - prior checkpoint hash mismatch at height %s: expected %s, found %s",
                                  from, priorCheckpointHeight, priorCheckpointHash, priorCheckpoint.hash));
                }
                // Continue validation recursively for available checkpoints
                validateCheckpointChain(lastCheckpointHeight);
            }
        }

        log.debug("Checkpoint chain validated from: {} through checkpoint at: {}", from, lastCheckpointHeight);
    }

    @Override
    public long version() {
        return blocks.store.getStoreVersion();
    }

    @Override
    public Iterator<ULong> viewChainFrom(ULong from, ULong to) {
        return new Iterator<>() {
            ULong next;

            {
                next = from;
                if (!inViewChain(from)) {
                    next = null;
                }
            }

            @Override
            public boolean hasNext() {
                return next != null;
            }

            @Override
            public ULong next() {
                if (next == null) {
                    throw new NoSuchElementException();
                }
                ULong returned = next;
                if (next.equals(ULong.valueOf(0))) {
                    next = null;
                } else if (next.compareTo(to) >= 0) {
                    next = viewChain.get(next);
                    if (!inViewChain(next)) {
                        next = null;
                    }
                } else {
                    next = null;
                }
                return returned;
            }
        };
    }

    /** Add the blocks that the requester lacks, in the order given, as far as the reply has room */
    private void fill(Blocks.Builder replication, Iterator<ULong> heights, BloomFilter<ULong> held) {
        long size = 0;
        while (heights.hasNext()) {
            var height = heights.next();
            if (held.contains(height)) {
                continue;
            }
            var block = getCertifiedBlock(height);
            if (block == null || !blocks.containsKey(height)) {
                continue; // removed meanwhile, and its certifications may have been gone when they were read
            }
            size += block.getSerializedSize();
            if (size > MAX_REPLY_BYTES && replication.getBlocksCount() > 0) {
                return;
            }
            replication.addBlocks(block);
        }
    }

    /** All that is known of a block which is gone, the hash last: with it, {@link #gcFrom} finds the rest */
    private void forget(ULong height) {
        certifications.remove(height);
        var digest = hashes.get(height);
        if (digest != null) {
            hashToHeight.remove(digest);
            hashes.remove(height);
        }
    }

    /*
     * MVStore commits by itself too, between any two of these writes, and a member starts from what was last committed.
     * The block is written last, so that no commit holds it without the rest of what is known of it.
     */
    private void put(Digest hash, Block block) {
        ULong height = height(block);
        hashes.put(height, hash);
        hashToHeight.put(hash, height);
        if (block.hasReconfigure() || block.hasGenesis()) {
            log.trace("insert view chain: {}:{}", height, hash);
            viewChain.put(ULong.valueOf(block.getHeader().getHeight()),
                          ULong.valueOf(block.getHeader().getLastReconfig()));
        } else {
            log.trace("insert: {}:{}", height, hash);
        }
        blocks.put(height, block.toByteArray());
    }

    /**
     * Whether the view chain holds the block at the height. A put writes the entry ahead of the block, so there can be an
     * entry without one.
     */
    private boolean inViewChain(ULong height) {
        return viewChain.containsKey(height) && blocks.containsKey(height);
    }

    @Override
    public boolean isJoining() {
        return joining.containsKey(0);
    }

    @Override
    public void setJoining(boolean begun) {
        transactionally(() -> {
            if (begun) {
                joining.put(0, true);
            } else {
                joining.remove(0);
            }
        });
        if (!begun) {
            sync();
        }
    }

    @Override
    public void clear() {
        transactionally(() -> {
            blocks.clear();
            certifications.clear();
            hashes.clear();
            hashToHeight.clear();
            viewChain.clear();
            removeCheckpoints(_ -> true);
        });
    }

    @Override
    public void removeCheckpointsBefore(ULong height) {
        transactionally(() -> removeCheckpoints(stored -> stored.compareTo(height) < 0));
    }

    @Override
    public void removeCheckpoint(ULong height) {
        transactionally(() -> removeCheckpoints(height::equals));
    }

    private void removeCheckpoints(Predicate<ULong> which) {
        checkpoints.keySet().removeIf(which);
        var prefix = CHECKPOINT_TEMPLATE.substring(0, CHECKPOINT_TEMPLATE.indexOf('%'));
        for (var name : List.copyOf(blocks.store.getMapNames())) {
            if (name.startsWith(prefix) && which.test(ULong.valueOf(name.substring(prefix.length())))) {
                blocks.store.removeMap(name);
            }
        }
    }

    @Override
    public synchronized void close() {
        var store = blocks.getStore();
        if (store.isClosed()) {
            return;
        }
        // H2 asserts on close that no version before the current one is in use, but drops one that is no longer in use
        // only if no other thread holds the store at that moment. So end the thread in the background, and drop them here
        // H2 does not wait for that thread when this one is interrupted, and forgets the interrupt
        boolean interrupted = Thread.interrupted();
        try {
            store.setAutoCommitDelay(0);
            if (store.getFileStore() != null) {
                store.executeFilestoreOperation(() -> store.deregisterVersionUsage(store.registerVersionUsage()));
            }
            store.close();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void sync() {
        // Not the sync alone: a commit returns at once if the thread in the background has just taken the changes, and
        // that writes them on yet another thread. This waits for both
        if (blocks.store.getFileStore() == null) {
            return; // it is in memory
        }
        // H2 gives up that wait, and tells no one, when the thread is interrupted. So it waits on a thread of its own
        try {
            CompletableFuture.runAsync(() -> blocks.store.executeFilestoreOperation(blocks.store::sync),
                                       Thread.ofPlatform().daemon().name("Block store sync")::start).join();
        } catch (CompletionException e) {
            throw e.getCause() instanceof RuntimeException cause ? cause : e;
        }
    }

    private void putCertified(HashedCertifiedBlock cb) {
        Certifications certs = Certifications.newBuilder()
                                             .addAllCerts(cb.certifiedBlock.getCertificationsList())
                                             .build();
        certifications.put(cb.height(), certs.toByteArray());
        put(cb.hash, cb.block);
    }

    /*
     * Do the writes and commit them. Nothing is rolled back when they fail: a rollback takes the store back to its last
     * commit, and with it what other threads have written since, such as the certifications of a block that one of them
     * is putting. What a failed action leaves is what a commit in the middle of it leaves, which is allowed for anyway.
     */
    private <T> T transactionally(Callable<T> action) throws ExecutionException {
        try {
            T result = action.call();
            blocks.store.commit();
            return result;
        } catch (Throwable t) {
            throw new ExecutionException(t);
        }
    }

    private void transactionally(Runnable action) {
        action.run();
        blocks.store.commit();
    }
}
