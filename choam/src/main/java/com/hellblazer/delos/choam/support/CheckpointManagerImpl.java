/*
 * Copyright (c) 2026, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.choam.CheckpointManager;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.proto.Checkpoint;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock.NullBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.HexBloom;
import org.h2.mvstore.MVMap;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * Default implementation of CheckpointManager for CHOAM consensus.
 * <p>
 * This implementation manages checkpoint state using:
 * - An atomic reference to the current checkpoint block
 * - A cache of recent checkpoints for replication
 * - Integration with BlockStore for persistent checkpoint storage
 * - Optional background thread for asynchronous checkpoint creation
 * <p>
 * Thread Safety:
 * - All public methods are thread-safe
 * - Background checkpoint creation uses a single-threaded executor for ordering
 * - Shutdown ensures graceful termination of background operations
 *
 * @author hal.hildebrand
 */
public class CheckpointManagerImpl implements CheckpointManager {
    private static final Logger log = LoggerFactory.getLogger(CheckpointManagerImpl.class);

    private final Map<ULong, CheckpointState>            cachedCheckpoints = new ConcurrentHashMap<>();
    private final AtomicReference<HashedCertifiedBlock>  checkpoint;
    private final BlockStore                             blockStore;
    private final Parameters                             params;
    private final ExecutorService                        checkpointExecutor;
    private final AtomicBoolean                          shutdown          = new AtomicBoolean(false);

    public CheckpointManagerImpl(BlockStore blockStore, Parameters params) {
        this.blockStore = blockStore;
        this.params = params;
        this.checkpoint = new AtomicReference<>(new NullBlock(params.digestAlgorithm()));

        // Create single-threaded executor for background checkpoints if async mode enabled
        if (params.asyncCheckpointCreation()) {
            this.checkpointExecutor = Executors.newSingleThreadExecutor(r -> {
                var thread = new Thread(r, "checkpoint-creator-" + params.member().getId());
                thread.setDaemon(false); // Non-daemon to allow graceful completion
                return thread;
            });
            log.info("Background checkpoint creation enabled on: {}", params.member().getId());
        } else {
            this.checkpointExecutor = null;
            log.debug("Synchronous checkpoint creation (default) on: {}", params.member().getId());
        }
    }

    @Override
    public ULong lastCheckpoint() {
        var cp = checkpoint.get();
        return cp == null ? null : cp.height();
    }

    @Override
    public Checkpoint getCheckpoint(ULong height) {
        var state = cachedCheckpoints.get(height);
        return state == null ? null : state.checkpoint;
    }

    @Override
    public void createCheckpoint(ULong height, File state) {
        if (shutdown.get()) {
            delete(state);
            throw new IllegalStateException("CheckpointManager is shut down on: " + params.member().getId());
        }

        if (params.asyncCheckpointCreation() && checkpointExecutor != null) {
            // Submit to background thread (non-blocking)
            checkpointExecutor.submit(() -> createCheckpointInternal(height, state));
            log.debug("Submitted checkpoint creation for height: {} to background thread on: {}",
                     height, params.member().getId());
        } else {
            // Execute synchronously (existing behavior)
            createCheckpointInternal(height, state);
        }
    }

    @Override
    public Checkpoint createCheckpointAndGet(ULong height, File state) {
        if (shutdown.get()) {
            delete(state);
            throw new IllegalStateException("CheckpointManager is shut down on: " + params.member().getId());
        }

        if (params.asyncCheckpointCreation() && checkpointExecutor != null) {
            // For createCheckpointAndGet, we need to return the checkpoint synchronously
            // even in async mode, so we submit and wait (but still use background thread)
            try {
                var future = checkpointExecutor.submit(() -> createCheckpointInternalAndGet(height, state));
                return future.get(); // Wait for completion
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.error("Interrupted while creating checkpoint at height: {} on: {}", height, params.member().getId(), e);
                return null;
            } catch (ExecutionException e) {
                log.error("Failed to create checkpoint at height: {} on: {}", height, params.member().getId(), e);
                return null;
            }
        } else {
            // Execute synchronously (existing behavior)
            return createCheckpointInternalAndGet(height, state);
        }
    }

    @Override
    public CheckpointState getCheckpointState(ULong height) {
        return cachedCheckpoints.get(height);
    }

    @Override
    public void restoreFromCheckpoint(HashedCertifiedBlock checkpointBlock, CheckpointState state) {
        // Defensive validation of checkpoint height to prevent corruption
        ULong newHeight = checkpointBlock.height();

        // Validate height is not null
        if (newHeight == null) {
            throw new IllegalArgumentException("Checkpoint height cannot be null");
        }

        // Validate height is positive (>0)
        if (newHeight.longValue() == 0) {
            throw new IllegalArgumentException("Checkpoint height must be positive, got: " + newHeight);
        }

        // Validate height is monotonically increasing
        var currentCheckpoint = checkpoint.get();
        ULong currentHeight = currentCheckpoint.height();

        // Allow first checkpoint from genesis (currentHeight is null)
        if (currentHeight != null) {
            if (newHeight.compareTo(currentHeight) <= 0) {
                throw new IllegalStateException(
                    "Checkpoint height " + newHeight + " is not greater than current checkpoint height " +
                    currentHeight + " on member: " + params.member().getId()
                );
            }
        }

        // Validation passed, proceed with restore
        params.restorer().accept(checkpointBlock, state);
        cachedCheckpoints.put(checkpointBlock.height(), state);
        evictOldCheckpoints();
        checkpoint.set(checkpointBlock);
        log.info("Restored from checkpoint: {} height: {} on: {}", checkpointBlock.hash, checkpointBlock.height(),
                 params.member().getId());
    }

    @Override
    public HashedCertifiedBlock currentCheckpoint() {
        return checkpoint.get();
    }

    /** Whether this member has the state that the checkpoint block tells of */
    boolean holds(HashedCertifiedBlock block) {
        var held = cachedCheckpoints.get(block.height());
        return held != null && held.checkpoint.equals(block.block.getCheckpoint());
    }

    /**
     * Have the state of a certified checkpoint block, which is the next one this member executes. Those that made the
     * block have it. Any other member makes it here, as it can only start again from a state it has. To be called before the
     * block begins: its state is that after the block before it. What was made here for the height and is not the state of
     * the block is removed.
     *
     * @return false if the state here is not that of the block, or could not be written
     */
    boolean hold(HashedCertifiedBlock block) {
        if (holds(block)) {
            return true;
        }
        var member = params.member().getId();
        File state = null;
        try {
            state = params.checkpointer().apply(block.height().subtract(1));
            if (state == null) {
                log.error("Cannot write the state of checkpoint: {} height: {} on: {}", block.hash, block.height(), member);
                return false;
            }
            var made = checkpointOf(state);
            if (!block.block.getCheckpoint().equals(made)) {
                log.error("The state here is not that of checkpoint: {} height: {} on: {}", block.hash, block.height(),
                          member);
                return false;
            }
            synchronized (cachedCheckpoints) {
                if (!holds(block)) {
                    discard(block.height());
                    store(block.height(), state, made);
                    log.info("Stored the state of a checkpoint that others made: {} height: {} on: {}", block.hash,
                             block.height(), member);
                }
            }
            return true;
        } catch (RuntimeException | Error e) { // the member can go on without, as it keeps its blocks
            log.error("Cannot keep the state of checkpoint: {} height: {} on: {}", block.hash, block.height(), member, e);
            return false;
        } finally {
            if (state != null) {
                delete(state);
            }
            synchronized (cachedCheckpoints) {
                if (!holds(block) && cachedCheckpoints.containsKey(block.height())) {
                    discard(block.height());
                }
            }
        }
    }

    private void discard(ULong height) {
        cachedCheckpoints.remove(height);
        blockStore.removeCheckpoint(height);
    }

    /**
     * Updates the checkpoint reference.
     * Called by CHOAM when processing checkpoint blocks.
     */
    public void updateCheckpoint(HashedCertifiedBlock newCheckpoint) {
        checkpoint.set(newCheckpoint);
    }

    /**
     * Package-private method to cache a checkpoint state.
     * Called during checkpoint assembly operations.
     */
    void cacheCheckpoint(ULong height, CheckpointState state) {
        cachedCheckpoints.put(height, state);
        evictOldCheckpoints();
    }

    @Override
    public void stop() {
        if (checkpointExecutor != null) {
            shutdown.set(true);
            checkpointExecutor.shutdown();
        }
    }

    @Override
    public boolean awaitTermination(Duration timeout) throws InterruptedException {
        return checkpointExecutor == null || checkpointExecutor.awaitTermination(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }

    /**
     * Shuts down the checkpoint manager, waiting for pending checkpoint operations to complete.
     * After shutdown, no new checkpoint operations can be started.
     *
     * @throws InterruptedException if interrupted while waiting for shutdown
     */
    public void shutdown() throws InterruptedException {
        if (shutdown.compareAndSet(false, true)) {
            log.info("Shutting down checkpoint manager on: {}", params.member().getId());

            if (checkpointExecutor != null) {
                checkpointExecutor.shutdown();
                if (!checkpointExecutor.awaitTermination(30, TimeUnit.SECONDS)) {
                    log.warn("Checkpoint executor did not terminate within timeout, forcing shutdown on: {}",
                            params.member().getId());
                    checkpointExecutor.shutdownNow();
                }
            }

            log.info("Checkpoint manager shut down on: {}", params.member().getId());
        }
    }

    /**
     * Returns true if this checkpoint manager has been shut down.
     *
     * @return true if shut down
     */
    public boolean isShutdown() {
        return shutdown.get();
    }

    /**
     * Evicts the oldest checkpoints when the cache exceeds maxCachedCheckpoints, and removes their states from the store.
     * Each is the whole state, and nothing starts from one that old: the blocks after it are gone too.
     * Keeps the most recent checkpoints (highest height values), and that of the last checkpoint block with those after it:
     * a member that starts again needs the state of that block, until the block of the next one is certified. If it has not
     * the state of that block, it needs the last one before it that it has.
     * <p>
     * Thread-safe: Uses synchronization to prevent TOCTOU race conditions
     * between size check and eviction operations.
     */
    private void evictOldCheckpoints() {
        var maxCached = params.maxCachedCheckpoints();

        // Synchronize to prevent race condition between size check and eviction
        synchronized (cachedCheckpoints) {
            if (cachedCheckpoints.size() <= maxCached) {
                return;
            }

            var certified = lastToStartFrom(); // null before the first
            // Find checkpoints to evict (keep the newest ones)
            var toEvict = cachedCheckpoints.keySet()
                                           .stream()
                                           .sorted(Comparator.naturalOrder())
                                           .limit(cachedCheckpoints.size() - maxCached)
                                           .filter(height -> certified == null || height.compareTo(certified) < 0)
                                           .toList();

            for (var height : toEvict) {
                cachedCheckpoints.remove(height);
                log.debug("Evicted checkpoint at height: {} from cache (max: {}) on: {}",
                          height, maxCached, params.member().getId());
            }

            // with those that a run before this one has left, one of which can be that of the last checkpoint block
            Stream.concat(cachedCheckpoints.keySet().stream(), Stream.ofNullable(certified))
                  .min(Comparator.naturalOrder())
                  .ifPresent(blockStore::removeCheckpointsBefore);

            if (!toEvict.isEmpty()) {
                log.info("Evicted {} old checkpoint(s) from cache, kept {} on: {}",
                         toEvict.size(), cachedCheckpoints.size(), params.member().getId());
            }
        }
    }

    private ULong lastToStartFrom() {
        var last = checkpoint.get().height();
        if (last == null || holds(checkpoint.get())) {
            return last;
        }
        return cachedCheckpoints.entrySet()
                                .stream()
                                .filter(e -> e.getKey().compareTo(last) < 0)
                                .filter(e -> {
                                    var block = blockStore.getBlock(e.getKey());
                                    return block != null && block.block.hasCheckpoint()
                                    && block.block.getCheckpoint().equals(e.getValue().checkpoint);
                                })
                                .map(Map.Entry::getKey)
                                .max(Comparator.naturalOrder())
                                .orElse(last);
    }

    /**
     * Internal method to create a checkpoint (void return).
     * This is the actual implementation that performs the I/O and computation.
     *
     * @param height the checkpoint height
     * @param state  the state file to checkpoint
     */
    private void createCheckpointInternal(ULong height, File state) {
        if (createCheckpointInternalAndGet(height, state) == null) {
            throw new IllegalStateException("Failed to create checkpoint at height: " + height);
        }
    }

    /**
     * Internal method to create a checkpoint and return it.
     * This is the actual implementation that performs the I/O and computation.
     *
     * @param height the checkpoint height
     * @param state  the state file to checkpoint
     * @return the created checkpoint, or null if creation fails
     */
    private Checkpoint createCheckpointInternalAndGet(ULong height, File state) {
        // the state file is this method's to remove, whether or not the checkpoint is stored
        try {
            var made = checkpointOf(state);
            return made == null ? null : store(height, state, made);
        } finally {
            delete(state);
        }
    }

    private Checkpoint checkpointOf(File state) {
        return BlockBuilders.checkpoint(params.digestAlgorithm(), state, params.checkpointSegmentSize(),
                                        checkpoint.get().hash, params.crowns(), params.member().getId());
    }

    /**
     * The first one of a height stays. A member of the committee makes its block on another thread than the one that
     * executes blocks. If it is late, the state it finds can be that of a later block, and nothing is stored for a height
     * that this member is past.
     *
     * @return the checkpoint that is stored, or the one made if none is
     */
    private Checkpoint store(ULong height, File state, Checkpoint made) {
        synchronized (cachedCheckpoints) {
            var held = cachedCheckpoints.get(height);
            if (held != null) {
                return held.checkpoint;
            }
            var last = checkpoint.get().height();
            if (last != null && height.compareTo(last) <= 0) {
                return made;
            }
            cachedCheckpoints.put(height, new CheckpointState(made, blockStore.putCheckpoint(height, state, made)));
        }
        evictOldCheckpoints();
        log.info("Created checkpoint at height: {} on: {}", height, params.member().getId());
        return made;
    }

    private void delete(File state) {
        if (!state.delete()) {
            log.warn("Failed to delete checkpoint state file: {} on: {}", state.getAbsolutePath(),
                     params.member().getId());
        }
    }
}
