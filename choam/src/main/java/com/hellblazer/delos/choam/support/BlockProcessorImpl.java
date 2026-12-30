/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.BlockProcessor;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Default implementation of BlockProcessor for CHOAM consensus.
 * <p>
 * This implementation manages block acceptance and consumption using:
 * - An atomic reference to track the current block head
 * - A read-write lock to protect concurrent access to block state
 * - A platform thread for asynchronous block consumption from the pending queue. It waits for the disk with each block, and
 *   a virtual one can wait for seconds after that until it runs again, while others keep the processors busy
 * <p>
 * The linear block consumer thread continuously polls the pending queue, validates
 * blocks, and updates the head reference with proper locking.
 *
 * @author hal.hildebrand
 */
public class BlockProcessorImpl implements BlockProcessor {
    private static final Logger log = LoggerFactory.getLogger(BlockProcessorImpl.class);
    private static final int MAX_EMPTY_POLLS      = 10; // ~5 seconds at 500ms poll + 100ms sleep
    private static final int WAIT_MS              = 10; // pause when the lowest pending block is above the next height
    private static final int POLL_MS              = 100; // short, so that the consumer soon sees that it is to stop
    private static final int WAIT_FOR_BLOCK_MS    = 500; // before the wait counts as an empty poll
    private static final int EMPTY_POLL_MS        = 600; // with the pause after it
    private static final Duration STOP_WAIT       = Duration.ofSeconds(5);

    private final AtomicReference<HashedCertifiedBlock> head;
    private final Consumer<HashedCertifiedBlock> blockConsumer;
    private final BoundedPriorityBlockingQueue<HashedCertifiedBlock> pending;
    private final AtomicBoolean started;
    private final AtomicInteger emptyPolls = new AtomicInteger(0);
    private final Parameters params;
    private volatile Thread linear;
    private          ThreadFactory threads = Thread.ofPlatform().daemon().factory();
    private volatile Consumer<StallDetectedEvent> stallListener;
    private volatile BooleanSupplier idle = () -> false;
    private volatile Runnable idleAsLong = () -> { };
    private int pollsSinceProgress; // or since idleAsLong was called. Of the consumer
    private volatile Supplier<HashedCertifiedBlock> replay = () -> null;
    private volatile Runnable gap = () -> { };

    public BlockProcessorImpl(BoundedPriorityBlockingQueue<HashedCertifiedBlock> pending,
                             AtomicBoolean started, Parameters params,
                             AtomicReference<HashedCertifiedBlock> head,
                             Consumer<HashedCertifiedBlock> blockConsumer) {
        this.pending = pending;
        this.started = started;
        this.params = params;
        this.head = head;
        this.blockConsumer = blockConsumer;
    }

    /**
     * Register a listener for stall detection events.
     * <p>
     * The listener will be invoked when MAX_EMPTY_POLLS consecutive empty polls
     * are detected, indicating a potential network partition, consensus slowdown,
     * or Byzantine behavior.
     *
     * @param listener Consumer to handle stall events, or null to unregister
     */
    public void setStallListener(Consumer<StallDetectedEvent> listener) {
        this.stallListener = listener;
    }

    @Override
    public void setIdleCheck(BooleanSupplier idle, Runnable asLong) {
        this.idle = Objects.requireNonNull(idle);
        this.idleAsLong = Objects.requireNonNull(asLong);
    }

    @Override
    public void setReplay(Supplier<HashedCertifiedBlock> replay) {
        this.replay = Objects.requireNonNull(replay);
    }

    @Override
    public void setGapListener(Runnable gap) {
        this.gap = Objects.requireNonNull(gap);
    }

    @Override
    public void consume(HashedCertifiedBlock block) {
        if (!pending.offer(block)) {
            log.warn("Rejected pending block: {} hash: {} height: {} on: {}", block.block.getBodyCase(),
                     block.hash, block.height(), params.member().getId());
        }
    }

    @Override
    public HashedCertifiedBlock currentBlock() {
        return head.get();
    }

    @Override
    public ULong currentHeight() {
        return head.get().height();
    }

    @Override
    public void recover(HashedCertifiedBlock anchor) {
        head.set(anchor);
        log.info("Recovered block state to anchor: {} height: {} on: {}", anchor.hash, anchor.height(),
                 params.member().getId());
    }

    @Override
    public void start() {
        if (linear == null) {
            linear = threads.newThread(this::consumer);
            linear.start();
        }
    }

    @Override
    public void setThreadFactory(ThreadFactory threads) {
        this.threads = threads;
    }

    /**
     * Wait for the consumer to end, which it does once it sees that this is no longer started. It is not interrupted: that
     * can break off a transaction of the block it is at, which is then recorded as executed.
     */
    @Override
    public void stop() {
        var consumer = linear;
        if (consumer == null || consumer == Thread.currentThread()) {
            return;
        }
        try {
            if (!consumer.join(STOP_WAIT)) {
                log.warn("Consumer thread is still at a block after: {} on: {}", STOP_WAIT, params.member().getId());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted waiting for consumer thread shutdown on: {}", params.member().getId());
        }
    }

    /**
     * Consumer thread loop that processes blocks from the pending queue.
     * <p>
     * This method runs in a dedicated platform thread and continuously:
     * 1. Polls the pending queue for new blocks (500ms timeout, in waits of 100ms)
     * 2. Detects consumer stall (> 5 seconds without a block that advances the head)
     * 3. Consumes valid blocks with proper locking
     * 4. Ends once this is no longer started
     */
    private void consumer() {
        var counted = System.nanoTime(); // when a poll was last counted as empty, or a block advanced the head
        boolean waiting = false; // the queue holds only blocks above the next height
        // The block held that did not advance the head. Another copy may have the certifications that this one lacks
        CertifiedBlock refused = null;
        try {
            while (started.get()) {
                HashedCertifiedBlock next = null;
                boolean gossiped = false;
                try {
                    next = stored();
                    if (next == null || next.certifiedBlock.equals(refused)) {
                        next = poll();
                        gossiped = true;
                    } else {
                        refused = next.certifiedBlock; // unless it advances the head, after which another is next
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    if (!started.get()) {
                        log.debug("Consumer thread interrupted during shutdown on: {}", params.member().getId());
                    } else {
                        log.warn("Consumer thread interrupted unexpectedly on: {}", params.member().getId(), e);
                    }
                    return;
                }
                if (!started.get()) {
                    return;
                }
                if (next == null) {
                    waiting = false;
                    noProgress();
                    if (!pause(EMPTY_POLL_MS - WAIT_FOR_BLOCK_MS)) {
                        return;
                    }
                    counted = System.nanoTime();
                    continue;
                }
                final var before = head.get();
                try {
                    processBlock(next);
                } catch (Throwable t) {
                    log.error("Error consuming block: {} hash: {} height: {} on: {}", next.block.getBodyCase(),
                              next.hash, next.height(), params.member().getId(), t);
                }
                if (head.get() != before) {
                    emptyPolls.set(0);
                    pollsSinceProgress = 0;
                    waiting = false;
                    counted = System.nanoTime();
                } else if (before.height() == null || next.height().compareTo(before.height()) > 0) {
                    // The block is waiting for the one below it, and is back in the queue, or it was refused. Only a
                    // block that advances the head is progress; a queue of waiting blocks is as stalled as an empty one.
                    // It is a new stall if one has been reported already. If not, the count goes on, by the time and not
                    // by the blocks: whoever sends blocks of no use must not put off the report.
                    if (!waiting) {
                        waiting = true;
                        if (emptyPolls.get() >= MAX_EMPTY_POLLS) {
                            emptyPolls.set(0);
                        }
                    }
                    if (System.nanoTime() - counted >= TimeUnit.MILLISECONDS.toNanos(EMPTY_POLL_MS)) {
                        counted = System.nanoTime();
                        noProgress();
                        if (before.height() != null && next.height().compareTo(before.height().add(1)) > 0) {
                            tellOfGap();
                        }
                    }
                    // One that was refused is gone, and holds up none of the others
                    if ((!gossiped || pending.holds(next)) && !pause(WAIT_MS)) {
                        return;
                    }
                }
            }
        } finally {
            log.debug("Consumer thread exiting on: {}", params.member().getId());
        }
    }

    /**
     * A block at or below the head is of no use, and does not end the wait. Otherwise whoever keeps sending such blocks
     * could keep this node from noticing that it has missed one.
     *
     * @return the next pending block, or null if none came in the time, or this is to stop
     */
    private HashedCertifiedBlock poll() throws InterruptedException {
        var end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_FOR_BLOCK_MS);
        for (var left = end - System.nanoTime(); left > 0 && started.get(); left = end - System.nanoTime()) {
            var next = pending.poll(Math.min(left, TimeUnit.MILLISECONDS.toNanos(POLL_MS)), TimeUnit.NANOSECONDS);
            if (next != null && !isPast(next)) {
                return next;
            }
        }
        return null;
    }

    private boolean isPast(HashedCertifiedBlock block) {
        var height = head.get().height();
        return height != null && block.height().compareTo(height) <= 0;
    }

    /** @return the block after the head if it is in the store, or null. A store that fails must not end the consumer */
    private HashedCertifiedBlock stored() {
        try {
            return replay.get();
        } catch (RuntimeException e) {
            log.error("Cannot read the next block from the store on: {}", params.member().getId(), e);
            pause(100);
            return null;
        }
    }

    /**
     * Count one empty poll, and tell the listener when there have been enough of them to call it a stall. A poll does not
     * count while no block is due. Once reported, a stall lasts until a block advances the head: a node that was cut off
     * may have missed blocks, and being in contact again does not show that it has not.
     */
    private void noProgress() {
        pollsSinceProgress++;
        if (emptyPolls.get() < MAX_EMPTY_POLLS && pending.size() == 0 && idle.getAsBoolean()) {
            log.trace("Idle at height: {} on: {}", head.get().height(), params.member().getId());
            emptyPolls.set(0);
            if (pollsSinceProgress >= MAX_EMPTY_POLLS) {
                pollsSinceProgress = 0;
                try {
                    idleAsLong.run();
                } catch (Throwable t) {
                    log.error("Error while idle on: {}", params.member().getId(), t);
                }
            }
            return;
        }
        int count = emptyPolls.incrementAndGet();
        if (count == MAX_EMPTY_POLLS) {
            log.warn("Consumer stall detected: {} empty polls (~5 seconds) pending: {} on: {}", count, pending.size(),
                     params.member().getId());
            // Emit stall event to listener (if registered)
            var listener = stallListener; // Local copy for thread safety
            if (listener != null) {
                try {
                    var event = new StallDetectedEvent(head.get().height(),
                                                       Duration.ofMillis(count * (long) EMPTY_POLL_MS),
                                                       count, params.context());
                    listener.accept(event);
                } catch (Throwable t) {
                    log.error("Error in stall listener callback on: {}", params.member().getId(), t);
                }
            }
        } else if (count > MAX_EMPTY_POLLS && count % 5 == 0) {
            log.warn("Consumer still stalled: {} empty polls on: {}", count, params.member().getId());
        }
    }

    private void tellOfGap() {
        try {
            gap.run();
        } catch (Throwable t) {
            log.error("Error while a block is missing on: {}", params.member().getId(), t);
        }
    }

    /** @return false if interrupted, and the consumer should exit */
    private boolean pause(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (!started.get()) {
                log.debug("Consumer thread interrupted during sleep on: {}", params.member().getId());
            } else {
                log.warn("Consumer thread interrupted during sleep on: {}", params.member().getId(), e);
            }
            return false;
        }
    }

    /**
     * Process a single block by delegating to CHOAM's consume logic.
     * <p>
     * This method is called from the consumer thread and delegates block
     * validation and acceptance to the CHOAM instance via the blockConsumer callback.
     *
     * @param next the block to process
     */
    private void processBlock(HashedCertifiedBlock next) {
        try {
            blockConsumer.accept(next);
        } catch (Throwable t) {
            log.error("Error in block consumer callback for block: {} hash: {} height: {} on: {}",
                      next.block.getBodyCase(), next.hash, next.height(), params.member().getId(), t);
        }
    }
}
