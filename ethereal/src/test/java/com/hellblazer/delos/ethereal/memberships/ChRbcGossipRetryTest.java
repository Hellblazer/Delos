/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal.memberships;

import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.ethereal.Processor;
import com.hellblazer.delos.ethereal.memberships.comm.Gossiper;
import com.hellblazer.delos.ethereal.memberships.comm.GossiperService;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Status;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * What a partner that fails or does not answer costs the others
 *
 * @author hal.hildebrand
 */
public class ChRbcGossipRetryTest {

    private final List<Long>    sleeps = new ArrayList<>();
    private final Digest        id     = DigestAlgorithm.DEFAULT.getOrigin();
    private final SigningMember self   = mock(SigningMember.class);
    private       ChRbcGossip   gossip;

    @AfterEach
    public void after() {
        if (gossip != null) {
            gossip.stop();
        }
    }

    @Test
    public void aFailedPeerCostsNoSleepByDefault() {
        gossip = new ChRbcGossip(id, self(), List.of(self), mock(Processor.class), mock(Router.class, RETURNS_MOCKS),
                                 null, mock(ScheduledExecutorService.class));
        var peer = failingPeer();

        assertNull(round(peer));

        verify(peer, times(1)).gossip(any());
        assertEquals(List.of(), sleeps);
    }

    @Test
    public void aFailedPeerCostsNoSleepWithTheDefaultConfiguration() {
        gossip = configured(Config.newBuilder());
        var peer = failingPeer();

        assertNull(round(peer));

        verify(peer, times(1)).gossip(any());
        assertEquals(List.of(), sleeps);
    }

    @Test
    public void theConfiguredRetriesAndBackoffAreUsed() {
        gossip = configured(Config.newBuilder().setGossipRetryLimit(2).setGossipBaseBackoffMs(70));
        var peer = failingPeer();

        assertNull(round(peer));

        verify(peer, times(3)).gossip(any());
        assertEquals(List.of(70L, 140L), sleeps);
    }

    /** It takes the call. Two others are to hear from this member all the same, and it again once its call has ended */
    @Test
    @Timeout(60)
    public void aPeerThatDoesNotAnswerIsNotWaitedFor() throws Exception {
        var release = new CountDownLatch(1);
        var turns = new ConcurrentHashMap<Member, AtomicInteger>();
        var peers = Stream.of("one", "two", "silent").map(name -> {
            var member = mock(Member.class);
            when(member.getId()).thenReturn(DigestAlgorithm.DEFAULT.digest(name));
            turns.put(member, new AtomicInteger());
            return member;
        }).toList();
        var silent = peers.getLast();
        @SuppressWarnings("unchecked")
        CommonCommunications<Gossiper, GossiperService> comm = mock(CommonCommunications.class);
        when(comm.connect(any())).thenAnswer(connect -> {
            var to = connect.getArgument(0, Member.class);
            var link = mock(Gossiper.class);
            when(link.getMember()).thenReturn(to);
            when(link.gossip(any())).thenAnswer(_ -> {
                turns.get(to).incrementAndGet();
                if (to == silent) {
                    release.await();
                }
                return Update.getDefaultInstance();
            });
            return link;
        });
        var router = mock(Router.class);
        doReturn(comm).when(router).create(any(), any(), any(), any(), any(), any(), any());
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            gossip = new ChRbcGossip(id, self(), peers, mock(Processor.class), router, null, scheduler);
            gossip.start(Duration.ofMillis(1));
            assertTrue(Utils.waitForCondition(10_000, 5, () -> peers.stream()
                                                                    .filter(p -> p != silent)
                                                                    .allMatch(p -> turns.get(p).get() >= 20)));
            assertEquals(1, turns.get(silent).get());
            release.countDown();
            assertTrue(Utils.waitForCondition(10_000, 5, () -> turns.get(silent).get() >= 5));
        } finally {
            scheduler.shutdownNow();
        }
    }

    /** With each of the others once, and not with itself, though it is one of the members it is given */
    @Test
    @Timeout(60)
    public void aRoundIsATurnWithEachOfTheOthers() {
        var others = Stream.of("one", "two", "three").map(name -> {
            var member = mock(Member.class);
            when(member.getId()).thenReturn(DigestAlgorithm.DEFAULT.digest(name));
            return member;
        }).toList();
        var asked = new CopyOnWriteArrayList<Member>();
        @SuppressWarnings("unchecked")
        CommonCommunications<Gossiper, GossiperService> comm = mock(CommonCommunications.class);
        when(comm.connect(any())).thenAnswer(connect -> {
            asked.add(connect.getArgument(0, Member.class));
            return null;
        });
        var router = mock(Router.class);
        doReturn(comm).when(router).create(any(), any(), any(), any(), any(), any(), any());
        var delays = new CopyOnWriteArrayList<Long>();
        var scheduler = new ScheduledThreadPoolExecutor(1) {
            @Override
            public <V> ScheduledFuture<V> schedule(Callable<V> command, long delay, TimeUnit unit) {
                delays.add(unit.toMicros(delay));
                return super.schedule(command, delay, unit);
            }
        };
        try {
            gossip = new ChRbcGossip(id, self(), Stream.concat(Stream.of(self), others.stream()).toList(),
                                     mock(Processor.class), router, null, scheduler);
            gossip.start(Duration.ofMillis(60));
            assertTrue(Utils.waitForCondition(30_000, 5, () -> asked.size() >= 9));
            for (int round = 0; round < 3; round++) {
                assertEquals(Set.copyOf(others), Set.copyOf(asked.subList(3 * round, 3 * round + 3)));
            }
            // the first is the wait before the gossip starts, and the rounds take 20, 40 and from then on 60 ms
            assertEquals(List.of(6_666L, 6_666L, 6_666L, 13_333L, 13_333L, 13_333L, 20_000L, 20_000L),
                         delays.subList(1, 9));
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    public void theRetryLimitMayBeZeroAndNotLess() {
        var config = Config.newBuilder().setnProc((short) 4);
        assertEquals(0, config.setGossipRetryLimit(0).build().gossipRetryLimit());
        assertThrows(IllegalArgumentException.class, () -> config.setGossipRetryLimit(-1).build());
    }

    private ChRbcGossip configured(Config.Builder config) {
        return new ChRbcGossip(id, self(), List.of(self), mock(Processor.class), mock(Router.class, RETURNS_MOCKS), null,
                               mock(ScheduledExecutorService.class), config.setnProc((short) 4).build());
    }

    private Gossiper failingPeer() {
        var peer = mock(Gossiper.class);
        var member = mock(Member.class);
        when(member.getId()).thenReturn(DigestAlgorithm.DEFAULT.digest("silent"));
        when(peer.getMember()).thenReturn(member);
        when(peer.gossip(any())).thenThrow(Status.NOT_FOUND.asRuntimeException());
        return peer;
    }

    private Object round(Gossiper peer) {
        // the scheduler never runs anything: the round below is the only one
        gossip.start(Duration.ofSeconds(1));
        gossip.setSleeper(sleeps::add);
        return gossip.gossipRound(peer);
    }

    private SigningMember self() {
        when(self.getId()).thenReturn(DigestAlgorithm.DEFAULT.digest("self"));
        return self;
    }
}
