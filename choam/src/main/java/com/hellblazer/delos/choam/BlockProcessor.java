/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.StallDetectedEvent;
import org.joou.ULong;

import java.util.function.BooleanSupplier;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Manages block processing, validation, and consumption for the CHOAM consensus protocol.
 * <p>
 * BlockProcessor handles the core operation of accepting and consuming blocks from the
 * consensus stream. It manages the linear block consumer thread and coordinates with
 * the FSM for proper state transitions.
 * <p>
 * This component is responsible for:
 * - Accepting blocks from the consensus protocol
 * - Managing the block consumer thread (start/stop)
 * - Tracking the current block height
 * - Handling block recovery from synchronization
 * <p>
 * Thread Safety: BlockProcessor manages its own thread lifecycle and uses locking
 * to protect shared state. All methods are thread-safe for concurrent access from
 * the FSM and external components.
 * <p>
 * Lock Ownership: BlockProcessor owns the headLock (ReadWriteLock) that protects
 * block state. It does NOT acquire other locks (e.g., viewStateLock) - lock
 * coordination across components is handled by the CHOAM coordinator.
 *
 * @author hal.hildebrand
 */
public interface BlockProcessor {

    /**
     * Consumes a block into the linear thread queue for processing.
     * <p>
     * This method enqueues the block for the consumer thread to process. The actual
     * block consumption happens asynchronously in the consumer thread context.
     *
     * @param block the block to consume
     */
    void consume(HashedCertifiedBlock block);

    /**
     * Returns the current block (head of the chain).
     *
     * @return the current block, or null if no block has been processed yet
     */
    HashedCertifiedBlock currentBlock();

    /**
     * Returns the height of the current block.
     *
     * @return the current block height
     */
    ULong currentHeight();

    /**
     * Recovers block state from a synchronization anchor.
     * <p>
     * This is called during synchronization to establish a known good block
     * state from which to continue processing.
     *
     * @param anchor the block to use as recovery anchor
     */
    void recover(HashedCertifiedBlock anchor);

    /**
     * Starts the block consumer thread.
     * <p>
     * This creates and starts the linear thread that consumes blocks from the
     * pending queue. Must be called during CHOAM initialization.
     * <p>
     * Thread Safety: This method is thread-safe but should only be called once
     * during initialization. Calling multiple times may result in multiple
     * consumer threads.
     */
    void start();

    /**
     * Stops the block consumer thread.
     * <p>
     * The caller has first marked this member as no longer started. The thread is not
     * interrupted, so the block it is at is finished. This waits up to 5 seconds for the
     * thread to terminate, and not at all if called by the thread itself.
     * <p>
     * If the thread doesn't terminate within the timeout, the method returns
     * but the thread may still be running.
     */
    void stop();

    /**
     * Register a listener for stall detection events.
     * <p>
     * The listener will be invoked when MAX_EMPTY_POLLS consecutive empty polls
     * are detected, indicating a potential network partition, consensus slowdown,
     * or Byzantine behavior.
     *
     * @param listener Consumer to handle stall events, or null to unregister
     */
    void setStallListener(Consumer<StallDetectedEvent> listener);

    /** To be told before the start: what makes the thread of the consumer */
    void setThreadFactory(ThreadFactory threads);

    /**
     * Say how to tell that no block is due. An empty queue is then a stall only while the check says otherwise, and a
     * queue that holds a block always is one, since that block waits for the one below it.
     *
     * @param idle   true while an empty queue is what this node should expect
     * @param asLong called, by the consumer of blocks, when this node has been idle for as long as makes a stall, and
     *               again after each such time
     */
    void setIdleCheck(BooleanSupplier idle, Runnable asLong);

    /**
     * Say where to find blocks this node already has. They are taken before those of the queue.
     *
     * @param replay answers the block after the head, or null if there is none
     */
    void setReplay(Supplier<HashedCertifiedBlock> replay);

    /**
     * @param gap is run while the pending blocks are all above the next height: once that has been so for a moment, and
     *            then again and again until a block advances the head. Whoever sent those is in contact with this node now.
     */
    void setGapListener(Runnable gap);
}
