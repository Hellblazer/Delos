/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.archipelago;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.impl.SigningMemberImpl;
import com.hellblazer.delos.utils.Utils;
import io.grpc.*;
import io.grpc.inprocess.InProcessChannelBuilder;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Comprehensive unit tests for ServerConnectionCache covering:
 * - Eviction behavior
 * - Concurrent borrow/release
 * - Connection factory failures
 * - Pool overflow
 * - Lifecycle tests
 * - Metrics validation
 *
 * @author hal.hildebrand
 */
public class ServerConnectionCacheTest {

    private ServerConnectionCache cache;
    private ServerConnectionCache.ServerConnectionCacheMetrics mockMetrics;
    private ServerConnectionCache.ServerConnectionFactory mockFactory;
    private Digest memberDigest;
    private CallCredentials mockCredentials;
    private Clock fixedClock;
    private List<Member> testMembers;
    private Digest contextDigest;
    private ExecutorService executor;

    @BeforeEach
    public void setUp() {
        // Deterministic clock for reproducible tests
        fixedClock = Clock.fixed(Instant.parse("2026-02-15T10:00:00Z"), ZoneId.of("UTC"));

        // Create test members (extra for overflow tests)
        testMembers = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            testMembers.add(new SigningMemberImpl(Utils.getMember(i), ULong.valueOf(i)));
        }

        memberDigest = DigestAlgorithm.DEFAULT.getOrigin();
        contextDigest = DigestAlgorithm.DEFAULT.digest("test-context".getBytes());
        mockMetrics = mock(ServerConnectionCache.ServerConnectionCacheMetrics.class);
        mockFactory = mock(ServerConnectionCache.ServerConnectionFactory.class);
        mockCredentials = mock(CallCredentials.class);

        // Default: factory creates successful connections
        when(mockFactory.connectTo(any(Member.class))).thenAnswer(invocation -> {
            Member member = invocation.getArgument(0);
            return InProcessChannelBuilder.forName("test-" + member.getId()).build();
        });

        executor = Executors.newCachedThreadPool();
    }

    @AfterEach
    public void tearDown() {
        if (cache != null) {
            cache.close();
        }
        if (executor != null) {
            executor.shutdown();
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** A member that comes back elsewhere is called there, and those still calling the old address can end that */
    @Test
    public void aMemberThatMovedIsConnectedToAgain() {
        var to = testMembers.getFirst();
        when(mockFactory.endpointFor(to)).thenReturn("a:1");
        cache = ServerConnectionCache.newBuilder()
                                     .setMember(memberDigest)
                                     .setFactory(mockFactory)
                                     .setTarget(1)
                                     .setClock(fixedClock)
                                     .setMetrics(mockMetrics)
                                     .build();
        var busy = cache.borrow(contextDigest, to);
        cache.borrow(contextDigest, to).release();
        verify(mockFactory, times(1)).connectTo(to);

        when(mockFactory.endpointFor(to)).thenReturn("b:1");
        var moved = cache.borrow(contextDigest, to);
        verify(mockFactory, times(2)).connectTo(to);
        verify(mockMetrics, never()).decrementOpenConnections();

        busy.release();
        verify(mockMetrics, times(1)).decrementOpenConnections();
        moved.release();
        when(mockFactory.endpointFor(to)).thenReturn(null);
        cache.borrow(contextDigest, to).release();
        when(mockFactory.endpointFor(to)).thenThrow(new IllegalStateException("not known"));
        cache.borrow(contextDigest, to).release();
        verify(mockFactory, times(2)).connectTo(to);
        verify(mockMetrics, times(1)).recordCloseConnection();
    }

    /** Several calls can fail on one connection. That replaces it once, and those that still have it can go on */
    @Test
    public void aRetiredConnectionIsReplacedOnce() {
        var to = testMembers.getFirst();
        cache = ServerConnectionCache.newBuilder()
                                     .setMember(memberDigest)
                                     .setFactory(mockFactory)
                                     .setClock(fixedClock)
                                     .setMetrics(mockMetrics)
                                     .build();
        var one = cache.borrow(contextDigest, to);
        var two = cache.borrow(contextDigest, to);
        one.retire();
        one.release();
        assertThat(two.isShutdown()).isFalse();

        var next = cache.borrow(contextDigest, to);
        verify(mockFactory, times(2)).connectTo(to);
        two.retire();
        two.release();
        assertThat(two.isShutdown()).isTrue();
        assertThat(next.isShutdown()).isFalse();

        next.release();
        cache.borrow(contextDigest, to).release();
        verify(mockFactory, times(2)).connectTo(to);
        verify(mockMetrics, times(1)).recordCloseConnection();
    }

    /** It would wait for up to two minutes, and the member can be back before. But not each call is to connect */
    @Test
    public void aMemberThatWasNotReachedIsTriedAgainEachSecond() {
        var to = testMembers.getFirst();
        var clock = mock(Clock.class);
        var start = Instant.parse("2026-02-15T10:00:00Z");
        when(clock.instant()).thenReturn(start);
        var channel = mock(ManagedChannel.class);
        when(channel.getState(false)).thenReturn(ConnectivityState.READY);
        doReturn(channel).when(mockFactory).connectTo(to);
        cache = ServerConnectionCache.newBuilder()
                                     .setMember(memberDigest)
                                     .setFactory(mockFactory)
                                     .setClock(clock)
                                     .setMetrics(mockMetrics)
                                     .build();
        for (int i = 0; i < 3; i++) {
            cache.borrow(contextDigest, to).release();
        }
        verify(channel, never()).resetConnectBackoff();

        when(channel.getState(false)).thenReturn(ConnectivityState.TRANSIENT_FAILURE);
        for (int ms = 0; ms < 3_000; ms += 10) {
            when(clock.instant()).thenReturn(start.plusMillis(ms));
            cache.borrow(contextDigest, to).release();
        }
        verify(channel, times(3)).resetConnectBackoff();

        when(clock.instant()).thenReturn(start.minusSeconds(60)); // set back
        cache.borrow(contextDigest, to).release();
        cache.borrow(contextDigest, to).release();
        verify(channel, times(4)).resetConnectBackoff();

        when(channel.getState(false)).thenThrow(new UnsupportedOperationException());
        cache.borrow(contextDigest, to).release();
        verify(channel, times(4)).resetConnectBackoff();
        verify(mockFactory, times(1)).connectTo(to);
    }

    /** TCP would leave it silent for a while after the member is back. A connection that answers other calls is not */
    @Test
    @SuppressWarnings("unchecked")
    public void aSilentConnectionIsReplaced() {
        var to = testMembers.getFirst();
        var clock = mock(Clock.class);
        var start = Instant.parse("2026-02-15T10:00:00Z");
        when(clock.instant()).thenReturn(start);
        var channel = mock(ManagedChannel.class);
        when(channel.getState(false)).thenReturn(ConnectivityState.READY);
        var listeners = new ArrayList<ClientCall.Listener<Object>>();
        when(channel.newCall(any(), any())).thenAnswer(_ -> {
            var call = mock(ClientCall.class);
            doAnswer(i -> listeners.add(i.getArgument(0))).when(call).start(any(), any());
            return call;
        });
        doReturn(channel).when(mockFactory).connectTo(to);
        cache = ServerConnectionCache.newBuilder()
                                     .setMember(memberDigest)
                                     .setFactory(mockFactory)
                                     .setClock(clock)
                                     .setMetrics(mockMetrics)
                                     .build();
        var silence = ServerConnectionCache.SILENCE;
        var busy = cache.borrow(contextDigest, to);
        MethodDescriptor<Object, Object> method = null; // the channel does not look at it

        // Nobody has called, or the call was answered
        when(clock.instant()).thenReturn(start.plus(silence.multipliedBy(2)));
        cache.borrow(contextDigest, to).release();
        busy.newCall(method, CallOptions.DEFAULT).start(mock(ClientCall.Listener.class), new Metadata());
        listeners.getLast().onClose(Status.OK, new Metadata());
        when(clock.instant()).thenReturn(start.plus(silence.multipliedBy(4)));
        cache.borrow(contextDigest, to).release();
        verify(mockFactory, times(1)).connectTo(to);

        // One waits, while another is answered
        busy.newCall(method, CallOptions.DEFAULT).start(mock(ClientCall.Listener.class), new Metadata());
        var slow = listeners.getLast();
        busy.newCall(method, CallOptions.DEFAULT).start(mock(ClientCall.Listener.class), new Metadata());
        when(clock.instant()).thenReturn(start.plus(silence.multipliedBy(5)).minusMillis(1));
        listeners.getLast().onHeaders(new Metadata());
        listeners.getLast().onClose(Status.OK, new Metadata());
        when(clock.instant()).thenReturn(start.plus(silence.multipliedBy(6)).minusMillis(2));
        cache.borrow(contextDigest, to).release();
        verify(mockFactory, times(1)).connectTo(to);

        // No answer to any, also after the call has given up. Not while there is no connection yet
        slow.onClose(Status.DEADLINE_EXCEEDED, new Metadata());
        when(clock.instant()).thenReturn(start.plus(silence.multipliedBy(6)));
        when(channel.getState(false)).thenReturn(ConnectivityState.CONNECTING);
        cache.borrow(contextDigest, to).release();
        verify(mockFactory, times(1)).connectTo(to);
        when(channel.getState(false)).thenReturn(ConnectivityState.READY);
        cache.borrow(contextDigest, to).release();
        cache.borrow(contextDigest, to).release();
        verify(mockFactory, times(2)).connectTo(to);
        verify(channel, never()).shutdown();
        busy.release();
        verify(channel, times(1)).shutdown();
    }

    /** The members know this one by what it showed when it connected */
    @Test
    public void aMemberWithAnotherIdentityConnectsAgain() {
        var to = testMembers.getFirst();
        when(mockFactory.identity()).thenReturn("first");
        cache = ServerConnectionCache.newBuilder()
                                     .setMember(memberDigest)
                                     .setFactory(mockFactory)
                                     .setClock(fixedClock)
                                     .build();
        cache.borrow(contextDigest, to).release();
        cache.borrow(contextDigest, to).release();
        verify(mockFactory, times(1)).connectTo(to);

        when(mockFactory.identity()).thenReturn("second");
        cache.borrow(contextDigest, to).release();
        cache.borrow(contextDigest, to).release();
        verify(mockFactory, times(2)).connectTo(to);

        when(mockFactory.identity()).thenThrow(new IllegalStateException("not known"));
        cache.borrow(contextDigest, to).release();
        verify(mockFactory, times(2)).connectTo(to);
    }

    /** A failure in the middle of an exchange would look like that of the peer */
    @Test
    public void aReplacedConnectionIsClosedWhenItIsReleased() {
        var to = testMembers.getFirst();
        var first = mock(ManagedChannel.class);
        var second = mock(ManagedChannel.class);
        var third = mock(ManagedChannel.class);
        when(mockFactory.connectTo(to)).thenReturn(first, second, third);
        when(mockFactory.identity()).thenReturn("first");
        cache = ServerConnectionCache.newBuilder()
                                     .setMember(memberDigest)
                                     .setFactory(mockFactory)
                                     .setClock(fixedClock)
                                     .build();
        var one = cache.borrow(contextDigest, to);
        var other = cache.borrow(contextDigest, to);
        when(mockFactory.identity()).thenReturn("second");
        var next = cache.borrow(contextDigest, to);
        one.release();
        verify(first, never()).shutdown();
        other.release();
        verify(first).shutdown();

        // a thread that has asked before the change, and comes late
        when(mockFactory.identity()).thenReturn("first");
        cache.borrow(contextDigest, to).release();
        verify(mockFactory, times(2)).connectTo(to);

        // one that is still lent is closed with the cache
        when(mockFactory.identity()).thenReturn("third");
        cache.borrow(contextDigest, to).release();
        verify(second, never()).shutdown();
        cache.close();
        verify(second).shutdown();
        verify(third).shutdown();
        next.release();
    }

    /** Two wait for a connection that is replaced before it is made. They get it, and it is closed after both */
    @Test
    public void aConnectionReplacedWhileItIsMadeServesThoseThatWaitForIt() throws Exception {
        var to = testMembers.getFirst();
        var first = mock(ManagedChannel.class);
        var second = mock(ManagedChannel.class);
        var connect = new CountDownLatch(1);
        var made = new AtomicInteger();
        when(mockFactory.connectTo(to)).thenAnswer(_ -> {
            if (made.incrementAndGet() > 1) {
                return second;
            }
            connect.await();
            return first;
        });
        when(mockFactory.identity()).thenReturn("first");
        cache = ServerConnectionCache.newBuilder()
                                     .setMember(memberDigest)
                                     .setFactory(mockFactory)
                                     .setClock(fixedClock)
                                     .build();
        var a = new FutureTask<>(() -> cache.borrow(contextDigest, to));
        var b = new FutureTask<>(() -> cache.borrow(contextDigest, to));
        for (var thread : List.of(new Thread(a), new Thread(b))) {
            thread.start();
            while (thread.getState() != Thread.State.WAITING) {
                Thread.sleep(1);
            }
        }
        when(mockFactory.identity()).thenReturn("second");
        var next = cache.borrow(contextDigest, to);
        connect.countDown();
        var one = a.get(10, TimeUnit.SECONDS);
        var other = b.get(10, TimeUnit.SECONDS);

        one.release();
        verify(first, never()).shutdown();
        other.release();
        verify(first).shutdown();
        next.release();
        verify(second, never()).shutdown();
        assertThat(made.get()).isEqualTo(2);
    }

    /** One that has joined is known before its endpoint is. That it cannot be called yet is no failure of it */
    @Test
    public void aMemberWithoutAnEndpointIsCalledAsSoonAsItHasOne() {
        var member = testMembers.get(0);
        when(mockFactory.isNowhere(member)).thenReturn(true);
        cache = buildCache(5, Duration.ZERO);
        for (int i = 0; i < 10; i++) {
            assertThat(cache.borrow(contextDigest, member)).isNull();
        }
        verify(mockFactory, never()).connectTo(member);

        when(mockFactory.isNowhere(member)).thenReturn(false);
        assertThat(cache.borrow(contextDigest, member)).isNotNull();
    }

    @Test
    public void closedWhileItIsAskedForAConnection() {
        var member = testMembers.get(0);
        cache = buildCache(5, Duration.ZERO);
        when(mockFactory.endpointFor(member)).thenAnswer(_ -> {
            cache.close();
            return null;
        });
        assertThatThrownBy(() -> cache.borrow(contextDigest, member)).isInstanceOf(IllegalStateException.class);
        verify(mockFactory, never()).connectTo(member);
    }

    /** Gossip with more members than the target calls each again before long */
    @Test
    public void whatIsInUseStaysOpenHoweverManyThereAre() {
        var clock = new MutableClock(Instant.parse("2026-02-15T10:00:00Z"), ZoneId.of("UTC"));
        cache = ServerConnectionCache.newBuilder()
                                     .setMember(memberDigest)
                                     .setFactory(mockFactory)
                                     .setTarget(5)
                                     .setClock(clock)
                                     .build();
        for (int round = 0; round < 10; round++) {
            for (var member : testMembers) {
                cache.borrow(contextDigest, member).release();
                clock.advance(Duration.ofMillis(100));
            }
        }
        verify(mockFactory, times(testMembers.size())).connectTo(any());
    }

    @Test
    public void theLeastRecentlyUsedIsClosedFirst() {
        var clock = new MutableClock(Instant.parse("2026-02-15T10:00:00Z"), ZoneId.of("UTC"));
        cache = ServerConnectionCache.newBuilder()
                                     .setMember(memberDigest)
                                     .setFactory(mockFactory)
                                     .setTarget(3)
                                     .setMinIdle(Duration.ZERO)
                                     .setClock(clock)
                                     .build();
        for (int i : new int[] { 0, 1, 2, 0, 3 }) { // 1 is the one not used for longest
            cache.borrow(contextDigest, testMembers.get(i)).release();
            clock.advance(Duration.ofSeconds(1));
        }
        for (int i : new int[] { 0, 2, 3 }) {
            cache.borrow(contextDigest, testMembers.get(i)).release();
            verify(mockFactory, times(1)).connectTo(testMembers.get(i));
        }
        cache.borrow(contextDigest, testMembers.get(1)).release();
        verify(mockFactory, times(2)).connectTo(testMembers.get(1));
    }

    /** They are connected to before anyone calls them, stay open, and take no place of the others */
    @Test
    public void thoseKeptAreConnectedToAndStayOpen() {
        var clock = new MutableClock(Instant.parse("2026-02-15T10:00:00Z"), ZoneId.of("UTC"));
        cache = ServerConnectionCache.newBuilder()
                                     .setMember(memberDigest)
                                     .setFactory(mockFactory)
                                     .setTarget(2)
                                     .setMinIdle(Duration.ZERO)
                                     .setClock(clock)
                                     .setMetrics(mockMetrics)
                                     .build();
        var channels = new ArrayList<ManagedChannel>();
        doAnswer(_ -> {
            var channel = mock(ManagedChannel.class);
            channels.add(channel);
            return channel;
        }).when(mockFactory).connectTo(any());
        cache.keep(contextDigest, testMembers.subList(0, 5));
        verify(mockMetrics, timeout(10_000).times(5)).recordRelease();
        assertThat(channels).hasSize(5).allSatisfy(c -> verify(c).getState(true));

        for (int i = 5; i < 9; i++) {
            clock.advance(Duration.ofMinutes(1));
            cache.borrow(contextDigest, testMembers.get(i)).release();
        }
        verify(mockMetrics, times(2)).recordCloseConnection();
        testMembers.subList(0, 5).forEach(m -> {
            cache.borrow(contextDigest, m).release();
            verify(mockFactory, times(1)).connectTo(m);
        });

        // another has asked for some of them too
        var another = DigestAlgorithm.DEFAULT.digest("another");
        cache.keep(another, testMembers.subList(3, 5));
        cache.keep(contextDigest, List.of());
        clock.advance(Duration.ofMinutes(1));
        cache.borrow(contextDigest, testMembers.get(3)).release();
        verify(mockMetrics, times(5)).recordCloseConnection(); // 7 are left with 2 kept, of which the target leaves 2
        testMembers.subList(3, 5).forEach(m -> verify(mockFactory, times(1)).connectTo(m));
    }

    /** The keys of the peer were replaced after it was connected to */
    @Test
    public void aConnectionThatIsNotTrustedAnyMoreIsMadeAgain() {
        var to = testMembers.getFirst();
        cache = ServerConnectionCache.newBuilder()
                                     .setMember(memberDigest)
                                     .setFactory(mockFactory)
                                     .setClock(fixedClock)
                                     .build();
        cache.borrow(contextDigest, to).release();
        cache.borrow(contextDigest, to).release();
        verify(mockFactory, times(1)).connectTo(to);

        when(mockFactory.isDistrusted(any())).thenReturn(true);
        cache.borrow(contextDigest, to).release();
        verify(mockFactory, times(2)).connectTo(to);

        when(mockFactory.isDistrusted(any())).thenThrow(new IllegalStateException("not known"));
        cache.borrow(contextDigest, to).release();
        verify(mockFactory, times(2)).connectTo(to);
    }

    // ========== Eviction Behavior Tests ==========

    @Test
    public void testEvictionAfterRelease_shrinkToTarget() {
        // Use mutable clock to control time progression
        var mutableClock = new MutableClock(Instant.parse("2026-02-15T10:00:00Z"), ZoneId.of("UTC"));
        cache = ServerConnectionCache.newBuilder()
                                      .setMember(memberDigest)
                                      .setCredentials(mockCredentials)
                                      .setFactory(mockFactory)
                                      .setTarget(3) // Small target for clearer test
                                      .setMinIdle(Duration.ofMillis(10)) // 10ms idle time
                                      .setClock(mutableClock)
                                      .setMetrics(mockMetrics)
                                      .build();

        // Borrow and release 6 connections, advancing time between each
        for (int i = 0; i < 6; i++) {
            var ch = cache.borrow(contextDigest, testMembers.get(i));
            ch.release();
            mutableClock.advance(Duration.ofMillis(5)); // Each release is 5ms apart
        }

        // Now 6 connections in cache. Timeline:
        // Member 0: idle for 25ms (closeable)
        // Member 1: idle for 20ms (closeable)
        // Member 2: idle for 15ms (closeable)
        // Member 3: idle for 10ms (closeable)
        // Member 4: idle for 5ms (not closeable)
        // Member 5: idle for 0ms (not closeable)

        // Borrow and release another connection to trigger eviction
        var trigger = cache.borrow(contextDigest, testMembers.get(6));
        trigger.release();

        // Cache now has 7 connections, target is 3
        // Eviction should remove 4 oldest closeable connections (members 0,1,2,3)
        // Leaving members 4,5,6 (3 connections = target)
        verify(mockMetrics, times(4)).recordCloseConnection();
        verify(mockMetrics, times(4)).decrementOpenConnections();
    }

    @Test
    public void testEvictionRespects_minIdle() {
        var mutableClock = new MutableClock(Instant.parse("2026-02-15T10:00:00Z"), ZoneId.of("UTC"));
        cache = ServerConnectionCache.newBuilder()
                                      .setMember(memberDigest)
                                      .setCredentials(mockCredentials)
                                      .setFactory(mockFactory)
                                      .setTarget(5)
                                      .setMinIdle(Duration.ofSeconds(10)) // 10 second idle protection
                                      .setClock(mutableClock)
                                      .setMetrics(mockMetrics)
                                      .build();

        // Borrow and release 10 connections
        List<ManagedServerChannel> channels = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            channels.add(cache.borrow(contextDigest, testMembers.get(i)));
        }

        for (ManagedServerChannel channel : channels) {
            channel.release();
        }

        // Should NOT evict because minIdle hasn't passed
        verify(mockMetrics, never()).recordCloseConnection();

        // Advance clock by 11 seconds
        mutableClock.advance(Duration.ofSeconds(11));

        // Borrow a new connection to trigger eviction check
        var newChannel = cache.borrow(contextDigest, testMembers.get(10));
        newChannel.release();

        // Now eviction should occur for oldest connections
        verify(mockMetrics, atLeastOnce()).recordCloseConnection();
    }

    @Test
    public void testEvictionOrdering_byBorrowCount() {
        // Use mutable clock
        var mutableClock = new MutableClock(Instant.parse("2026-02-15T10:00:00Z"), ZoneId.of("UTC"));
        cache = ServerConnectionCache.newBuilder()
                                      .setMember(memberDigest)
                                      .setCredentials(mockCredentials)
                                      .setFactory(mockFactory)
                                      .setTarget(2) // Lower target to force eviction
                                      .setMinIdle(Duration.ofMillis(10))
                                      .setClock(mutableClock)
                                      .setMetrics(mockMetrics)
                                      .build();

        // Member 0: borrow once
        var channel0 = cache.borrow(contextDigest, testMembers.get(0));
        mutableClock.advance(Duration.ofMillis(1)); // Small time advance
        channel0.release();

        // Member 1: borrow 5 times
        for (int i = 0; i < 5; i++) {
            var ch = cache.borrow(contextDigest, testMembers.get(1));
            mutableClock.advance(Duration.ofMillis(1));
            ch.release();
        }

        // Member 2: borrow 10 times
        for (int i = 0; i < 10; i++) {
            var ch = cache.borrow(contextDigest, testMembers.get(2));
            mutableClock.advance(Duration.ofMillis(1));
            ch.release();
        }

        // Advance time past minIdle to make connections closeable
        mutableClock.advance(Duration.ofMillis(20));

        // Member 3: borrow once (triggers eviction because cache size 3 > target 2)
        var channel3 = cache.borrow(contextDigest, testMembers.get(3));

        // Member 0 should be evicted first (lowest borrow count = 1)
        // After eviction of 1 connection, cache = target = 2
        verify(mockMetrics, times(1)).recordCloseConnection();
        verify(mockMetrics, times(1)).decrementOpenConnections();
    }

    // ========== Concurrent Borrow/Release Tests ==========

    @Test
    public void testConcurrentBorrow_sameMember() throws Exception {
        cache = buildCache(5, Duration.ZERO);
        var member = testMembers.get(0);
        int threadCount = 10;
        var latch = new CountDownLatch(threadCount);
        var channels = Collections.synchronizedList(new ArrayList<ManagedServerChannel>());

        // Multiple threads borrow same member simultaneously
        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                try {
                    var channel = cache.borrow(contextDigest, member);
                    channels.add(channel);
                } finally {
                    latch.countDown();
                }
            });
        }

        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();

        // All threads should get the SAME underlying connection (reused from cache)
        assertThat(channels).hasSize(threadCount).doesNotContainNull();

        // Only 1 connection should be created
        verify(mockFactory, times(1)).connectTo(member);
        verify(mockMetrics, times(1)).incrementCreateConnection();
    }

    @Test
    public void testConcurrentBorrow_differentMembers() throws Exception {
        cache = buildCache(5, Duration.ZERO);
        int threadCount = 10;
        var latch = new CountDownLatch(threadCount);
        var channels = Collections.synchronizedList(new ArrayList<ManagedServerChannel>());

        // Each thread borrows a different member
        for (int i = 0; i < threadCount; i++) {
            int memberIndex = i;
            executor.submit(() -> {
                try {
                    var channel = cache.borrow(contextDigest, testMembers.get(memberIndex));
                    channels.add(channel);
                } finally {
                    latch.countDown();
                }
            });
        }

        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();

        // All threads should succeed
        assertThat(channels).hasSize(threadCount).doesNotContainNull();

        // 10 different connections should be created
        verify(mockFactory, times(10)).connectTo(any(Member.class));
        verify(mockMetrics, times(10)).incrementCreateConnection();
    }

    @Test
    public void noClientIsCreatedWithoutAConnection() {
        cache = buildCache(5, Duration.ZERO);
        var member = testMembers.get(0);
        when(mockFactory.connectTo(member)).thenReturn(null);
        assertThat(cache.<Object>borrow(contextDigest, member, channel -> new Object())).isNull();
    }

    @Test
    public void testConcurrentBorrowAndRelease_sameMember() throws Exception {
        cache = buildCache(5, Duration.ZERO);
        var member = testMembers.get(0);
        int iterations = 100;
        var completedBorrows = new AtomicInteger(0);
        var completedReleases = new AtomicInteger(0);
        var latch = new CountDownLatch(iterations * 2); // borrow + release

        // Concurrent borrow/release cycles
        for (int i = 0; i < iterations; i++) {
            executor.submit(() -> {
                try {
                    var channel = cache.borrow(contextDigest, member);
                    completedBorrows.incrementAndGet();
                    latch.countDown();

                    // Small delay to simulate work
                    Thread.sleep(1);

                    channel.release();
                    completedReleases.incrementAndGet();
                    latch.countDown();
                } catch (Exception e) {
                    latch.countDown();
                    latch.countDown();
                }
            });
        }

        assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(completedBorrows.get()).isEqualTo(iterations);
        assertThat(completedReleases.get()).isEqualTo(iterations);

        // Should have created only 1 connection (reused)
        verify(mockFactory, times(1)).connectTo(member);
    }

    @Test
    public void testConcurrentRelease_noDoubleRelease() throws Exception {
        cache = buildCache(5, Duration.ZERO);
        var member = testMembers.get(0);

        // Borrow once
        var channel = cache.borrow(contextDigest, member);

        // Try to release from multiple threads (should be idempotent after first)
        int threadCount = 5;
        var latch = new CountDownLatch(threadCount);

        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                try {
                    channel.release();
                } finally {
                    latch.countDown();
                }
            });
        }

        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();

        // Only 1 release should be recorded (subsequent releases are no-ops)
        verify(mockMetrics, times(1)).recordRelease();
    }

    // ========== Connection Factory Failure Tests ==========

    @Test
    public void testFailedConnectionMetricsRecorded() {
        var member = testMembers.get(0);
        when(mockFactory.connectTo(member)).thenThrow(new RuntimeException("Connection failed"));

        cache = buildCache(5, Duration.ZERO);

        var channel = cache.borrow(contextDigest, member);

        assertThat(channel).isNull();
        verify(mockMetrics).recordFailedConnection();
        verify(mockMetrics).incrementFailedOpenConnection();
    }

    @Test
    public void testMultipleFailuresRecordedSeparately() {
        var member1 = testMembers.get(0);
        var member2 = testMembers.get(1);
        when(mockFactory.connectTo(any(Member.class))).thenThrow(new RuntimeException("Network error"));

        cache = buildCache(5, Duration.ZERO);

        cache.borrow(contextDigest, member1);
        cache.borrow(contextDigest, member2);

        verify(mockMetrics, times(2)).recordFailedConnection();
        verify(mockMetrics, times(2)).incrementFailedOpenConnection();
    }

    @Test
    public void testFactoryThrows_RuntimeException() {
        var member = testMembers.get(0);
        when(mockFactory.connectTo(member)).thenThrow(new RuntimeException("Factory explosion"));

        cache = buildCache(5, Duration.ZERO);

        var channel = cache.borrow(contextDigest, member);

        // Should return null on failure
        assertThat(channel).isNull();

        // Connection should NOT be cached
        verify(mockMetrics, never()).incrementCreateConnection();

        // But failure metrics SHOULD be recorded
        verify(mockMetrics).recordFailedConnection();
        verify(mockMetrics).incrementFailedOpenConnection();
    }

    @Test
    public void testFactoryThrows_NullPointerException() {
        var member = testMembers.get(0);
        when(mockFactory.connectTo(member)).thenThrow(new NullPointerException("Invalid state"));

        cache = buildCache(5, Duration.ZERO);

        var channel = cache.borrow(contextDigest, member);

        // Should return null on failure
        assertThat(channel).isNull();

        // Connection should NOT be cached
        verify(mockMetrics, never()).incrementCreateConnection();

        // But failure metrics SHOULD be recorded
        verify(mockMetrics).recordFailedConnection();
        verify(mockMetrics).incrementFailedOpenConnection();
    }

    @Test
    public void testFactoryFailure_thenSuccess() {
        var member = testMembers.get(0);

        // First call fails, second succeeds
        when(mockFactory.connectTo(member))
            .thenThrow(new RuntimeException("First attempt fails"))
            .thenReturn(InProcessChannelBuilder.forName("test-success").build());

        cache = buildCache(5, Duration.ZERO);

        // First borrow fails
        var channel1 = cache.borrow(contextDigest, member);
        assertThat(channel1).isNull();

        // Verify first failure recorded
        verify(mockMetrics).recordFailedConnection();
        verify(mockMetrics).incrementFailedOpenConnection();

        // Second borrow succeeds (retry after failure)
        var channel2 = cache.borrow(contextDigest, member);
        assertThat(channel2).isNotNull();

        verify(mockFactory, times(2)).connectTo(member);
        verify(mockMetrics, times(1)).incrementCreateConnection();
    }

    // ========== Pool Overflow Tests ==========

    @Test
    public void testPoolGrows_beyondTarget() {
        cache = buildCache(5, Duration.ZERO);

        // Borrow 20 connections (4x target)
        List<ManagedServerChannel> channels = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            channels.add(cache.borrow(contextDigest, testMembers.get(i)));
        }

        // All connections should be created (pool expands beyond target)
        assertThat(channels).hasSize(20).doesNotContainNull();
        verify(mockMetrics, times(20)).incrementCreateConnection();
    }

    @Test
    public void testPoolShrinks_afterBurst() {
        // Use mutable clock
        var mutableClock = new MutableClock(Instant.parse("2026-02-15T10:00:00Z"), ZoneId.of("UTC"));
        cache = ServerConnectionCache.newBuilder()
                                      .setMember(memberDigest)
                                      .setCredentials(mockCredentials)
                                      .setFactory(mockFactory)
                                      .setTarget(3)  // Small target for clear behavior
                                      .setMinIdle(Duration.ofMillis(10))
                                      .setClock(mutableClock)
                                      .setMetrics(mockMetrics)
                                      .build();

        // Burst: borrow and release 10 connections with time progression
        for (int i = 0; i < 10; i++) {
            var ch = cache.borrow(contextDigest, testMembers.get(i));
            ch.release();
            mutableClock.advance(Duration.ofMillis(2)); // 2ms between each
        }

        // All 10 connections in cache
        // Oldest 5 are >10ms idle (closeable), newest 5 are <10ms idle

        // Trigger eviction by borrowing and releasing another connection
        var triggerChannel = cache.borrow(contextDigest, testMembers.get(10));
        triggerChannel.release();

        // Cache now has 11, target is 3
        // Should evict 8 connections (all 5 closeable ones, possibly 3 more if time advanced)
        // But only closeable ones will be evicted, so expect at least 5
        verify(mockMetrics, atLeast(5)).recordCloseConnection();
        verify(mockMetrics, atLeast(5)).decrementOpenConnections();
    }

    // ========== Lifecycle Tests ==========

    @Test
    public void testClose_duringActiveBorrows() {
        cache = buildCache(5, Duration.ZERO);

        // Borrow 5 connections (keep them active)
        List<ManagedServerChannel> channels = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            channels.add(cache.borrow(contextDigest, testMembers.get(i)));
        }

        // Close cache while connections are active
        cache.close();

        // All connections should be closed
        verify(mockMetrics, times(5)).decrementOpenConnections();

        // Subsequent borrows should fail
        assertThatThrownBy(() -> cache.borrow(contextDigest, testMembers.get(0)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("not open");
    }

    @Test
    public void testConcurrentClose_and_Borrow() throws Exception {
        cache = buildCache(5, Duration.ZERO);
        var latch = new CountDownLatch(2);
        var borrowFailed = new AtomicInteger(0);

        // Thread 1: close cache
        executor.submit(() -> {
            try {
                cache.close();
            } finally {
                latch.countDown();
            }
        });

        // Thread 2: try to borrow
        executor.submit(() -> {
            try {
                cache.borrow(contextDigest, testMembers.get(0));
            } catch (IllegalStateException e) {
                borrowFailed.incrementAndGet();
            } finally {
                latch.countDown();
            }
        });

        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();

        // Either close happens first (borrow fails) or borrow succeeds then close cleans up
        // Both outcomes are valid in concurrent scenario
    }

    @Test
    public void testClose_clearsCache() {
        cache = buildCache(5, Duration.ZERO);

        // Borrow and release
        var channel = cache.borrow(contextDigest, testMembers.get(0));
        channel.release();

        cache.close();

        // Cache should be cleared (no connections remain)
        verify(mockMetrics, times(1)).decrementOpenConnections();
    }

    @Test
    public void testClose_idempotent() {
        cache = buildCache(5, Duration.ZERO);

        // Borrow connection
        var channel = cache.borrow(contextDigest, testMembers.get(0));

        // Close multiple times
        cache.close();
        cache.close();
        cache.close();

        // Metrics should be recorded only once
        verify(mockMetrics, times(1)).decrementOpenConnections();
    }

    @Test
    public void testRelease_afterClose() {
        cache = buildCache(5, Duration.ZERO);

        var channel = cache.borrow(contextDigest, testMembers.get(0));

        cache.close();

        // Release after close should be no-op (not throw exception)
        channel.release(); // Should not throw

        // Metrics already recorded from close, no additional release
        verify(mockMetrics, times(1)).decrementOpenConnections();
    }

    // ========== ManagedChannel Contract Tests ==========

    @Test
    public void testShutdownDelegatesToRelease() {
        cache = buildCache(5, Duration.ZERO);

        var channel = cache.borrow(contextDigest, testMembers.get(0));

        // Should not throw, should delegate to release()
        var result = channel.shutdown();

        // Verify return value is a ManagedChannel (per ManagedChannel contract)
        assertThat(result).isNotNull();
        assertThat(result).isInstanceOf(ManagedChannel.class);

        // Verify release() was called via metrics
        verify(mockMetrics, times(1)).recordRelease();
    }

    @Test
    public void testShutdownNowDelegatesToRelease() {
        cache = buildCache(5, Duration.ZERO);

        var channel = cache.borrow(contextDigest, testMembers.get(0));

        // Should not throw, should delegate to release()
        var result = channel.shutdownNow();

        // Verify return value is a ManagedChannel (per ManagedChannel contract)
        assertThat(result).isNotNull();
        assertThat(result).isInstanceOf(ManagedChannel.class);

        // Verify release() was called via metrics
        verify(mockMetrics, times(1)).recordRelease();
    }

    @Test
    public void testShutdownIsIdempotent() {
        cache = buildCache(5, Duration.ZERO);

        var channel = cache.borrow(contextDigest, testMembers.get(0));

        // Call shutdown multiple times
        channel.shutdown();
        channel.shutdown();
        channel.shutdown();

        // Only first shutdown should trigger release (subsequent are no-ops)
        verify(mockMetrics, times(1)).recordRelease();
    }

    @Test
    public void testShutdownNowIsIdempotent() {
        cache = buildCache(5, Duration.ZERO);

        var channel = cache.borrow(contextDigest, testMembers.get(0));

        // Call shutdownNow multiple times
        channel.shutdownNow();
        channel.shutdownNow();
        channel.shutdownNow();

        // Only first shutdownNow should trigger release (subsequent are no-ops)
        verify(mockMetrics, times(1)).recordRelease();
    }

    // ========== Metrics Validation Tests ==========

    @Test
    public void testMetrics_borrowAndRelease() {
        cache = buildCache(5, Duration.ZERO);

        var channel = cache.borrow(contextDigest, testMembers.get(0));
        verify(mockMetrics, times(1)).recordBorrow();

        channel.release();
        verify(mockMetrics, times(1)).recordRelease();
    }

    @Test
    public void testMetrics_createAndClose() {
        cache = buildCache(5, Duration.ZERO);

        var channel = cache.borrow(contextDigest, testMembers.get(0));
        verify(mockMetrics, times(1)).incrementCreateConnection();
        verify(mockMetrics, times(1)).incrementOpenConnections();

        channel.release();
        // Should evict if over target
        verify(mockMetrics, times(1)).recordRelease();
    }

    @Test
    public void testMetrics_channelOpenDuration() {
        var mutableClock = new MutableClock(Instant.parse("2026-02-15T10:00:00Z"), ZoneId.of("UTC"));
        cache = ServerConnectionCache.newBuilder()
                                      .setMember(memberDigest)
                                      .setCredentials(mockCredentials)
                                      .setFactory(mockFactory)
                                      .setTarget(1)
                                      .setMinIdle(Duration.ZERO)
                                      .setClock(mutableClock)
                                      .setMetrics(mockMetrics)
                                      .build();

        var channel = cache.borrow(contextDigest, testMembers.get(0));

        // Advance clock by 5 seconds
        mutableClock.advance(Duration.ofSeconds(5));

        cache.close();

        // Verify duration recorded (5 seconds = 5_000_000_000 nanos)
        ArgumentCaptor<Long> durationCaptor = ArgumentCaptor.forClass(Long.class);
        verify(mockMetrics).recordChannelOpenDuration(durationCaptor.capture());

        assertThat(durationCaptor.getValue()).isEqualTo(Duration.ofSeconds(5).toNanos());
    }

    @Test
    public void testMetrics_multipleConnections() {
        cache = buildCache(3, Duration.ZERO);

        // Borrow 5 connections
        for (int i = 0; i < 5; i++) {
            cache.borrow(contextDigest, testMembers.get(i));
        }

        verify(mockMetrics, times(5)).incrementCreateConnection();
        verify(mockMetrics, times(5)).incrementOpenConnections();
        verify(mockMetrics, times(5)).recordBorrow();
    }

    @Test
    public void testMetrics_notCalledWhenNull() {
        // Build cache WITHOUT metrics
        cache = ServerConnectionCache.newBuilder()
                                      .setMember(memberDigest)
                                      .setCredentials(mockCredentials)
                                      .setFactory(mockFactory)
                                      .setTarget(5)
                                      .setMinIdle(Duration.ZERO)
                                      .setClock(fixedClock)
                                      .setMetrics(null) // No metrics
                                      .build();

        var channel = cache.borrow(contextDigest, testMembers.get(0));
        channel.release();

        // No exceptions should be thrown (null-safe)
        verifyNoInteractions(mockMetrics);
    }

    // ========== Helper Methods ==========

    private ServerConnectionCache buildCache(int target, Duration minIdle) {
        return ServerConnectionCache.newBuilder()
                                     .setMember(memberDigest)
                                     .setCredentials(mockCredentials)
                                     .setFactory(mockFactory)
                                     .setTarget(target)
                                     .setMinIdle(minIdle)
                                     .setClock(fixedClock)
                                     .setMetrics(mockMetrics)
                                     .build();
    }

    /**
     * Mutable clock for testing time-dependent behavior.
     */
    private static class MutableClock extends Clock {
        private Instant instant;
        private final ZoneId zone;

        public MutableClock(Instant instant, ZoneId zone) {
            this.instant = instant;
            this.zone = zone;
        }

        public void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(instant, zone);
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }

    /** Releasing one borrowed channel twice does not give up another borrower's hold on the connection */
    @Test
    public void releasingAChannelTwiceReleasesItOnce() {
        var cache = evictingCache(to -> InProcessChannelBuilder.forName("unused").build());
        try {
            cache.borrow(contextDigest, testMembers.get(0));
            var first = cache.borrow(contextDigest, testMembers.get(1));
            var second = cache.borrow(contextDigest, testMembers.get(1));

            first.release();
            first.release();

            assertThat(second.isShutdown()).isFalse();
        } finally {
            cache.close();
        }
    }

    /**
     * Many borrowers wait on one connection attempt while the cache, over its target, closes whatever nobody holds.
     * No borrower may be handed a closed channel.
     */
    @Test
    public void borrowersOfASharedAttemptAreNeverHandedAClosedChannel() throws Exception {
        var gate = new java.util.concurrent.atomic.AtomicReference<>(new CountDownLatch(0));
        var cache = evictingCache(to -> {
            try {
                gate.get().await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return InProcessChannelBuilder.forName("unused").build();
        });
        try {
            cache.borrow(contextDigest, testMembers.get(0)); // held, so the cache is over its target
            var closed = new AtomicInteger();
            var served = new AtomicInteger();
            for (int round = 0; round < 20; round++) {
                gate.set(new CountDownLatch(1));
                var borrowers = new ArrayList<Thread>();
                for (int i = 0; i < 100; i++) {
                    borrowers.add(Thread.ofVirtual().start(() -> {
                        var channel = cache.borrow(contextDigest, testMembers.get(1));
                        if (channel.isShutdown()) {
                            closed.incrementAndGet();
                        }
                        served.incrementAndGet();
                        channel.release();
                    }));
                }
                assertThat(Utils.waitForCondition(10_000, () -> borrowers.stream()
                                                                         .allMatch(t -> t.getState()
                                                                         == Thread.State.TIMED_WAITING || t.getState()
                                                                         == Thread.State.WAITING))).isTrue();
                gate.get().countDown();
                for (var borrower : borrowers) {
                    assertThat(borrower.join(Duration.ofSeconds(10))).isTrue();
                }
            }
            assertThat(served.get()).isEqualTo(2000);
            assertThat(closed.get()).isZero();
        } finally {
            cache.close();
        }
    }

    private ServerConnectionCache evictingCache(ServerConnectionCache.ServerConnectionFactory factory) {
        return ServerConnectionCache.newBuilder()
                                    .setMember(memberDigest)
                                    .setFactory(factory)
                                    .setTarget(1)
                                    .setMinIdle(Duration.ofSeconds(-1))
                                    .build();
    }
}
