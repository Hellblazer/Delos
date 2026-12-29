/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.utils;

import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The threads that a component has started and that have not ended, so that one can wait for them after it has
 * stopped. The {@link #scheduler()} is among them. Whoever is given that scheduler starts its threads with
 * {@link #start(ScheduledExecutorService, Runnable)}, and they count as well.
 *
 * @author hal.hildebrand
 */
public final class Threads implements ThreadFactory, Executor {
    private static final ThreadLocal<Threads> CURRENT = new ThreadLocal<>(); // those that the current thread is one of

    private final Object    lock      = new Object();
    private final Scheduler scheduler = new Scheduler(this);
    private       int       alive; // guarded by lock

    /**
     * Start a thread that counts among those of the component whose scheduler this is. With any other scheduler, it is a
     * virtual thread that nobody counts.
     */
    public static Thread start(ScheduledExecutorService scheduler, Runnable action) {
        return scheduler instanceof Scheduler s ? s.threads.start(action) : Thread.ofVirtual().start(action);
    }

    /**
     * A pool of this many threads with this name, which count as those of {@link #start} do. The pool has to be shut down
     * before one can wait for them.
     */
    public static ThreadPoolExecutor pool(ScheduledExecutorService scheduler, String name, int size,
                                          BlockingQueue<Runnable> queue, RejectedExecutionHandler rejected) {
        return scheduler instanceof Scheduler s ? new Pool(size, queue, new Made(s.threads, name), rejected)
                                                : new ThreadPoolExecutor(size, size, 0, TimeUnit.NANOSECONDS, queue,
                                                                         Thread.ofVirtual().name(name).factory(),
                                                                         rejected);
    }

    /**
     * @return the factory of threads with this name, which count as those of {@link #start} do. One that is made and never
     * started counts for ever, so this is not for a pool: see {@link #pool}
     */
    public static ThreadFactory factory(ScheduledExecutorService scheduler, String name) {
        return scheduler instanceof Scheduler s ? s.threads.named(name) : Thread.ofVirtual().name(name).factory();
    }

    /**
     * Wait until all threads have ended. The scheduler has to be shut down for that. A thread may start others before it
     * ends, and these are waited for as well. If one of the threads calls this, it waits for all but itself.
     *
     * @return false if some have not ended in this time
     */
    public boolean awaitTermination(Duration timeout) throws InterruptedException {
        var deadline = System.nanoTime() + timeout.toNanos();
        var self = CURRENT.get() == this ? 1 : 0;
        synchronized (lock) {
            while (alive > self) {
                var left = deadline - System.nanoTime();
                if (left <= 0) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(lock, left);
            }
            return true;
        }
    }

    @Override
    public void execute(Runnable action) {
        start(action);
    }

    /** @return the factory of threads with this name, which count too, also before they are started */
    public ThreadFactory named(String name) {
        return action -> newThread(Thread.ofVirtual().name(name), action);
    }

    /**
     * @return the factory of platform threads with this name, which count too. For work that has to go on when there are more
     * virtual threads to run than processors: which of those is next is not fair, and one can wait for seconds
     */
    public ThreadFactory platform(String name) {
        return action -> newThread(Thread.ofPlatform().daemon().name(name), action);
    }

    @Override
    public Thread newThread(Runnable action) {
        return newThread(Thread.ofVirtual(), action);
    }

    /** @return the scheduler of the component, with a single thread */
    public ScheduledExecutorService scheduler() {
        return scheduler;
    }

    public Thread start(Runnable action) {
        var thread = newThread(action);
        thread.start();
        return thread;
    }

    // Counted from here and not from when it runs, or none might be counted between the end of one and the start of the next
    private Thread newThread(Thread.Builder builder, Runnable action) {
        synchronized (lock) {
            alive++;
        }
        return builder.unstarted(() -> {
            CURRENT.set(this);
            try {
                action.run();
            } finally {
                ended(1);
            }
        });
    }

    private void ended(int count) {
        synchronized (lock) {
            alive -= count;
            if (alive <= 1) {
                lock.notifyAll();
            }
        }
    }

    private static final class Scheduler extends ScheduledThreadPoolExecutor {
        private final Threads threads;

        private Scheduler(Threads threads) {
            super(1, new Made(threads, null));
            this.threads = threads;
        }

        @Override
        protected void terminated() {
            ((Made) getThreadFactory()).terminated();
            super.terminated();
        }
    }

    private static final class Pool extends ThreadPoolExecutor {
        private Pool(int size, BlockingQueue<Runnable> queue, Made made, RejectedExecutionHandler rejected) {
            super(size, size, 0, TimeUnit.NANOSECONDS, queue, made, rejected);
        }

        @Override
        protected void terminated() {
            ((Made) getThreadFactory()).terminated();
            super.terminated();
        }
    }

    /**
     * The threads that a pool has made. It makes one before it looks whether it was shut down meanwhile, and does not start
     * it then. That one would count for ever, so none counts once the pool has terminated: nothing that it was given runs
     * any more, and it makes no other.
     */
    private static final class Made implements ThreadFactory {
        private final Threads threads;
        private final String  name; // or null
        private       int     count; // guarded by the lock of the threads

        private Made(Threads threads, String name) {
            this.threads = threads;
            this.name = name;
        }

        @Override
        public Thread newThread(Runnable action) {
            synchronized (threads.lock) {
                threads.alive++;
                count++;
            }
            var builder = Thread.ofVirtual();
            return (name == null ? builder : builder.name(name)).unstarted(() -> {
                CURRENT.set(threads);
                try {
                    action.run();
                } finally {
                    synchronized (threads.lock) {
                        if (count > 0) { // or the pool has terminated
                            count--;
                            threads.ended(1);
                        }
                    }
                }
            });
        }

        private void terminated() {
            synchronized (threads.lock) {
                threads.ended(count);
                count = 0;
            }
        }
    }
}
