/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal.linear;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Dag;
import com.hellblazer.delos.ethereal.DagFactory;
import com.hellblazer.delos.ethereal.DagReader;
import com.hellblazer.delos.ethereal.LevelValues;
import com.hellblazer.delos.ethereal.Unit;
import org.junit.jupiter.api.Test;

import java.io.FileInputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Tests of the votes that UnanimousVoter caches: they are the same whatever is cached,
 * and whichever thread computes them.
 *
 * @author hal.hildebrand
 */
public class VoteMemoizationAtomicityTest {
    private static final LevelValues VALUES = LevelValues.unproven(DigestAlgorithm.DEFAULT);

    /** The decider leaves votes out when it can stop early, so the votes below may still have to be computed */
    @Test
    public void aVoteIsTheSameWhicheverVotesBelowItAreCached() throws Exception {
        Dag dag;
        try (var in = new FileInputStream("src/test/resources/dags/4/regular.txt")) {
            dag = DagReader.readDag(in, new DagFactory.TestDagFactory());
        }
        var computed = 0;
        for (var candidate : dag.unitsOnLevel(0)) {
            var upwards = new UnanimousVoter(dag, candidate, new ConcurrentHashMap<>(), "upwards", VALUES);
            for (int level = 1; level <= dag.maxLevel(); level++) {
                for (var unit : dag.unitsOnLevel(level)) {
                    if (unit == null) {
                        continue;
                    }
                    var alone = new UnanimousVoter(dag, candidate, new ConcurrentHashMap<>(), "alone", VALUES);
                    assertEquals(upwards.voteUsing(unit), alone.voteUsing(unit));
                    computed++;
                }
            }
        }
        assertTrue(computed > 100, "computed: " + computed);
    }

    /**
     * Test concurrent access to an already-cached vote.
     * Verifies that reads from the cache are thread-safe and consistent.
     */
    @Test
    public void testConcurrentCachedVoteAccess() throws Exception {
        var votingMemo = new ConcurrentHashMap<Digest, Vote>();
        var dag = createMockDag(4);
        var uc = createMockUnit(0, 0);
        var u = createMockUnit(1, 2);

        var voter = new UnanimousVoter(dag, uc, votingMemo, "test", VALUES);

        // Pre-populate cache
        var firstVote = voter.voteUsing(u);

        // Launch 50 threads all reading the cached vote
        var nThreads = 50;
        var executor = Executors.newFixedThreadPool(nThreads);
        var latch = new CountDownLatch(nThreads);
        var startLatch = new CountDownLatch(1);
        var results = new Vote[nThreads];

        for (int i = 0; i < nThreads; i++) {
            final int threadIndex = i;
            executor.submit(() -> {
                try {
                    startLatch.await();
                    results[threadIndex] = voter.voteUsing(u);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    fail("Thread " + threadIndex + " interrupted");
                } finally {
                    latch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertTrue(latch.await(3, TimeUnit.SECONDS), "Cache reads should complete quickly");
        executor.shutdown();

        // All threads should see the same cached value
        for (int i = 0; i < nThreads; i++) {
            assertEquals(firstVote, results[i],
                "All threads should read the same cached vote");
        }
    }

    /**
     * Test memoization under heavy load with many different votes.
     * Verifies that the atomic pattern scales well with multiple unique computations.
     */
    @Test
    public void testMemoizationUnderLoad() throws Exception {
        var votingMemo = new ConcurrentHashMap<Digest, Vote>();
        var dag = createMockDag(4);
        var uc = createMockUnit(0, 0);

        // Create 100 different units to vote on with unique hashes
        var units = new Unit[100];
        for (int i = 0; i < 100; i++) {
            units[i] = createMockUnitWithHash(1, 2 + i, DigestAlgorithm.DEFAULT.digest(("unit-" + i).getBytes()));
        }

        var voter = new UnanimousVoter(dag, uc, votingMemo, "test", VALUES);

        // Launch 16 threads each processing different units
        var nThreads = 16;
        var executor = Executors.newFixedThreadPool(nThreads);
        var latch = new CountDownLatch(nThreads * units.length);
        var startLatch = new CountDownLatch(1);

        for (int t = 0; t < nThreads; t++) {
            executor.submit(() -> {
                try {
                    startLatch.await();
                    for (var unit : units) {
                        voter.voteUsing(unit);
                        latch.countDown();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    fail("Thread interrupted under load");
                } catch (Exception e) {
                    fail("Thread failed under load: " + e.getMessage());
                }
            });
        }

        startLatch.countDown();
        assertTrue(latch.await(30, TimeUnit.SECONDS),
            "High load test should complete within 30 seconds");
        executor.shutdown();

        // Verify cache contains all unique votes
        assertEquals(units.length, votingMemo.size(),
            "Cache should contain exactly one entry per unique unit");
    }

    /**
     * Test memory visibility of cached votes across threads.
     * Ensures that when one thread caches a vote, all other threads see it immediately.
     */
    @Test
    public void testMemoryVisibility() throws Exception {
        var votingMemo = new ConcurrentHashMap<Digest, Vote>();
        var dag = createMockDag(4);
        var uc = createMockUnit(0, 0);
        var u = createMockUnit(1, 2);

        var voter = new UnanimousVoter(dag, uc, votingMemo, "test", VALUES);

        var writerDone = new CountDownLatch(1);
        var readersReady = new CountDownLatch(10);
        var readersDone = new CountDownLatch(10);
        var votes = new Vote[10];

        // Writer thread computes and caches the vote
        var executor = Executors.newCachedThreadPool();
        executor.submit(() -> {
            try {
                readersReady.await(); // Wait for readers to be ready
                var vote = voter.voteUsing(u);
                writerDone.countDown();
                return vote;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("Writer interrupted");
                return null;
            } catch (Exception e) {
                fail("Writer failed: " + e.getMessage());
                return null;
            }
        });

        // Reader threads wait for writer, then read
        for (int i = 0; i < 10; i++) {
            final int idx = i;
            executor.submit(() -> {
                try {
                    readersReady.countDown();
                    writerDone.await(); // Wait for writer to finish
                    votes[idx] = voter.voteUsing(u);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    fail("Reader " + idx + " interrupted");
                } catch (Exception e) {
                    fail("Reader " + idx + " failed: " + e.getMessage());
                } finally {
                    readersDone.countDown();
                }
            });
        }

        assertTrue(readersDone.await(5, TimeUnit.SECONDS),
            "Memory visibility test should complete quickly");
        executor.shutdown();

        // All readers should see the same vote (memory visibility)
        var firstVote = votes[0];
        assertNotNull(firstVote, "Vote should be computed");
        for (int i = 1; i < votes.length; i++) {
            assertEquals(firstVote, votes[i],
                "All threads should see the same cached vote (memory visibility)");
        }
    }

    // Helper methods

    private Dag createMockDag(int nProc) {
        var dag = mock(Dag.class);
        when(dag.nProc()).thenReturn((short) nProc);
        when(dag.isQuorum(anyShort())).thenAnswer(invocation -> {
            short count = invocation.getArgument(0);
            return count >= (nProc * 2 / 3 + 1);
        });
        doAnswer(invocation -> null).when(dag).iterateUnitsOnLevel(anyInt(), any());
        return dag;
    }

    private Unit createMockUnit(int creator, int level) {
        var unit = mock(Unit.class);
        when(unit.creator()).thenReturn((short) creator);
        when(unit.level()).thenReturn(level);
        when(unit.hash()).thenReturn(Digest.NONE); // All same hash to test memoization
        when(unit.above(any())).thenReturn(level > 0);
        when(unit.predecessor()).thenReturn(null);
        when(unit.floor(anyShort())).thenReturn(new Unit[0]);
        return unit;
    }

    private Unit createMockUnitWithHash(int creator, int level, Digest hash) {
        var unit = mock(Unit.class);
        when(unit.creator()).thenReturn((short) creator);
        when(unit.level()).thenReturn(level);
        when(unit.hash()).thenReturn(hash); // Use provided hash
        when(unit.above(any())).thenReturn(level > 0);
        when(unit.predecessor()).thenReturn(null);
        when(unit.floor(anyShort())).thenReturn(new Unit[0]);
        return unit;
    }
}
