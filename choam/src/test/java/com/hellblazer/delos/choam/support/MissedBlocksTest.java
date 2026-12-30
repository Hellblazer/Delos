/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.TestChain;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.BlockReplication;
import com.hellblazer.delos.choam.proto.Blocks;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author hal.hildebrand
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class MissedBlocksTest {
    private final AtomicReference<HashedCertifiedBlock> head      = new AtomicReference<>();
    private final ScheduledExecutorService              scheduler = Executors.newScheduledThreadPool(1,
                                                                                                     Thread.ofVirtual()
                                                                                                           .factory());
    private final AtomicInteger                         otherChain = new AtomicInteger();
    private volatile Function<BlockReplication, Blocks> serve;
    private final    Map<Member, Function<BlockReplication, Blocks>> by = new ConcurrentHashMap<>(); // in place of serve
    private final    AtomicInteger                      told      = new AtomicInteger(); // how often one said so
    private          List<SigningMember>                others;
    private          BlockStore                         store;
    private          TestChain                          chain;
    private          MissedBlocks                       missed;

    @BeforeEach
    public void before() throws Exception {
        group(5, 0.2);
    }

    private void group(int size, double pByz) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        List<SigningMember> members = IntStream.range(0, size)
                                               .mapToObj(_ -> stereotomy.newIdentifier())
                                               .map(ControlledIdentifierMember::new)
                                               .map(m -> (SigningMember) m)
                                               .toList();
        others = members.subList(1, members.size());
        var context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), pByz,
                                                new ArrayList<Member>(members), 3);
        var params = Parameters.newBuilder()
                               .setGossipDuration(Duration.ofMillis(5))
                               .build(RuntimeParameters.newBuilder()
                                                       .setContext(context)
                                                       .setMember(members.getFirst())
                                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .build());
        store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        chain = new TestChain(store);
        head.set(chain.genesis().getGenesis());
        serve = this::held;
        @SuppressWarnings("unchecked")
        CommonCommunications<Terminal, Concierge> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenAnswer(connect -> {
            var link = mock(Terminal.class);
            var member = connect.getArgument(0, Member.class);
            when(link.getMember()).thenReturn(member);
            when(link.fetchBlocks(any())).thenAnswer(
            fetch -> by.getOrDefault(member, serve).apply(fetch.getArgument(0, BlockReplication.class)));
            return link;
        });
        var committee = mock(Committee.class);
        when(committee.validate(any(HashedCertifiedBlock.class))).thenReturn(true);
        missed = new MissedBlocks(params, params::context, head::get, () -> committee, comms, scheduler, () -> true,
                                  otherChain::incrementAndGet);
    }

    @AfterEach
    public void after() {
        scheduler.shutdownNow();
    }

    /** A stall is reported once. The round then under way was for more blocks after those already found */
    @Test
    public void goesOnWhenTheNodeStallsAgainDuringARound() throws Exception {
        var last = chain.userBlocks(1).getLastBlock();
        missed.ask();
        assertEquals(last.hash, take().hash);

        var asked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        serve = _ -> {
            asked.countDown();
            await(release);
            return Blocks.getDefaultInstance();
        };
        assertNull(missed.next());
        assertTrue(asked.await(10, TimeUnit.SECONDS));
        missed.ask();
        assertFalse(missed.cameUpEmpty(last.height()));
        release.countDown();
        assertTrue(Utils.waitForCondition(10_000, 5, () -> missed.cameUpEmpty(last.height())));

        var next = chain.userBlocks(1).getLastBlock();
        serve = this::held;
        assertEquals(next.hash, take().hash);
    }

    /** The members had nothing after an earlier head. That says nothing of the present one */
    @Test
    public void anEmptyRoundCountsForItsHeightOnly() {
        var genesis = head.get().height();
        missed.ask();
        assertTrue(Utils.waitForCondition(10_000, 5, () -> missed.cameUpEmpty(genesis)));

        var release = new CountDownLatch(1);
        serve = _ -> {
            await(release);
            return Blocks.getDefaultInstance();
        };
        head.set(chain.userBlocks(1).getLastBlock());
        assertFalse(missed.cameUpEmpty(head.get().height()));
        missed.ask();
        assertFalse(missed.cameUpEmpty(head.get().height()));
        release.countDown();
        assertTrue(Utils.waitForCondition(10_000, 5, () -> missed.cameUpEmpty(head.get().height())));
    }

    /** An idle node asked when there may have been no later block. Now there is a sign of one */
    @Test
    public void whatWasAskedWhileIdleDoesNotCountForAStall() {
        var height = head.get().height();
        missed.askWhileIdle();
        assertTrue(Utils.waitForCondition(10_000, 5, () -> missed.cameUpEmpty(height)));
        var release = new CountDownLatch(1);
        serve = _ -> {
            await(release);
            return Blocks.getDefaultInstance();
        };
        missed.ask();
        assertFalse(missed.cameUpEmpty(height));
        missed.askWhileIdle();
        release.countDown();
        assertTrue(Utils.waitForCondition(10_000, 5, () -> missed.cameUpEmpty(height)));
        missed.ask();
        assertTrue(missed.cameUpEmpty(height), "it began anew, though it was asking already");
    }

    /** The members sampled were asked before the stall. Only those asked after it count */
    @Test
    public void aRoundUnderWayFromBeforeAStallDoesNotCountForIt() throws Exception {
        var height = head.get().height();
        var calls = new AtomicInteger();
        var first = new CountDownLatch(1);
        var asked = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        int sampled = 4; // all others
        serve = request -> {
            asked.countDown();
            await(calls.getAndIncrement() < sampled ? first : second);
            return Blocks.getDefaultInstance();
        };
        missed.askWhileIdle();
        assertTrue(asked.await(10, TimeUnit.SECONDS));
        missed.ask();
        first.countDown();
        assertFalse(Utils.waitForCondition(1_000, 5, () -> missed.cameUpEmpty(height)));
        second.countDown();
        assertTrue(Utils.waitForCondition(10_000, 5, () -> missed.cameUpEmpty(height)));
    }

    /** Calls from the time this node was cut off can last long after it is back */
    @Test
    public void doesNotWaitForThoseAskedWhileCutOff() throws Exception {
        var later = chain.userBlocks(3).getLastBlock();
        var asked = new CountDownLatch(1);
        var never = new CountDownLatch(1);
        serve = _ -> {
            asked.countDown();
            await(never);
            return Blocks.getDefaultInstance();
        };
        missed.ask();
        assertTrue(asked.await(10, TimeUnit.SECONDS));
        serve = this::held;
        missed.askInContact();
        for (int i = 0; i < 3; i++) {
            take();
        }
        assertEquals(later.hash, head.get().hash);
        never.countDown();
    }

    /** One that is still out of reach does not keep the others from answering */
    @Test
    public void asksAtOnceInContact() {
        var first = chain.userBlocks(1).getLastBlock();
        var never = new CountDownLatch(1);
        others.stream().skip(1).forEach(m -> by.put(m, _ -> {
            await(never);
            return Blocks.getDefaultInstance();
        }));
        missed.askInContact();
        assertEquals(first.hash, take().hash);
        never.countDown();
    }

    /** Anybody can send a block for which there are none below */
    @Test
    public void asksLessOftenWhileNobodyHasTheBlock() throws Exception {
        var never = new CountDownLatch(1);
        var asked = new AtomicInteger();
        serve = _ -> {
            asked.incrementAndGet();
            await(never);
            return Blocks.getDefaultInstance();
        };
        var end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_500);
        while (System.nanoTime() < end) {
            missed.askInContact();
            Thread.sleep(5);
        }
        never.countDown();
        // at first, and after one second. The next is after two more
        assertTrue(asked.get() <= 2 * others.size(), "asked: " + asked);
        assertTrue(asked.get() > others.size(), "asked: " + asked);
    }

    /** What the round before it comes to does not count, and does not end the one that has replaced it */
    @Test
    public void aRoundThatWasReplacedDoesNotCount() throws Exception {
        var height = head.get().height();
        var first = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        var waiting = new AtomicInteger();
        serve = _ -> {
            waiting.incrementAndGet();
            await(first);
            return Blocks.getDefaultInstance();
        };
        missed.ask();
        assertTrue(Utils.waitForCondition(10_000, 5, () -> waiting.get() == 1));
        serve = _ -> {
            waiting.incrementAndGet();
            await(second);
            return Blocks.getDefaultInstance();
        };
        missed.askInContact();
        assertTrue(Utils.waitForCondition(10_000, 5, () -> waiting.get() == 1 + others.size()));
        first.countDown();
        assertFalse(Utils.waitForCondition(500, 5, () -> missed.cameUpEmpty(height)));
        second.countDown();
        assertTrue(Utils.waitForCondition(10_000, 5, () -> missed.cameUpEmpty(height)));
    }

    @Test
    public void anIdleNodeGoesOnAskingUntilThereIsABlock() {
        var height = head.get().height();
        missed.askWhileIdle();
        assertTrue(Utils.waitForCondition(10_000, 5, () -> missed.cameUpEmpty(height)));
        var later = chain.userBlocks(1).getLastBlock();
        assertEquals(later.hash, take().hash);
    }

    /** The consumer stores them together with the one it was given */
    @Test
    public void givesTheBlocksAfterTheOneGiven() {
        chain.userBlocks(4);
        missed.ask();
        var first = take();
        assertEquals(List.of(2L, 3L), missed.after(first).stream().map(b -> b.height().longValue()).limit(2).toList());
        var copy = new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, first.certifiedBlock);
        assertEquals(List.of(), missed.after(copy), "not the one given");
    }

    /** What was found with a block that did not advance the head is dropped, and the members are asked again */
    @Test
    public void asksAgainAfterARefusal() {
        var first = chain.userBlocks(1).getLastBlock();
        var refused = chain.userBlocks(1).getLastBlock();
        missed.ask();
        assertEquals(first.hash, take().hash);
        assertEquals(refused.hash, missed.next().hash);
        var asked = new AtomicBoolean();
        serve = request -> {
            asked.set(true);
            return held(request);
        };
        assertNull(missed.next(), "it was offered, and the head is where it was");
        assertEquals(refused.hash, take().hash);
        assertTrue(asked.get());
    }

    /** Blocks can be so large that a reply has room for one. It has to be the one after the head */
    @Test
    public void everyReplyIsOfUseHoweverLittleItHolds() {
        chain.userBlocks(8);
        var asked = new AtomicInteger();
        serve = request -> {
            asked.incrementAndGet();
            var blocks = held(request);
            return blocks.getBlocksCount() == 0 ? blocks : Blocks.newBuilder().addBlocks(blocks.getBlocks(0)).build();
        };
        missed.ask();
        var from = head.get().height();
        for (int i = 1; i <= 7; i++) {
            assertEquals(from.add(i), take().height());
        }
        // the block after each head, and perhaps already the last one
        assertTrue(asked.get() <= 8, "asked: " + asked.get());
    }

    /** The member that has the last block may start long after the others, which are given one of them before */
    @Test
    public void aResumedNodeAsksUntilAViewBeginsThatWasNotFound() {
        chain.userBlocks(1);
        missed.resume();
        take();
        assertNull(missed.next());
        var height = head.get().height();
        assertTrue(Utils.waitForCondition(10_000, 5, () -> missed.cameUpEmpty(height)), "it has stopped asking");

        var later = chain.userBlocks(1).getLastBlock();
        assertEquals(later.hash, take().hash);

        var asked = new AtomicInteger();
        serve = request -> {
            asked.incrementAndGet();
            return Blocks.getDefaultInstance();
        };
        // A member can have it from the records of another, which has no quorum to make more
        head.set(chain.userBlocks(1).getLastBlock());
        assertNull(missed.next());
        assertTrue(Utils.waitForCondition(10_000, 5, () -> missed.cameUpEmpty(head.get().height())), "it has stopped");

        head.set(chain.viewChange().getLastBlock());
        asked.set(0);
        assertTrue(Utils.waitForCondition(10_000, 5, () -> asked.get() > 0));
        assertFalse(Utils.waitForCondition(1_000, 5, () -> missed.cameUpEmpty(head.get().height())), "asks still");

        // The view can be from records as well, and the member with the next block starts last. The node is idle by then
        var next = chain.userBlocks(1).getLastBlock();
        serve = this::held;
        missed.askWhileIdle();
        assertEquals(next.hash, take().hash);
        assertEquals(0, otherChain.get());
    }

    /** One member can be faulty. Two that have another block tell this node that its own chain is not theirs */
    @Test
    public void tellsWhenTheMembersAreOnAnotherChain() {
        chain.userBlocks(2);
        var genesis = head.get();
        var header = store.getCertifiedBlock(ULong.valueOf(1)).toBuilder();
        header.getBlockBuilder().getHeaderBuilder().setHeight(1).setPrevious(
        DigestAlgorithm.DEFAULT.digest("another chain").toDigeste());
        var other = Blocks.newBuilder().addBlocks(header).build();
        var first = new AtomicBoolean(true);
        serve = _ -> first.getAndSet(false) ? other : Blocks.getDefaultInstance();
        missed.ask();
        assertTrue(Utils.waitForCondition(10_000, 5, () -> missed.cameUpEmpty(genesis.height())));
        assertEquals(0, otherChain.get(), "one member said so");

        serve = _ -> other;
        assertTrue(Utils.waitForCondition(10_000, 5, () -> otherChain.get() > 0));
    }

    /** One member can be faulty. Two that have dropped the next block are believed, as long as nobody has it */
    @Test
    public void tellsWhenTheOthersHaveDroppedTheNextBlock() {
        chain.userBlocks(2);
        var genesis = head.get();
        serve = _ -> Blocks.getDefaultInstance(); // behind themselves, or silent
        by.put(others.get(0), dropped(7));
        missed.ask();
        assertTrue(Utils.waitForCondition(10_000, 5, () -> told.get() > 6));
        assertEquals(Optional.empty(), missed.lowestKept(), "one member said so");

        by.put(others.get(1), dropped(9));
        assertTrue(Utils.waitForCondition(10_000, 5, () -> missed.lowestKept().isPresent()));
        assertEquals(ULong.valueOf(9), missed.lowestKept().get(), "the other can be faulty");
        assertEquals(genesis, head.get());

        // one that was away has it
        by.put(others.get(3), this::held);
        assertEquals(ULong.valueOf(1), take().height());
        assertEquals(Optional.empty(), missed.lowestKept());
    }

    /** Nobody is told that the store is of no more use while one of the others has the next block */
    @RepeatedTest(20)
    public void asksAllBeforeItTells() {
        chain.userBlocks(1);
        serve = dropped(7);
        var early = new AtomicBoolean();
        by.put(others.get(2), request -> {
            early.compareAndSet(false, missed.lowestKept().isPresent());
            return held(request);
        });
        missed.ask();
        assertEquals(ULong.valueOf(1), take().height());
        assertFalse(early.get());
    }

    /** In a larger group a round asks some members only. The one with the block is most often not of them */
    @RepeatedTest(20)
    public void asksThoseOutsideTheSampleBeforeItTells() throws Exception {
        group(31, 0.01);
        chain.userBlocks(1);
        serve = dropped(7);
        var early = new AtomicBoolean();
        by.put(others.get(2), request -> {
            early.compareAndSet(false, missed.lowestKept().isPresent());
            return held(request);
        });
        missed.ask();
        assertEquals(ULong.valueOf(1), take().height());
        assertFalse(early.get());
    }

    /** Else a faulty member could have all asked for one block after another, though nothing is missing */
    @Test
    public void doesNotAskAllWhenSomebodyHasTheBlock() throws Exception {
        group(31, 0.01);
        chain.userBlocks(20);
        var ofAll = new AtomicInteger();
        var asked = ConcurrentHashMap.<Long>newKeySet();
        serve = request -> {
            if (request.getFrom() == request.getTo()) {
                ofAll.incrementAndGet();
            }
            return asked.add(request.getTo()) ? Blocks.newBuilder().setLowestKept(1_000_000).build() // the first one lies
                                              : held(request.toBuilder().setFrom(request.getTo()).build()); // one block
        };
        missed.ask();
        for (int height = 1; height <= 20; height++) {
            assertEquals(ULong.valueOf(height), take().height());
        }
        assertEquals(0, ofAll.get());
    }

    private Function<BlockReplication, Blocks> dropped(long lowestKept) {
        return _ -> {
            told.incrementAndGet();
            return Blocks.newBuilder().setLowestKept(lowestKept).build();
        };
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Blocks held(BlockReplication request) {
        var blocks = Blocks.newBuilder();
        store.fetchBlocks(BloomFilter.from(request.getBlocksBff()), blocks, 100, ULong.valueOf(request.getFrom()),
                          ULong.valueOf(request.getTo()), request.getLowestFirst());
        return blocks.build();
    }

    /** Apply the next block */
    private HashedCertifiedBlock take() {
        var next = new AtomicReference<HashedCertifiedBlock>();
        assertTrue(Utils.waitForCondition(10_000, 5, () -> {
            next.set(missed.next());
            return next.get() != null;
        }));
        head.set(next.get());
        return next.get();
    }
}
