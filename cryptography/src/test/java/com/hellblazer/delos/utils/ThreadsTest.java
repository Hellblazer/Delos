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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author hal.hildebrand
 */
@Timeout(60)
public class ThreadsTest {
    private static final Duration LONG   = Duration.ofSeconds(30);
    private static final int      ROUNDS = 10_000;
    private static final Duration SHORT  = Duration.ofMillis(50);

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

    @Test
    public void platformThreadsAreWaitedFor() throws Exception {
        var threads = new Threads();
        var go = new CountDownLatch(1);
        var thread = threads.platform("platform").newThread(() -> {
            try {
                go.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertFalse(thread.isVirtual());
        assertTrue(thread.isDaemon(), "it does not keep the process running");
        thread.start();
        assertFalse(threads.awaitTermination(SHORT));
        go.countDown();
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
        for (int i = 0; i < ROUNDS; i++) {
            var threads = new Threads();
            var scheduler = threads.scheduler();
            race(i, threads, () -> scheduler.schedule(() -> {}, 1, TimeUnit.HOURS), scheduler::shutdownNow);
        }
    }

    /** Nor does a pool */
    @Test
    public void aThreadThatAPoolDidNotStartIsNotWaitedFor() throws Exception {
        for (int i = 0; i < ROUNDS; i++) {
            var threads = new Threads();
            var pool = Threads.pool(threads.scheduler(), "pool", 2, new LinkedBlockingQueue<>(),
                                    new ThreadPoolExecutor.AbortPolicy());
            race(i, threads, () -> pool.execute(() -> {}), pool::shutdown);
        }
    }

    @Test
    public void aPoolIsWaitedFor() throws Exception {
        var threads = new Threads();
        var pool = Threads.pool(threads.scheduler(), "pool", 2, new LinkedBlockingQueue<>(),
                                new ThreadPoolExecutor.AbortPolicy());
        var go = new CountDownLatch(1);
        var ended = new AtomicBoolean();
        var name = new CompletableFuture<String>();
        pool.execute(() -> name.complete(Thread.currentThread().getName()));
        assertEquals("pool", name.get(30, TimeUnit.SECONDS));
        pool.execute(() -> {
            try {
                go.await();
                Thread.sleep(20);
                ended.set(true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        pool.shutdown();
        assertFalse(threads.awaitTermination(SHORT));
        go.countDown();
        assertTrue(threads.awaitTermination(LONG));
        assertTrue(ended.get());
    }

    /** The pool goes on with another thread, before it is shut down */
    @Test
    public void aThreadOfAPoolThatFailsHasEnded() throws Exception {
        var threads = new Threads();
        var pool = Threads.pool(threads.scheduler(), "pool", 1, new LinkedBlockingQueue<>(),
                                new ThreadPoolExecutor.AbortPolicy());
        var go = new CountDownLatch(1);
        var waited = new CompletableFuture<Boolean>();
        pool.execute(() -> {
            throw new IllegalStateException("expected by the test");
        });
        // It waits for all but itself, and the one that failed is no longer there
        pool.execute(() -> {
            try {
                waited.complete(threads.awaitTermination(LONG));
                go.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(waited.get(40, TimeUnit.SECONDS));
        pool.shutdown();
        assertFalse(threads.awaitTermination(SHORT));
        go.countDown();
        assertTrue(threads.awaitTermination(LONG));
    }

    private void race(int round, Threads threads, Runnable work, Runnable shutdown) throws Exception {
        var ready = new CountDownLatch(1);
        var working = Thread.ofPlatform().start(() -> {
            ready.countDown();
            try {
                work.run();
            } catch (RejectedExecutionException e) {
                // it was shut down before
            }
        });
        ready.await();
        for (int spin = round % 200; spin > 0; spin--) {
            Thread.onSpinWait();
        }
        shutdown.run();
        working.join();
        assertTrue(threads.awaitTermination(Duration.ofSeconds(5)), "still waiting in round: " + round);
    }
}
