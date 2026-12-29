/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.utils;

import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * The virtual threads that a component has started and that have not ended, so that one can wait for them after it has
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
    private       int       scheduling; // those of them that the scheduler has made. Guarded by lock

    /**
     * Start a thread that counts among those of the component whose scheduler this is. With any other scheduler, it is a
     * virtual thread that nobody counts.
     */
    public static Thread start(ScheduledExecutorService scheduler, Runnable action) {
        return scheduler instanceof Scheduler s ? s.threads.start(action) : Thread.ofVirtual().start(action);
    }

    /** @return the factory of threads with this name, which count as those of {@link #start} do */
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

    /** @return the factory of threads with this name, which count too */
    public ThreadFactory named(String name) {
        return action -> newThread(Thread.ofVirtual().name(name), action);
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

    private Thread newSchedulerThread(Runnable action) {
        synchronized (lock) {
            alive++;
            scheduling++;
        }
        return Thread.ofVirtual().unstarted(() -> {
            CURRENT.set(this);
            try {
                action.run();
            } finally {
                synchronized (lock) {
                    if (scheduling > 0) { // or all have been taken as ended
                        scheduling--;
                        ended(1);
                    }
                }
            }
        });
    }

    /** One that was made while the scheduler was shut down is never started, and would count for ever */
    private void schedulerTerminated() {
        synchronized (lock) {
            ended(scheduling);
            scheduling = 0;
        }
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
            super(1, threads::newSchedulerThread);
            this.threads = threads;
        }

        /** Nothing that was scheduled runs any more, and no other thread is made */
        @Override
        protected void terminated() {
            threads.schedulerTerminated();
            super.terminated();
        }
    }
}
