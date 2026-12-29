/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.archipelago;

import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Thread-safe channel pool keyed by route target string.
 * Channels are created lazily on first request and evicted when idle or unusable.
 * <p>
 * One lock guards the pool and the counts of its entries. It is held to make a channel, which does not connect, but not
 * for a call. So a channel that is borrowed is not evicted, and room for one route can be made while others are asked for.
 *
 * @author hal.hildebrand
 */
class CachedChannelPool implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(CachedChannelPool.class);

    /**
     * Pool entry for a single route target.
     * Tracks the channel, reference count, and last access time.
     */
    class PoolEntry {
        final ManagedChannel channel;
        final String routeTarget;
        int  refCount; // guarded by the lock, as the next
        long lastAccessedNanos = System.nanoTime();

        PoolEntry(String routeTarget, ManagedChannel channel) {
            this.routeTarget = routeTarget;
            this.channel = channel;
        }

        /**
         * Borrow the channel, incrementing refcount and updating access time.
         * Returns a PooledManagedChannel wrapper whose shutdown() decrements refcount.
         */
        ManagedChannel borrow() {
            refCount++;
            lastAccessedNanos = System.nanoTime();
            return new PooledManagedChannel(channel, this);
        }

        /**
         * Release the channel by decrementing refcount.
         * Called by PooledManagedChannel.shutdown().
         */
        void release() {
            lock.lock();
            try {
                refCount--;
            } finally {
                lock.unlock();
            }
        }

        /**
         * Check if the entry is idle (refcount <= 0 and last access beyond timeout).
         */
        boolean isIdle(Duration timeout) {
            return refCount <= 0
                && System.nanoTime() - lastAccessedNanos > timeout.toNanos();
        }

        /**
         * Check if the underlying channel is unusable (shutdown or transient failure).
         */
        boolean isUnusable() {
            var state = channel.getState(false);
            return state == ConnectivityState.SHUTDOWN
                || state == ConnectivityState.TRANSIENT_FAILURE;
        }
    }

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, PoolEntry> pool = new HashMap<>(); // guarded by the lock
    private final Function<String, ManagedChannel> channelFactory;
    private final ChannelCacheConfig config;
    private final ScheduledExecutorService evictor;
    private boolean closed; // guarded by the lock

    /**
     * Create a new channel pool with the given factory and configuration.
     *
     * @param channelFactory Factory function to create channels for route targets
     * @param config         Cache configuration
     */
    CachedChannelPool(Function<String, ManagedChannel> channelFactory, ChannelCacheConfig config) {
        this.channelFactory = channelFactory;
        this.config = config;
        this.evictor = Executors.newSingleThreadScheduledExecutor(
            Thread.ofVirtual().name("channel-pool-evictor-", 0).factory()
        );
        this.evictor.scheduleAtFixedRate(
            this::evictIdleChannels,
            config.evictionInterval().toMillis(),
            config.evictionInterval().toMillis(),
            TimeUnit.MILLISECONDS
        );
    }

    /**
     * Get or create a pooled channel for the given route target.
     * Returns a PooledManagedChannel whose shutdown() decrements refcount.
     *
     * @param routeTarget The route target string (e.g., context digest or member ID)
     * @return A pooled channel wrapper
     */
    ManagedChannel borrowChannel(String routeTarget) {
        lock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("Channel pool is closed");
            }
            var entry = pool.get(routeTarget);
            if (entry != null && entry.isUnusable()) {
                log.debug("Replacing broken channel for route: {}", routeTarget);
                pool.remove(routeTarget);
                entry.channel.shutdown();
                entry = null;
            }
            if (entry == null) {
                if (pool.size() >= config.maxCachedChannels()) {
                    evictOne();
                }
                log.debug("Creating new cached channel for route: {}", routeTarget);
                entry = new PoolEntry(routeTarget, channelFactory.apply(routeTarget));
                pool.put(routeTarget, entry);
            }
            return entry.borrow();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Scheduled eviction task: remove channels that are idle beyond timeout or unusable.
     * Runs asynchronously on eviction thread.
     */
    private void evictIdleChannels() {
        lock.lock();
        try {
            pool.values().removeIf(entry -> {
                if (entry.isIdle(config.idleTimeout()) || entry.isUnusable()) {
                    log.debug("Evicting cached channel for route: {}", entry.routeTarget);
                    entry.channel.shutdown();
                    return true;
                }
                return false;
            });
        } finally {
            lock.unlock();
        }
    }

    /**
     * Evict one idle channel (oldest last access) to make room for a new entry.
     * Called when pool reaches max size.
     */
    private void evictOne() {
        pool.values()
            .stream()
            .filter(e -> e.refCount <= 0)
            .min((a, b) -> Long.signum(a.lastAccessedNanos - b.lastAccessedNanos))
            .ifPresent(oldest -> {
                log.debug("Evicting oldest idle channel for route: {}", oldest.routeTarget);
                pool.remove(oldest.routeTarget);
                oldest.channel.shutdown();
            });
    }

    /**
     * Close the pool, shutting down all cached channels and stopping eviction.
     */
    @Override
    public void close() {
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            evictor.shutdown();
            pool.values().forEach(entry -> {
                try {
                    entry.channel.shutdown();
                } catch (Exception e) {
                    log.debug("Error closing cached channel for: {}", entry.routeTarget, e);
                }
            });
            pool.clear();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Get the current pool size (for metrics and testing).
     */
    int size() {
        lock.lock();
        try {
            return pool.size();
        } finally {
            lock.unlock();
        }
    }
}
