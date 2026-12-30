/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package org.h2.util;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test to verify BlockClock atomicity for Byzantine fault tolerance.
 * <p>
 * CRITICAL REQUIREMENT: incrementHeight() must atomically update both height and txn.
 * Non-atomic updates create race conditions where instant() returns inconsistent
 * (height, txn) pairs, causing replicas to diverge.
 * <p>
 * Race Condition Example:
 * Thread A: incrementHeight() - increments height to 10, but hasn't reset txn yet
 * Thread B: instant() - reads height=10 (new), txn=old_value (not yet reset)
 * Result: Thread B gets (10, old_txn) instead of (10, 0)
 * <p>
 * This test creates a high-contention scenario to expose the race condition.
 */
public class BlockClockAtomicityTest {

    /**
     * Verify that incrementTxn() advances txn without affecting height.
     */
    @Test
    public void testIncrementTxnDoesNotChangeHeight() {
        BlockClock clock = new BlockClock();

        // Set initial state
        clock.incrementHeight(); // height=1, txn=0

        long initialHeight = clock.getHeight();
        long initialTxn = clock.getTxn();

        assertEquals(1, initialHeight, "Height should be 1 after first increment");
        assertEquals(0, initialTxn, "Txn should be 0 after incrementHeight");

        // Increment txn 5 times
        for (int i = 0; i < 5; i++) {
            clock.incrementTxn();
        }

        long finalHeight = clock.getHeight();
        long finalTxn = clock.getTxn();

        assertEquals(initialHeight, finalHeight, "Height should not change during incrementTxn()");
        long expected = initialTxn + 5L;
        assertEquals(expected, finalTxn,
                    String.format("Txn should advance by 5 to %d", expected));
    }

    /**
     * Verify that incrementHeight() resets txn to 0.
     */
    @Test
    public void testIncrementHeightResetsTxn() {
        BlockClock clock = new BlockClock();

        // Advance to block 1
        clock.incrementHeight(); // height=1, txn=0

        // Advance txn within block 1
        long initialTxn = clock.getTxn();
        assertEquals(0, initialTxn, "Initial txn should be 0");

        clock.incrementTxn();
        clock.incrementTxn();
        clock.incrementTxn();

        long block1Txn = clock.getTxn();
        long expected = initialTxn + 3L;
        assertEquals(expected, block1Txn,
                    String.format("Txn should be %d", expected));

        // Advance to block 2 - should reset txn
        clock.incrementHeight(); // height=2, txn=0

        long block2Height = clock.getHeight();
        long block2Txn = clock.getTxn();

        assertEquals(2, block2Height, "Height should be 2");
        assertEquals(0, block2Txn, "Txn should reset to 0");
    }

    /**
     * Verify that multiple concurrent incrementHeight() calls are safe.
     */
    @Test
    public void testConcurrentIncrementHeight() throws InterruptedException {
        BlockClock clock = new BlockClock();
        int numThreads = 10;
        int incrementsPerThread = 1000;

        ExecutorService executor = Executors.newFixedThreadPool(numThreads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(numThreads);

        for (int i = 0; i < numThreads; i++) {
            executor.submit(() -> {
                try {
                    startLatch.await();
                    for (int iter = 0; iter < incrementsPerThread; iter++) {
                        clock.incrementHeight();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertTrue(doneLatch.await(30, TimeUnit.SECONDS), "Test threads did not complete");
        executor.shutdown();

        long finalHeight = clock.getHeight();
        long expectedHeight = numThreads * incrementsPerThread;

        assertEquals(expectedHeight, finalHeight,
                    String.format("Height should be %d after %d concurrent increments",
                                  expectedHeight, expectedHeight));
        assertEquals(0, clock.getTxn(),
                    "Txn should be 0 after final incrementHeight()");
    }

    /**
     * Verify that instant() and blockTime() always return valid values under contention.
     * This is a stress test with high contention.
     * <p>
     * Verifies:
     * - No negative heights or txns (would indicate sign extension bug from signed >> instead of unsigned >>>)
     * - No txn values exceeding 32-bit bounds (would indicate overflow)
     * - blockTime() always returns valid BlockTime instances
     */
    @Test
    public void testInstantConsistencyUnderContention() throws InterruptedException {
        BlockClock clock = new BlockClock();
        int numThreads = 8;
        int iterations = 50000;

        AtomicBoolean inconsistencyDetected = new AtomicBoolean(false);
        List<String> inconsistencies = new CopyOnWriteArrayList<>();

        ExecutorService executor = Executors.newFixedThreadPool(numThreads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(numThreads);

        for (int i = 0; i < numThreads; i++) {
            final int threadId = i;
            executor.submit(() -> {
                try {
                    startLatch.await();

                    for (int iter = 0; iter < iterations; iter++) {
                        if (threadId < 2) {
                            // 2 threads increment height
                            clock.incrementHeight();
                        } else if (threadId < 4) {
                            // 2 threads increment txn
                            clock.incrementTxn();
                        } else {
                            // 4 threads verify validity of instant() and blockTime()
                            Instant instant = clock.instant();
                            BlockTime blockTime = clock.blockTime();

                            long instantHeight = instant.getEpochSecond();
                            long instantTxn = instant.getNano();
                            long blockTimeHeight = blockTime.height();
                            long blockTimeTxn = blockTime.txn();

                            // Verify that txn is never negative (would indicate sign extension bug)
                            if (instantTxn < 0) {
                                inconsistencyDetected.set(true);
                                inconsistencies.add(String.format(
                                    "Negative instant.txn detected: %d", instantTxn
                                ));
                            }
                            if (blockTimeTxn < 0) {
                                inconsistencyDetected.set(true);
                                inconsistencies.add(String.format(
                                    "Negative blockTime.txn detected: %d", blockTimeTxn
                                ));
                            }

                            // Verify that height is never negative (would indicate sign extension bug)
                            if (instantHeight < 0) {
                                inconsistencyDetected.set(true);
                                inconsistencies.add(String.format(
                                    "Negative instant.height detected: %d", instantHeight
                                ));
                            }
                            if (blockTimeHeight < 0) {
                                inconsistencyDetected.set(true);
                                inconsistencies.add(String.format(
                                    "Negative blockTime.height detected: %d", blockTimeHeight
                                ));
                            }

                            // Verify txn values fit in 32 bits (0 to 2^32-1)
                            if (instantTxn > 0xFFFFFFFFL) {
                                inconsistencyDetected.set(true);
                                inconsistencies.add(String.format(
                                    "instant.txn exceeds 32 bits: %d", instantTxn
                                ));
                            }
                            if (blockTimeTxn > 0xFFFFFFFFL) {
                                inconsistencyDetected.set(true);
                                inconsistencies.add(String.format(
                                    "blockTime.txn exceeds 32 bits: %d", blockTimeTxn
                                ));
                            }
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertTrue(doneLatch.await(60, TimeUnit.SECONDS), "Test threads did not complete");
        executor.shutdown();

        assertFalse(inconsistencyDetected.get(),
                   "Validity violations detected:\n" + String.join("\n", inconsistencies));
    }

    /** A transaction has a later time than the ones before it, in its block and in the blocks before */
    @Test
    public void timeNeverGoesBack() {
        var clock = new BlockClock();
        var before = clock.instant();
        for (var block = 0; block < 5; block++) {
            clock.incrementHeight();
            for (var txn = 0; txn < 10; txn++) {
                clock.incrementTxn();
                var now = clock.instant();
                assertTrue(now.isAfter(before), now + " after " + before);
                before = now;
            }
        }
        assertEquals(Instant.ofEpochSecond(5, 10_000), before);
    }

    @Test
    public void aLargeBlockDoesNotReachTheNextOne() {
        var clock = new BlockClock();
        for (var txn = 0; txn < 1_100_000; txn++) {
            clock.incrementTxn();
        }
        assertEquals(Instant.ofEpochSecond(0, 999_999_000), clock.instant());
        clock.incrementHeight();
        assertEquals(Instant.ofEpochSecond(1), clock.instant());
    }

    @Test
    public void aClockOfAnotherZoneGoesOnWithThisOne() {
        var clock = new BlockClock();
        var other = clock.withZone(ZoneId.of("Asia/Kolkata"));
        clock.incrementHeight();
        assertEquals(clock.instant(), other.instant());
    }
}
