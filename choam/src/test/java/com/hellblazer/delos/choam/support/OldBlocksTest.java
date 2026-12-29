/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.TestChain;
import com.hellblazer.delos.choam.proto.Blocks;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The removal of the blocks that are no longer needed after a checkpoint
 *
 * @author hal.hildebrand
 */
public class OldBlocksTest {
    private TestChain             chain;
    private CheckpointManagerImpl checkpoints;
    private MVBlockStore          store;

    @BeforeEach
    public void before() {
        store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        chain = new TestChain(store);
        checkpoints = mock(CheckpointManagerImpl.class);
        when(checkpoints.holds(any())).thenReturn(true);
        chain.genesis();
    }

    /** Blocks are stored, and others are given blocks, while the removal is between two steps */
    @Test
    public void nobodyWaitsForTheRemoval() throws Exception {
        var checkpoint = checkpoint(500);
        var between = new CountDownLatch(3); // steps
        var goOn = new CountDownLatch(1);
        var threads = new ArrayList<Thread>();
        var old = oldBlocks(action -> threads.add(Thread.ofPlatform().start(action)), () -> {
            between.countDown();
            if (between.getCount() == 0) {
                await(goOn);
            }
            return true;
        });

        old.collectBelow(checkpoint);
        assertTrue(between.await(30, TimeUnit.SECONDS));
        chain.userBlocks(10);

        assertFalse(has(1));
        assertTrue(has(500));
        var blocks = Blocks.newBuilder();
        store.fetchBlocks(new BloomFilter.ULongBloomFilter(1, 10, 0.01), blocks, 5, ULong.valueOf(500), ULong.valueOf(490),
                          false);
        assertEquals(5, blocks.getBlocksCount());

        goOn.countDown();
        assertTrue(threads.getFirst().join(Duration.ofSeconds(30)));
        assertGone(1, 500);
        IntStream.rangeClosed(501, 512).forEach(i -> assertTrue(has(i), "missing: " + i));
    }

    /** A block can be gone when its turn comes in an answer to another member */
    @Test
    public void anAnswerIsWithoutTheBlocksThatWereRemovedMeanwhile() {
        checkpoint(5);
        var asked = new AtomicBoolean();
        var held = new BloomFilter.ULongBloomFilter(1, 10, 0.01) {
            @Override
            public boolean contains(ULong height) {
                if (height.equals(ULong.valueOf(3)) && asked.compareAndSet(false, true)) {
                    store.gcFrom(ULong.valueOf(5), ULong.valueOf(0), () -> true);
                }
                return false;
            }
        };
        var blocks = Blocks.newBuilder();

        store.fetchBlocks(held, blocks, 5, ULong.valueOf(5), ULong.valueOf(1), false);

        assertTrue(asked.get());
        assertEquals(List.of(5L, 4L), blocks.getBlocksList()
                                            .stream()
                                            .map(b -> b.getBlock().getHeader().getHeight())
                                            .toList());
    }

    /** On a slow disk the next checkpoint can come before the removal is through */
    @Test
    public void oneRemovalAtATimeAndTheNewestCounts() {
        var first = checkpoint(3);   // 1 to 3, the view 4 and 5
        var second = checkpoint(3);  // 6 to 8, the view 9 and 10
        var third = checkpoint(3);   // 11 to 13, the view 14 and 15
        var started = new ArrayDeque<Runnable>();
        var steps = new AtomicInteger();
        var old = oldBlocks(started::add, () -> {
            steps.incrementAndGet();
            return true;
        });

        old.collectBelow(first);
        old.collectBelow(second);
        old.collectBelow(third);

        assertEquals(1, started.size());
        started.remove().run();
        assertEquals(3, steps.get(), "one for each checkpoint");
        assertGone(1, 3);
        assertGone(6, 8);
        assertGone(11, 13);

        old.collectBelow(checkpoint(3)); // 16 to 18
        assertEquals(1, started.size(), "it was not started again");
        started.remove().run();
        assertGone(16, 18);
    }

    @Test
    public void theRestIsRemovedAfterTheNextCheckpointIfAnythingFails() {
        var failing = new AtomicBoolean(true);
        var steps = new AtomicInteger();
        var old = oldBlocks(Runnable::run, () -> {
            if (failing.get() && steps.incrementAndGet() == 3) {
                throw new IllegalStateException("for the test");
            }
            return true;
        });

        old.collectBelow(checkpoint(500));
        assertFalse(has(200));
        assertTrue(has(201));

        failing.set(false);
        old.collectBelow(checkpoint(3));
        assertGone(1, 500);
        assertGone(503, 505);
    }

    @Test
    public void theRestIsRemovedAfterTheNextCheckpointIfNoThreadCanBeStarted() {
        var failing = new AtomicBoolean(true);
        var old = oldBlocks(action -> {
            if (failing.get()) {
                throw new OutOfMemoryError("for the test");
            }
            action.run();
        }, () -> true);

        old.collectBelow(checkpoint(3));
        assertTrue(has(1));

        failing.set(false);
        old.collectBelow(checkpoint(3));
        assertGone(1, 3);
        assertGone(6, 8);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private void assertGone(int from, int to) {
        IntStream.rangeClosed(from, to).forEach(i -> {
            assertFalse(has(i), "not removed: " + i);
            assertNull(store.hash(ULong.valueOf(i)), "hash of: " + i);
            assertNull(store.certifications(ULong.valueOf(i)), "certifications of: " + i);
        });
    }

    /** These blocks, that of a view, and a checkpoint */
    private HashedCertifiedBlock checkpoint(int blocks) {
        return chain.userBlocks(blocks).viewChange().checkpoint().getLastBlock();
    }

    private boolean has(int height) {
        return store.containsBlock(ULong.valueOf(height));
    }

    private OldBlocks oldBlocks(Executor executor, BooleanSupplier goOn) {
        return new OldBlocks(store, checkpoints, executor, goOn, DigestAlgorithm.DEFAULT.getOrigin());
    }
}
