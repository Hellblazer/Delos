/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author hal.hildebrand
 */
@Timeout(60)
public class ThreadsTest {
    private static final Duration LONG  = Duration.ofSeconds(30);
    private static final Duration SHORT = Duration.ofMillis(50);

    @Test
    public void nothingToWaitFor() throws Exception {
        assertTrue(new Threads().awaitTermination(Duration.ZERO));
    }

    /** What is scheduled starts a thread, and that another one before it ends */
    @Test
    public void waitsForWhatAThreadStarts() throws Exception {
        var threads = new Threads();
        var scheduler = threads.scheduler();
        var running = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        var ended = new AtomicBoolean();
        scheduler.schedule(() -> Threads.start(scheduler, () -> Threads.start(scheduler, () -> {
            running.countDown();
            try {
                go.await();
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ended.set(true);
        })), 1, TimeUnit.MILLISECONDS);
        running.await();
        scheduler.shutdownNow();
        assertFalse(threads.awaitTermination(SHORT));
        go.countDown();
        assertTrue(threads.awaitTermination(LONG));
        assertTrue(ended.get());
    }

    @Test
    public void theSchedulerIsWaitedFor() throws Exception {
        var threads = new Threads();
        threads.scheduler().submit(() -> {}).get();
        assertFalse(threads.awaitTermination(SHORT));
        threads.scheduler().shutdown();
        assertTrue(threads.awaitTermination(LONG));
    }

    /** As the listener that stops what has called it */
    @Test
    public void aThreadWaitsForTheOthersOnly() throws Exception {
        var threads = new Threads();
        var go = new CountDownLatch(1);
        var other = new AtomicBoolean();
        var answers = new java.util.concurrent.LinkedBlockingQueue<Boolean>();
        threads.start(() -> {
            try {
                go.await();
                Thread.sleep(20);
                other.set(true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        threads.start(() -> {
            try {
                answers.add(threads.awaitTermination(SHORT));
                go.countDown();
                answers.add(threads.awaitTermination(LONG) && other.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertFalse(answers.take());
        assertTrue(answers.take());
        assertTrue(threads.awaitTermination(LONG));
    }

    @Test
    public void aThreadThatFailsHasEnded() throws Exception {
        var threads = new Threads();
        var thread = threads.named("failing").newThread(() -> {
            throw new IllegalStateException("expected by the test");
        });
        assertFalse(threads.awaitTermination(SHORT));
        thread.start();
        assertTrue(threads.awaitTermination(LONG));
    }

    /** The scheduler makes a thread, and does not start it if it was shut down meanwhile */
    @Test
    public void aThreadThatTheSchedulerDidNotStartIsNotWaitedFor() throws Exception {
        for (int i = 0; i < 20_000; i++) {
            var threads = new Threads();
            var scheduler = threads.scheduler();
            var ready = new CountDownLatch(1);
            var scheduling = Thread.ofPlatform().start(() -> {
                ready.countDown();
                try {
                    scheduler.schedule(() -> {}, 1, TimeUnit.HOURS);
                } catch (RejectedExecutionException e) {
                    // it was shut down before
                }
            });
            ready.await();
            for (int spin = i % 200; spin > 0; spin--) {
                Thread.onSpinWait();
            }
            scheduler.shutdownNow();
            scheduling.join();
            assertTrue(threads.awaitTermination(Duration.ofSeconds(5)), "still waiting in round: " + i);
        }
    }
}
