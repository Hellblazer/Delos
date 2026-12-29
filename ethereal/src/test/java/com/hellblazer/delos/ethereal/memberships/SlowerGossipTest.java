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
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.Have;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.SignedCommit;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Rounds of gossip get longer while they find nothing, and are short again once something was lost. In most of these
 * there is one other member, so each turn is a round.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class SlowerGossipTest {
    private static final Update HAVES = Update.newBuilder()
                                              .addMissings(Missing.newBuilder().setHaves(Have.newBuilder().setEpoch(1)))
                                              .build();
    private static final Update VOTES = Update.newBuilder()
                                              .addMissings(
                                              Missing.newBuilder().addCommits(SignedCommit.getDefaultInstance()))
                                              .build();

    private final Processor                   processor = mock(Processor.class);
    private final List<Long>                  rounds    = new CopyOnWriteArrayList<>(); // in ms, the first is the wait before
    private final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1) {
        @Override
        public <V> ScheduledFuture<V> schedule(Callable<V> command, long delay, TimeUnit unit) {
            rounds.add(unit.toMillis(delay));
            return super.schedule(command, delay, unit);
        }
    };
    private final List<Member>                asked     = new CopyOnWriteArrayList<>();
    private       ChRbcGossip                 gossip;
    private       Gossiper                    link;
    private final List<Member>                members   = new ArrayList<>(); // this one first

    private CommonCommunications<Gossiper, GossiperService> comm;
    private       int                         others    = 1;
    private       Duration                    slowest   = Duration.ofMillis(16);

    @AfterEach
    public void after() {
        gossip.stop();
        scheduler.shutdownNow();
    }

    @Test
    public void longerWhileNothingIsFound() {
        start(HAVES, false);
        eventually(6);
        assertEquals(List.of(2L, 4L, 8L, 16L, 16L), rounds.subList(1, 6));
    }

    @Test
    public void shortAgainOnceSomethingWasLost() {
        start(HAVES, false);
        eventually(6);
        var told = ArgumentCaptor.forClass(Runnable.class);
        verify(processor).whenLacking(told.capture());
        var before = rounds.size();
        told.getValue().run();
        eventually(before + 6);
        var after = rounds.subList(before, before + 6);
        var first = after.indexOf(2L);
        assertTrue(first == 0 || first == 1, "the next round is not short: " + after);
        assertEquals(List.of(4L, 8L, 16L), after.subList(first + 1, first + 4));
    }

    /** What another lacked may be lacking at more of them. A turn has 100 ms to find it before the next */
    @Test
    public void shortWhileAnotherIsSentWhatItLacks() {
        slowest = Duration.ofMillis(800);
        create(VOTES, false);
        gossip.start(Duration.ofMillis(100));
        eventually(12);
        // now and then a turn may take longer
        assertTrue(rounds.subList(1, 12).stream().filter(r -> r == 100L).count() >= 6, "rounds: " + rounds);
        assertTrue(rounds.stream().allMatch(r -> r < 800), "rounds: " + rounds);
    }

    /** The rest of a round goes fast once something was lost, and each still has its turn in it */
    @Test
    public void theRestOfARoundIsShortened() {
        others = 4;
        slowest = Duration.ofMillis(1600);
        create(HAVES, false);
        gossip.start(Duration.ofMillis(100));
        assertTrue(Utils.waitForCondition(20_000, 1, () -> gossip.round().toMillis() == 1600));
        var told = ArgumentCaptor.forClass(Runnable.class);
        verify(processor).whenLacking(told.capture());
        // the first turn of the round has been had, and the next is 400 ms later
        var before = rounds.size();
        told.getValue().run();
        eventually(before + 7);
        assertEquals(List.of(25L, 25L, 25L, 25L, 25L, 25L, 25L), rounds.subList(before, before + 7));
        var turns = List.copyOf(asked);
        for (int i = 0; i + others <= turns.size(); i += others) {
            assertEquals(others, Set.copyOf(turns.subList(i, i + others)).size());
        }
    }

    /** It is not a reason for the others to go on at full speed for as long as one of them is down */
    @Test
    public void longerAlsoWhileOneIsDown() {
        start(HAVES, true);
        eventually(6);
        assertEquals(List.of(2L, 4L, 8L, 16L, 16L), rounds.subList(1, 6));
    }

    /** Consensus makes the first unit when it starts, and that is before the gossip does */
    @Test
    public void hearsOfWhatIsMadeBeforeItStarts() {
        create(HAVES, false);
        verify(processor).whenNews(any());
    }

    /** One that is behind does not wait for its next turn while it gets on, also if an exchange came too soon */
    @Test
    public void goesOnWithOneThatIsAhead() {
        create(HAVES, false);
        when(processor.isAhead(any())).thenReturn(true, true, true, true, false);
        when(processor.progress()).thenReturn(3L, 6L, 6L, 6L, 9L);
        gossip.start(Duration.ofSeconds(10));
        // one of the rounds is the wait before the first, so that turns alone are always fewer
        assertTrue(Utils.waitForCondition(5_000, 1, () -> exchanges(link) >= rounds.size() + 2),
                   "exchanges: " + exchanges(link) + " turns: " + rounds.size());
        verify(processor, atLeast(4)).update(any(), any());
    }

    @Test
    public void doesNotGoOnWithOneThatIsNotAhead() {
        create(HAVES, false);
        when(link.gossip(any())).thenReturn(VOTES);
        gossip.start(Duration.ofMillis(2));
        eventually(6);
        assertTrue(exchanges(link) <= rounds.size(), "exchanges: " + exchanges(link) + " turns: " + rounds.size());
    }

    /** One that only says it is ahead is asked a few times out of turn, and not again after each turn */
    @Test
    public void givesUpWithoutProgress() {
        others = 3;
        create(HAVES, false);
        when(link.gossip(any())).thenReturn(VOTES);
        when(processor.isAhead(any())).thenReturn(true);
        gossip.start(Duration.ofMillis(16));
        assertTrue(Utils.waitForCondition(20_000, 1, () -> asked.size() >= rounds.size() + 8), "none out of turn");
        eventually(200);
        assertTrue(outOfTurn() <= 3 * 4, "asked out of turn: " + outOfTurn());
    }

    /** Whoever brought the units, so that one that merely says it is ahead costs no more than that for them */
    @Test
    public void asksAgainAfterThreeMoreUnits() {
        others = 3;
        create(HAVES, false);
        var progress = new AtomicLong();
        when(processor.isAhead(any())).thenReturn(true);
        when(processor.progress()).thenAnswer(_ -> progress.get());
        gossip.start(Duration.ofMillis(16));
        eventually(60);
        var before = outOfTurn();
        progress.set(2);
        eventually(rounds.size() + 60);
        assertTrue(outOfTurn() <= before + 1, "asked after two units: " + before + " then: " + outOfTurn());
        progress.set(3);
        eventually(rounds.size() + 60);
        assertTrue(outOfTurn() >= before + 8, "not asked after three units: " + before + " then: " + outOfTurn());
        assertTrue(outOfTurn() <= before + 3 * 4 + 1, "asked too often: " + before + " then: " + outOfTurn());
    }

    /** Each turn begins once the one after it is scheduled, and the first of the rounds is the wait before all */
    private int outOfTurn() {
        var so = asked.size();
        return so - (rounds.size() - 1);
    }

    /** One that is slow and brings nothing does not take the time of the others, also while this member gets on */
    @Test
    public void aSlowOneDoesNotHoldItUp() {
        others = 3;
        create(HAVES, false);
        var slow = mock(Gossiper.class);
        when(slow.getMember()).thenReturn(members.get(1));
        when(slow.gossip(any())).thenAnswer(_ -> {
            Thread.sleep(50);
            return HAVES;
        });
        when(comm.connect(members.get(1))).thenReturn(slow);
        when(processor.isAhead(any())).thenReturn(true);
        when(processor.progress()).thenAnswer(_ -> System.nanoTime() / 10_000_000);
        slowest = Duration.ofSeconds(1);
        gossip.start(Duration.ofSeconds(1));
        assertTrue(Utils.waitForCondition(20_000, 1, () -> exchanges(slow) >= 20));
        assertTrue(exchanges(link) >= 2 * exchanges(slow), "others: " + exchanges(link) + " slow: " + exchanges(slow));
    }

    /** It can take the votes of more than one to get on, when each has only its own left */
    @Test
    public void takesTurnsWithThoseThatAreAhead() {
        others = 2;
        create(HAVES, false);
        when(processor.isAhead(any())).thenReturn(true);
        when(processor.progress()).thenAnswer(_ -> {
            var turns = List.copyOf(asked);
            return IntStream.range(1, turns.size()).filter(i -> turns.get(i) != turns.get(i - 1)).count();
        });
        gossip.start(Duration.ofMillis(2_000));
        assertTrue(Utils.waitForCondition(20_000, 1, () -> asked.size() > 300), "turns: " + asked.size());
    }

    /** One that does not answer holds up its own exchange, and not those with the others */
    @Test
    public void goesOnWhileOneDoesNotAnswer() {
        others = 3;
        create(HAVES, false);
        var silent = mock(Gossiper.class);
        when(silent.getMember()).thenReturn(members.get(1));
        var ends = new CountDownLatch(1);
        when(silent.gossip(any())).thenReturn(HAVES).thenAnswer(_ -> {
            ends.await();
            return HAVES;
        });
        when(comm.connect(members.get(1))).thenReturn(silent);
        var progress = new AtomicLong();
        when(processor.isAhead(any())).thenReturn(true);
        when(processor.progress()).thenAnswer(_ -> progress.get());
        when(link.gossip(any())).thenAnswer(_ -> {
            if (exchanges(silent) > 1) {
                progress.incrementAndGet();
            }
            return HAVES;
        });
        gossip.start(Duration.ofMillis(100));
        try {
            assertTrue(Utils.waitForCondition(20_000, 1, () -> progress.get() > 500), "progress: " + progress);
        } finally {
            ends.countDown();
        }
    }

    private static long exchanges(Gossiper link) {
        return mockingDetails(link).getInvocations().stream().filter(i -> i.getMethod().getName().equals("gossip")).count();
    }

    private void start(Update toSend, boolean down) {
        create(toSend, down);
        gossip.start(Duration.ofMillis(2));
    }

    @SuppressWarnings("unchecked")
    private void create(Update toSend, boolean down) {
        when(processor.gossip(any(Digest.class))).thenReturn(Gossip.getDefaultInstance());
        when(processor.update(any(), any())).thenReturn(toSend);
        var self = mock(SigningMember.class);
        when(self.getId()).thenReturn(DigestAlgorithm.DEFAULT.digest("self"));
        members.clear();
        members.add(self);
        for (int i = 0; i < others; i++) {
            var other = mock(Member.class);
            when(other.getId()).thenReturn(DigestAlgorithm.DEFAULT.digest("other " + i));
            members.add(other);
        }
        link = mock(Gossiper.class);
        when(link.getMember()).thenReturn(members.getLast());
        when(link.gossip(any())).thenReturn(HAVES);
        comm = mock(CommonCommunications.class);
        when(comm.connect(any())).thenAnswer(connect -> {
            asked.add(connect.getArgument(0, Member.class));
            return down ? null : link;
        });
        var router = mock(Router.class);
        doReturn(comm).when(router).create(any(), any(), any(), any(), any(), any(), any());
        var config = Config.newBuilder().setnProc((short) 4).setSlowestGossip(slowest).build();
        gossip = new ChRbcGossip(DigestAlgorithm.DEFAULT.getOrigin(), self, members, processor, router, null,
                                 scheduler, config);
    }

    private void eventually(int count) {
        assertTrue(Utils.waitForCondition(20_000, 1, () -> rounds.size() >= count), "rounds: " + rounds);
    }
}
