/*
 * Copyright (c) 2020, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.archipelago;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.membership.Member;
import io.grpc.CallCredentials;
import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * The connections of a member to others. With MTLS a connection is expensive to make, so all that this member does with
 * another shares one, and it stays open for the next use.
 * <p>
 * A borrowed connection is not closed until it is released. There is no limit to how many can be borrowed. Of those that
 * are idle the cache closes the least recently used while there are more than the target, but none that was used within
 * the minimum idle time: whoever calls a member more often than that, as gossip does, does not connect each time, also if
 * it calls more members than the target. Connections to the members in {@link #keep(Digest, Collection)} stay open
 * however long they are idle, and do not count.
 * <p>
 * After a member was cut off for a moment, TCP can leave an old connection to it silent for about as long again, up to two
 * minutes, though the member is back. So one on which calls have waited for {@link #SILENCE} without any answer is not lent
 * again.
 * <p>
 * To make a connection here is to make the object. gRPC connects at the first call, or for {@link #keep}, and goes on
 * trying by itself. So a member that cannot be reached shows in the calls, not here.
 *
 * @author hal.hildebrand
 */
public class ServerConnectionCache {

    private final static Logger log = LoggerFactory.getLogger(ServerConnectionCache.class);
    /** The least time between two tries to reach a member again that could not be reached, see reconnect */
    private final static Duration RECONNECT = Duration.ofSeconds(1);
    /** As long as a call of Fireflies waits, which also has a silent connection replaced */
    final static         Duration SILENCE   = Duration.ofSeconds(5);

    private final Map<Member, Connection>      cache   = new HashMap<>();
    private final Clock                        clock;
    private final CallCredentials              credentials;
    private final ServerConnectionFactory      factory;
    /** Those in the cache that are not lent, the least recently used first. Guarded by the lock */
    private final LinkedHashSet<Connection>    idle    = new LinkedHashSet<>();
    /** By who asked for it. Guarded by the lock */
    private final Map<Digest, Set<Member>>     keeping = new HashMap<>();
    private final ReentrantLock                lock    = new ReentrantLock(true);
    private final Digest                       member;
    private final ServerConnectionCacheMetrics metrics;
    private final Duration                     minIdle;
    private final AtomicBoolean                open    = new AtomicBoolean(true);
    /** Not lent again, but still lent. Closed when the last call on them is over. Guarded by the lock */
    private final Set<Connection>              retired = new HashSet<>();
    private final int                          target;
    /** Shut down when this was closed, but calls on them can still be under way. Guarded by the lock */
    private final List<Connection>             closed  = new ArrayList<>();
    /** All that are in keeping. Guarded by the lock */
    private       Set<Member>                  kept    = Set.of();
    /** What this member shows, and what it showed before. Guarded by the lock */
    private       Object                       shown;
    private       Object                       shownBefore;

    public ServerConnectionCache(Digest member, CallCredentials credentials, ServerConnectionFactory factory,
                                 int target, Duration minIdle, Clock clock, ServerConnectionCacheMetrics metrics) {
        assert member != null;
        this.factory = factory;
        this.target = Math.max(target, 1);
        this.minIdle = minIdle;
        this.clock = clock;
        this.metrics = metrics;
        this.member = member;
        this.credentials = credentials;
    }

    public static Builder newBuilder() {
        return new Builder();
    }

    /**
     * @return the connection to the member, which the caller has to release. Null if it cannot be made
     * @throws IllegalStateException if this is closed
     */
    public ManagedServerChannel borrow(Digest context, Member to) {
        if (!open.get()) {
            throw new IllegalStateException("not open on: " + member);
        }
        // Not a failure of the member, which is called as soon as it has said where it is
        if (isNowhere(to)) {
            log.debug("No endpoint yet for: {} on: {}", to.getId(), member);
            if (metrics != null) {
                metrics.recordFailedConnection();
            }
            return null;
        }
        // Asked without the lock
        var endpoint = endpointOf(to);
        var now = identity();
        var distrusted = distrusted(to);
        var connection = lock(() -> {
            if (!open.get()) {
                throw new IllegalStateException("not open on: " + member);
            }
            var identity = latest(now);
            var cached = cache.get(to);
            if (cached != null && isOutdated(cached, endpoint, identity, distrusted)) {
                retire(cached);
                cached = null;
            }
            if (cached == null) {
                cached = new Connection(to, endpoint, identity);
                cache.put(to, cached);
            }
            cached.lend();
            return cached;
        });
        // Also without it, as this can look up a host name. Only those that want this member wait
        if (connection.connect() == null) {
            lock(() -> {
                discard(connection);
                return null;
            });
            if (metrics != null) {
                metrics.recordFailedConnection();
                metrics.incrementFailedOpenConnection();
            }
            return null;
        }
        if (!open.get()) {
            return null; // closed meanwhile, and the connection with it
        }
        connection.reconnect();
        return new ManagedServerChannel(context, connection, credentials);
    }

    /**
     * @return the client, or null if there is no connection to the member
     */
    public <T> T borrow(Digest context, Member to, CreateClientCommunications<T> createFunction) {
        var channel = borrow(context, to);
        return channel == null ? null : createFunction.create(channel);
    }

    public void close() {
        if (!open.compareAndSet(true, false)) {
            return;
        }
        lock(() -> {
            log.info("Closing connection cache on: {}", member);
            closed.addAll(cache.values());
            closed.addAll(retired);
            closed.forEach(Connection::close);
            retired.clear();
            cache.clear();
            idle.clear();
            keeping.clear();
            kept = Set.of();
            return null;
        });
    }

    /**
     * Connect to these members now, and keep the connections open though nobody uses them yet.
     *
     * @param by      - who asks for it. This takes the place of the members it asked for before
     * @param members - none to end it
     */
    public void keep(Digest by, Collection<? extends Member> members) {
        var added = lock(() -> {
            if (!open.get()) {
                return List.<Member>of();
            }
            var before = kept;
            if (members.isEmpty()) {
                keeping.remove(by);
            } else {
                keeping.put(by, Set.copyOf(members));
            }
            var all = new HashSet<Member>();
            keeping.values().forEach(all::addAll);
            kept = all;
            closeIdle();
            return all.stream().filter(m -> !before.contains(m)).toList();
        });
        if (!added.isEmpty()) {
            log.debug("Connecting to: {} members for: {} on: {}", added.size(), by, member);
            Thread.ofVirtual().start(() -> added.forEach(to -> connect(by, to)));
        }
    }

    /** End the calls that were under way when this was closed. Closing leaves them until they are answered */
    void cutOff() {
        lock(() -> {
            closed.forEach(Connection::cutOff);
            closed.clear();
            return null;
        });
    }

    /** Close the least recently used that are more than the target */
    private void closeIdle() {
        if (cache.size() <= target) {
            return;
        }
        var excess = cache.size() - target - kept.stream().filter(cache::containsKey).count();
        var now = Instant.now(clock);
        for (var connections = idle.iterator(); excess > 0 && connections.hasNext(); ) {
            var connection = connections.next();
            if (!connection.lastUsed.plus(minIdle).isBefore(now)) {
                return; // nor were those after it idle for longer
            }
            if (kept.contains(connection.member)) {
                continue;
            }
            log.debug("Closing connection to: {} on: {}", connection.member.getId(), member);
            connections.remove();
            cache.remove(connection.member);
            connection.close();
            excess--;
        }
    }

    private void connect(Digest by, Member to) {
        try {
            var channel = borrow(by, to);
            if (channel != null) {
                try {
                    channel.getState(true);
                } finally {
                    channel.release();
                }
            }
        } catch (IllegalStateException e) {
            log.trace("Closed, not connecting to: {} on: {}", to.getId(), member);
        } catch (Throwable t) {
            log.debug("Cannot connect ahead to: {} on: {}", to.getId(), member, t);
        }
    }

    /** One that could not be made. The next to borrow tries again */
    private void discard(Connection connection) {
        if (cache.get(connection.member) == connection) {
            cache.remove(connection.member);
        }
        retired.remove(connection);
    }

    private String endpointOf(Member to) {
        try {
            return factory.endpointFor(to);
        } catch (Throwable t) {
            log.debug("No endpoint for: {} on: {}", to.getId(), member, t);
            return null;
        }
    }

    /** @return the connection to the member, if its peer is not trusted any more */
    private Connection distrusted(Member to) {
        var cached = lock(() -> cache.get(to));
        try {
            return cached != null && cached.channel != null && factory.isDistrusted(cached.channel) ? cached : null;
        } catch (Throwable t) {
            log.debug("Cannot tell whether to trust the connection to: {} on: {}", to.getId(), member, t);
            return null;
        }
    }

    /** @return the identity, or the one that came after it if another thread has seen that already */
    private Object latest(Object identity) {
        if (identity == null || identity.equals(shownBefore)) {
            return shown;
        }
        if (!identity.equals(shown)) {
            shownBefore = shown;
            shown = identity;
        }
        return identity;
    }

    private Object identity() {
        try {
            return factory.identity();
        } catch (Throwable t) {
            log.debug("Cannot tell the identity on: {}", member, t);
            return null;
        }
    }

    private boolean isNowhere(Member to) {
        try {
            return factory.isNowhere(to);
        } catch (Throwable t) {
            log.debug("Cannot tell the endpoint of: {} on: {}", to.getId(), member, t);
            return false;
        }
    }

    /** @return whether the member is called on another connection from now on */
    private boolean isOutdated(Connection cached, String endpoint, Object identity, Connection distrusted) {
        var to = cached.member.getId();
        if (endpoint != null && cached.endpoint != null && !endpoint.equals(cached.endpoint)) {
            log.info("Moved: {} from: {} to: {} on: {}", to, cached.endpoint, endpoint, member);
            return true;
        }
        if (identity != null && !identity.equals(cached.identity)) {
            log.info("Other keys, so a new connection to: {} on: {}", to, member);
            return true;
        }
        if (cached == distrusted) {
            log.info("The keys were replaced of: {} so a new connection on: {}", to, member);
            return true;
        }
        if (cached.isSilent()) {
            log.info("Silent, so a new connection to: {} on: {}", to, member);
            return true;
        }
        return false;
    }

    private <T> T lock(Supplier<T> supplier) {
        lock.lock();
        try {
            return supplier.get();
        } finally {
            lock.unlock();
        }
    }

    private void release(Connection connection) {
        lock(() -> {
            if (!open.get() || !connection.giveBack()) {
                return null;
            }
            if (retired.remove(connection)) {
                connection.close();
            } else if (cache.get(connection.member) == connection) {
                idle.add(connection);
            }
            closeIdle();
            return null;
        });
    }

    /**
     * The next one to borrow gets a new connection. Those that have borrowed this one go on with it until they release
     * it: a call that fails between two of an exchange would tell them that the member is gone.
     */
    private void retire(Connection connection) {
        cache.remove(connection.member);
        idle.remove(connection);
        if (connection.lent > 0) {
            retired.add(connection);
        } else {
            connection.close();
        }
    }

    @FunctionalInterface
    public interface CreateClientCommunications<Client> {
        Client create(ManagedServerChannel channel);
    }

    public interface ServerConnectionCacheMetrics {

        void recordBorrow();

        void recordChannelOpenDuration(long nanos);

        void recordCloseConnection();

        void incrementCreateConnection();

        void recordFailedConnection();

        void incrementFailedOpenConnection();

        void incrementOpenConnections();

        void decrementOpenConnections();

        void recordRelease();

    }

    public interface ServerConnectionFactory {
        ManagedChannel connectTo(Member to);

        /**
         * Where the member is now. A connection made when it was elsewhere is not used again
         *
         * @return null if not known
         */
        default String endpointFor(Member to) {
            return null;
        }

        /**
         * What this member shows of itself when it connects. A connection made with another one is not used again
         *
         * @return null if that does not change
         */
        default Object identity() {
            return null;
        }

        /**
         * @param channel - from {@link #connectTo(Member)}
         * @return whether its peer is not who it should be any more. Then it is not used again
         */
        default boolean isDistrusted(ManagedChannel channel) {
            return false;
        }

        /** @return whether the member has not said yet where it is. That does not count as a failure to connect */
        default boolean isNowhere(Member to) {
            return false;
        }
    }

    public static class Builder implements Cloneable {
        private Clock                        clock   = Clock.systemUTC();
        private ServerConnectionFactory      factory = null;
        private ServerConnectionCacheMetrics metrics;
        private Duration                     minIdle = Duration.ofSeconds(5);
        private int                          target  = 50;
        private Digest                       member;
        private CallCredentials              credentials;

        public ServerConnectionCache build() {
            return new ServerConnectionCache(member, credentials, factory, target, minIdle, clock, metrics);
        }

        @Override
        public Builder clone() {
            try {
                return (Builder) super.clone();
            } catch (CloneNotSupportedException e) {
                throw new IllegalStateException(e);
            }
        }

        public Clock getClock() {
            return clock;
        }

        public Builder setClock(Clock clock) {
            this.clock = clock;
            return this;
        }

        public CallCredentials getCredentials() {
            return credentials;
        }

        public Builder setCredentials(CallCredentials credentials) {
            this.credentials = credentials;
            return this;
        }

        public ServerConnectionFactory getFactory() {
            return factory;
        }

        public Builder setFactory(ServerConnectionFactory factory) {
            this.factory = factory;
            return this;
        }

        public Digest getMember() {
            return member;
        }

        public Builder setMember(Digest member) {
            this.member = member;
            return this;
        }

        public ServerConnectionCacheMetrics getMetrics() {
            return metrics;
        }

        public Builder setMetrics(ServerConnectionCacheMetrics metrics) {
            this.metrics = metrics;
            return this;
        }

        public Duration getMinIdle() {
            return minIdle;
        }

        /** @param minIdle - a connection used within this time is not closed, however many there are */
        public Builder setMinIdle(Duration minIdle) {
            this.minIdle = minIdle;
            return this;
        }

        public int getTarget() {
            return target;
        }

        /** @param target - with more connections than this, not counting those that are kept, idle ones are closed */
        public Builder setTarget(int target) {
            this.target = target;
            return this;
        }
    }

    private class Connection implements Releasable {
        private final    AtomicBoolean            closed      = new AtomicBoolean();
        private final    ReentrantLock            connecting  = new ReentrantLock();
        private final    Instant                  created     = Instant.now(clock);
        private final    String                   endpoint;
        private final    Object                   identity;
        private final    Member                   member;
        private final    AtomicReference<Instant> reconnected = new AtomicReference<>(Instant.MIN);
        private volatile ManagedChannel           channel;
        private          Instant                  lastUsed; // guarded by the lock of the cache
        private          int                      lent;     // guarded by the lock of the cache
        private          Instant                  silent;   // since when, or null. Guarded by this
        private          int                      waiting;  // calls. Guarded by this
        private volatile boolean                  shut;
        private          boolean                  tried;    // guarded by connecting

        /** @param endpoint - where the member is, or null */
        private Connection(Member member, String endpoint, Object identity) {
            this.member = member;
            this.endpoint = endpoint;
            this.identity = identity;
        }

        @Override
        public synchronized void begins() {
            waiting++;
            if (silent == null) {
                silent = Instant.now(clock);
            }
        }

        @Override
        public synchronized void hears() {
            silent = waiting > 0 ? Instant.now(clock) : null;
        }

        /** After a call without an answer in time it stays silent until there is one to another */
        @Override
        public synchronized void ends(boolean inTime) {
            waiting--;
            if (inTime && waiting == 0) {
                silent = null;
            }
        }

        /** One that is just being made, or cannot be, is left to gRPC, see {@link #reconnect()} */
        private boolean isSilent() {
            synchronized (this) {
                if (silent == null || Instant.now(clock).isBefore(silent.plus(SILENCE))) {
                    return false;
                }
            }
            var made = channel;
            try {
                return made != null && made.getState(false) == ConnectivityState.READY;
            } catch (UnsupportedOperationException e) {
                return false; // not all channels tell
            }
        }

        @Override
        public ManagedChannel getChannel() {
            return channel;
        }

        @Override
        public Digest getFrom() {
            return ServerConnectionCache.this.member;
        }

        @Override
        public Member getMember() {
            return member;
        }

        @Override
        public void release() {
            log.trace("Release connection to: {} on: {}", member.getId(), getFrom());
            ServerConnectionCache.this.release(this);
        }

        @Override
        public void retire() {
            lock(() -> {
                if (cache.get(member) == this) {
                    log.debug("Replacing connection to: {} on: {}", member.getId(), getFrom());
                    ServerConnectionCache.this.retire(this);
                }
                return null;
            });
        }

        @Override
        public ManagedChannel shutdown() {
            log.warn("shutdown() called on pooled channel - delegating to release()");
            release();
            return channel;
        }

        @Override
        public ManagedChannel shutdownNow() {
            log.warn("shutdownNow() called on pooled channel - delegating to release()");
            release();
            return channel;
        }

        /** Calls under way go on. If the channel is just being made, {@link #connect()} finds that this is closed */
        private void close() {
            shut = true;
            var made = channel;
            if (made == null || !closed.compareAndSet(false, true)) {
                return;
            }
            try {
                made.shutdown();
            } catch (Throwable t) {
                log.debug("Error closing connection to: {} on: {}", member.getId(), getFrom(), t);
            }
            if (metrics != null) {
                metrics.decrementOpenConnections();
                metrics.recordCloseConnection();
                metrics.recordChannelOpenDuration(Duration.between(created, Instant.now(clock)).toNanos());
            }
        }

        /** The first to come makes the channel, and the others wait for it. @return null if it could not be made */
        private ManagedChannel connect() {
            connecting.lock();
            try {
                if (tried) {
                    return channel;
                }
                tried = true;
                log.debug("New connection to: {} on: {}", member.getId(), getFrom());
                try {
                    channel = factory.connectTo(member);
                } catch (Throwable t) {
                    log.error("Cannot connect to: {} on: {}", member.getId(), getFrom(), t);
                }
                if (channel == null) {
                    return null;
                }
                if (metrics != null) {
                    metrics.incrementCreateConnection();
                    metrics.incrementOpenConnections();
                }
                if (shut) {
                    close();
                }
                return channel;
            } finally {
                connecting.unlock();
            }
        }

        private void cutOff() {
            var made = channel;
            if (made != null) {
                made.shutdownNow();
            }
        }

        /** @return whether nobody has it any more */
        private boolean giveBack() {
            if (--lent > 0) {
                return false;
            }
            lastUsed = Instant.now(clock);
            if (metrics != null) {
                metrics.recordRelease();
            }
            return true;
        }

        private void lend() {
            if (lent++ > 0) {
                return;
            }
            idle.remove(this);
            if (metrics != null) {
                metrics.recordBorrow();
            }
        }

        /**
         * While a member is gone, gRPC waits longer after each time that it cannot connect, up to two minutes. Until the
         * next time all calls fail at once, though the member may be back. So have it try again now if somebody wants to
         * call the member, but not more than once a second, as there can be many calls in that time.
         */
        private void reconnect() {
            try {
                if (channel.getState(false) != ConnectivityState.TRANSIENT_FAILURE) {
                    return;
                }
            } catch (UnsupportedOperationException e) {
                return; // not all channels tell
            }
            final var now = Instant.now(clock);
            final var last = reconnected.get();
            // A clock that was set back does not keep it from trying
            if ((now.isBefore(last) || !now.isBefore(last.plus(RECONNECT))) && reconnected.compareAndSet(last, now)) {
                log.debug("Connecting again to: {} on: {}", member.getId(), getFrom());
                channel.resetConnectBackoff();
            }
        }
    }
}
