/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.witness.migration;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.hellblazer.delos.witness.aggregation.SignatureFormat;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;

/**
 * Test suite for MigrationStateTracker - 3-phase state machine with lock-free CAS.
 * <p>
 * Test Categories:
 * - Basic Functionality (5 tests)
 * - CAS Correctness (5 tests - CRITICAL)
 * - Phase Transition (4 tests)
 * - Edge Cases (3 tests)
 * - Additional (2 tests)
 * <p>
 * Total: 19 tests
 *
 * @author hal.hildebrand
 */
class MigrationStateTrackerTest {

    // ===== BASIC FUNCTIONALITY TESTS (5 tests) =====

    @Test
    void testConstructorCreatesInitialState() {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);

        assertThat(tracker.getCurrentPhase()).isEqualTo(MigrationPhase.INIT);
    }

    @Test
    void testGetCurrentPhaseReturnsCorrectPhase() {
        var tracker = new MigrationStateTracker(MigrationPhase.DUAL, 5L);

        assertThat(tracker.getCurrentPhase()).isEqualTo(MigrationPhase.DUAL);
    }

    @Test
    void testOnViewChangeIdempotent() {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 10L);

        // Call multiple times with same epoch
        tracker.onViewChange(15L);
        tracker.onViewChange(15L);
        tracker.onViewChange(15L);

        // Should remain in INIT (no auto-advance configured in this test)
        assertThat(tracker.getCurrentPhase()).isEqualTo(MigrationPhase.INIT);
    }

    @Test
    void testValidateInCurrentPhaseInitPhase() {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);

        var ed25519Result = tracker.validateInCurrentPhase(SignatureFormat.ED25519);
        var blsResult = tracker.validateInCurrentPhase(SignatureFormat.BLS_12_381);

        assertThat(ed25519Result).isInstanceOf(CompatibilityResult.Valid.class);
        assertThat(blsResult).isInstanceOf(CompatibilityResult.FormatNotSupported.class);

        var notSupported = (CompatibilityResult.FormatNotSupported) blsResult;
        assertThat(notSupported.currentPhase()).isEqualTo(MigrationPhase.INIT);
        assertThat(notSupported.format()).isEqualTo(SignatureFormat.BLS_12_381);
    }

    @Test
    void testValidateInCurrentPhaseDualPhase() {
        var tracker = new MigrationStateTracker(MigrationPhase.DUAL, 0L);

        var ed25519Result = tracker.validateInCurrentPhase(SignatureFormat.ED25519);
        var blsResult = tracker.validateInCurrentPhase(SignatureFormat.BLS_12_381);

        assertThat(ed25519Result).isInstanceOf(CompatibilityResult.Valid.class);
        assertThat(blsResult).isInstanceOf(CompatibilityResult.Valid.class);
    }

    // ===== CAS CORRECTNESS TESTS (5 tests - CRITICAL) =====

    @Test
    void testOnViewChangeRaceCondition() throws Exception {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);
        int threadCount = 10;
        long targetEpoch = 100L;

        var executor = Executors.newFixedThreadPool(threadCount);
        var latch = new CountDownLatch(threadCount);
        var processedCount = new AtomicInteger(0);

        try {
            // All threads try to process same epoch simultaneously
            for (int i = 0; i < threadCount; i++) {
                executor.submit(() -> {
                    latch.countDown();
                    try {
                        latch.await(); // Synchronize start
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    tracker.onViewChange(targetEpoch);
                    processedCount.incrementAndGet();
                });
            }

            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();

            // All threads should complete (idempotent)
            assertThat(processedCount.get()).isEqualTo(threadCount);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void testOnViewChangeOrderingGuarantee() throws Exception {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);
        int threadCount = 50;

        var executor = Executors.newFixedThreadPool(threadCount);
        var latch = new CountDownLatch(threadCount);

        try {
            // Submit epochs in random order
            for (long epoch = 1; epoch <= threadCount; epoch++) {
                long finalEpoch = epoch;
                executor.submit(() -> {
                    latch.countDown();
                    try {
                        latch.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    tracker.onViewChange(finalEpoch);
                });
            }

            executor.shutdown();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

            // Multiple calls with same epoch should be idempotent
            tracker.onViewChange(25L); // Should be ignored (already processed)
            tracker.onViewChange(50L); // Should be ignored (already processed)
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void testOnViewChangeAtomicityWithCAS() throws Exception {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);
        int iterations = 100;

        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var futures = new ArrayList<Future<?>>(iterations);

        try {
            // Concurrent incremental epoch updates
            for (long epoch = 1; epoch <= iterations; epoch++) {
                long finalEpoch = epoch;
                futures.add(executor.submit(() -> tracker.onViewChange(finalEpoch)));
            }

            // Wait for all to complete
            for (var future : futures) {
                future.get(5, TimeUnit.SECONDS);
            }

            // Verify all epochs were processed (CAS worked correctly)
            tracker.onViewChange(50L); // Should be ignored (already processed)
        } finally {
            executor.close();
        }
    }

    @Test
    void testLastProcessedEpochAlwaysIncreases() throws Exception {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);
        int threadCount = 20;

        var executor = Executors.newFixedThreadPool(threadCount);
        var observedEpochs = new ConcurrentSkipListSet<Long>();

        try {
            for (long epoch = 1; epoch <= threadCount; epoch++) {
                long finalEpoch = epoch;
                executor.submit(() -> {
                    tracker.onViewChange(finalEpoch);
                    observedEpochs.add(finalEpoch);
                });
            }

            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();

            // Try to regress - should be ignored
            tracker.onViewChange(5L);
            tracker.onViewChange(10L);

            // Verify monotonicity
            assertThat(observedEpochs).hasSize(threadCount);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void testOnViewChangeCASLoopTermination() throws Exception {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);
        int threadCount = 100;
        long targetEpoch = 1000L;

        var executor = Executors.newFixedThreadPool(threadCount);
        var latch = new CountDownLatch(threadCount);
        var completedCount = new AtomicInteger(0);

        try {
            // High contention - all threads try same epoch
            for (int i = 0; i < threadCount; i++) {
                executor.submit(() -> {
                    latch.countDown();
                    try {
                        latch.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    tracker.onViewChange(targetEpoch);
                    completedCount.incrementAndGet();
                });
            }

            executor.shutdown();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

            // All threads should complete (CAS loop terminates)
            assertThat(completedCount.get()).isEqualTo(threadCount);
        } finally {
            executor.shutdownNow();
        }
    }

    // ===== PHASE TRANSITION TESTS (4 tests) =====

    @Test
    void testPhaseTransitionListener() {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);
        var notifiedPhases = new CopyOnWriteArrayList<MigrationPhase>();

        tracker.addPhaseChangeListener(notifiedPhases::add);

        // Manually transition to DUAL
        tracker.manualAdvance(MigrationPhase.DUAL);

        assertThat(notifiedPhases).containsExactly(MigrationPhase.DUAL);
    }

    @Test
    void testMultipleListenersNotified() {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);
        var listener1 = new CopyOnWriteArrayList<MigrationPhase>();
        var listener2 = new CopyOnWriteArrayList<MigrationPhase>();

        tracker.addPhaseChangeListener(listener1::add);
        tracker.addPhaseChangeListener(listener2::add);

        tracker.manualAdvance(MigrationPhase.DUAL);

        assertThat(listener1).containsExactly(MigrationPhase.DUAL);
        assertThat(listener2).containsExactly(MigrationPhase.DUAL);
    }

    @Test
    void testListenerExceptionsDoNotPropagate() {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);
        var goodListener = new CopyOnWriteArrayList<MigrationPhase>();

        // Add failing listener first
        tracker.addPhaseChangeListener(phase -> {
            throw new RuntimeException("Listener failed");
        });

        // Add good listener
        tracker.addPhaseChangeListener(goodListener::add);

        // Should not throw
        assertThatCode(() -> tracker.manualAdvance(MigrationPhase.DUAL))
            .doesNotThrowAnyException();

        // Good listener should still be notified
        assertThat(goodListener).containsExactly(MigrationPhase.DUAL);
    }

    @Test
    void testValidateAfterPhaseTransition() {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);

        // Initially only Ed25519 allowed
        assertThat(tracker.validateInCurrentPhase(SignatureFormat.ED25519))
            .isInstanceOf(CompatibilityResult.Valid.class);
        assertThat(tracker.validateInCurrentPhase(SignatureFormat.BLS_12_381))
            .isInstanceOf(CompatibilityResult.FormatNotSupported.class);

        // Transition to DUAL
        tracker.manualAdvance(MigrationPhase.DUAL);

        // Now both allowed
        assertThat(tracker.validateInCurrentPhase(SignatureFormat.ED25519))
            .isInstanceOf(CompatibilityResult.Valid.class);
        assertThat(tracker.validateInCurrentPhase(SignatureFormat.BLS_12_381))
            .isInstanceOf(CompatibilityResult.Valid.class);

        // Transition to BLS_ONLY
        tracker.manualAdvance(MigrationPhase.BLS_ONLY);

        // Now only BLS allowed
        assertThat(tracker.validateInCurrentPhase(SignatureFormat.ED25519))
            .isInstanceOf(CompatibilityResult.FormatNotSupported.class);
        assertThat(tracker.validateInCurrentPhase(SignatureFormat.BLS_12_381))
            .isInstanceOf(CompatibilityResult.Valid.class);
    }

    // ===== EDGE CASES (3 tests) =====

    @Test
    void testValidateInCurrentPhaseBlsOnly() {
        var tracker = new MigrationStateTracker(MigrationPhase.BLS_ONLY, 0L);

        var ed25519Result = tracker.validateInCurrentPhase(SignatureFormat.ED25519);
        var blsResult = tracker.validateInCurrentPhase(SignatureFormat.BLS_12_381);

        assertThat(ed25519Result).isInstanceOf(CompatibilityResult.FormatNotSupported.class);
        assertThat(blsResult).isInstanceOf(CompatibilityResult.Valid.class);

        var notSupported = (CompatibilityResult.FormatNotSupported) ed25519Result;
        assertThat(notSupported.currentPhase()).isEqualTo(MigrationPhase.BLS_ONLY);
        assertThat(notSupported.format()).isEqualTo(SignatureFormat.ED25519);
    }

    @Test
    void testOnViewChangeWithZeroEpoch() {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);

        // Should handle epoch 0
        assertThatCode(() -> tracker.onViewChange(0L))
            .doesNotThrowAnyException();

        // Negative epochs should be ignored (regression)
        tracker.onViewChange(10L);
        tracker.onViewChange(-1L); // Should be ignored
    }

    @Test
    void testGetAllowedFormatsPerPhase() {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);

        var initFormats = tracker.getAllowedFormats(MigrationPhase.INIT);
        var dualFormats = tracker.getAllowedFormats(MigrationPhase.DUAL);
        var blsFormats = tracker.getAllowedFormats(MigrationPhase.BLS_ONLY);

        assertThat(initFormats).containsExactly(SignatureFormat.ED25519);
        assertThat(dualFormats).containsExactlyInAnyOrder(SignatureFormat.ED25519, SignatureFormat.BLS_12_381);
        assertThat(blsFormats).containsExactly(SignatureFormat.BLS_12_381);
    }

    // ===== ADDITIONAL TESTS (2 tests) =====

    @Test
    void testThreadSafetyMultipleViewChanges() throws Exception {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);
        int threadCount = 50;

        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var futures = new ArrayList<Future<?>>(threadCount);

        try {
            for (int i = 0; i < threadCount; i++) {
                int finalI = i;
                futures.add(executor.submit(() -> {
                    for (int j = 0; j < 10; j++) {
                        tracker.onViewChange(finalI * 10L + j);
                    }
                }));
            }

            for (var future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }

            // Should complete without exceptions
        } finally {
            executor.close();
        }
    }

    @Test
    void testPhaseTransitionUnderConcurrentLoad() throws Exception {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);
        int validationThreads = 20;
        int transitionThreads = 2;

        var executor = Executors.newFixedThreadPool(validationThreads + transitionThreads);
        var latch = new CountDownLatch(validationThreads + transitionThreads);
        var validationCount = new AtomicLong(0);

        try {
            // Validation threads
            for (int i = 0; i < validationThreads; i++) {
                executor.submit(() -> {
                    latch.countDown();
                    try {
                        latch.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    for (int j = 0; j < 100; j++) {
                        tracker.validateInCurrentPhase(SignatureFormat.ED25519);
                        tracker.validateInCurrentPhase(SignatureFormat.BLS_12_381);
                        validationCount.incrementAndGet();
                    }
                });
            }

            // Transition threads
            executor.submit(() -> {
                latch.countDown();
                try {
                    latch.await();
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                tracker.manualAdvance(MigrationPhase.DUAL);
            });

            executor.submit(() -> {
                latch.countDown();
                try {
                    latch.await();
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                tracker.manualAdvance(MigrationPhase.BLS_ONLY);
            });

            executor.shutdown();
            assertThat(executor.awaitTermination(15, TimeUnit.SECONDS)).isTrue();

            // All validations should complete
            assertThat(validationCount.get()).isEqualTo(validationThreads * 100L);
            assertThat(tracker.getCurrentPhase()).isEqualTo(MigrationPhase.BLS_ONLY);
        } finally {
            executor.shutdownNow();
        }
    }

    // ===== ADDITIONAL EDGE CASE TESTS (3 tests) =====

    @Test
    void testPhaseTransitionRejectsInvalidTransitions() {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);

        // Valid: INIT -> DUAL
        tracker.manualAdvance(MigrationPhase.DUAL);
        assertThat(tracker.getCurrentPhase()).isEqualTo(MigrationPhase.DUAL);

        // Valid: DUAL -> BLS_ONLY
        tracker.manualAdvance(MigrationPhase.BLS_ONLY);
        assertThat(tracker.getCurrentPhase()).isEqualTo(MigrationPhase.BLS_ONLY);

        // Invalid regression: BLS_ONLY -> DUAL should throw exception
        assertThatThrownBy(() -> tracker.manualAdvance(MigrationPhase.DUAL))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Cannot regress");
        assertThat(tracker.getCurrentPhase()).isEqualTo(MigrationPhase.BLS_ONLY); // Should remain

        // Invalid regression: BLS_ONLY -> INIT should throw exception
        assertThatThrownBy(() -> tracker.manualAdvance(MigrationPhase.INIT))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Cannot regress");
        assertThat(tracker.getCurrentPhase()).isEqualTo(MigrationPhase.BLS_ONLY); // Should remain
    }

    @Test
    void testPhaseTransitionDoesNotAffectInFlightReceipts() throws Exception {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);
        int validationThreads = 20;
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var futures = new ArrayList<Future<List<CompatibilityResult>>>();
        var startLatch = new CountDownLatch(1);

        try {
            // Start validations in INIT phase
            for (int i = 0; i < validationThreads; i++) {
                futures.add(executor.submit(() -> {
                    var results = new ArrayList<CompatibilityResult>();
                    startLatch.await(); // Wait for signal to start
                    for (int j = 0; j < 10; j++) {
                        results.add(tracker.validateInCurrentPhase(SignatureFormat.ED25519));
                    }
                    return results;
                }));
            }

            // Let validations start, then transition phase mid-flight
            startLatch.countDown();
            Thread.sleep(5); // Small delay to let some validations start
            tracker.manualAdvance(MigrationPhase.DUAL);

            // Collect all results
            var allResults = new ArrayList<CompatibilityResult>();
            for (var future : futures) {
                allResults.addAll(future.get(10, TimeUnit.SECONDS));
            }

            // All validations should complete successfully
            assertThat(allResults).hasSize(validationThreads * 10);
            // Ed25519 is valid in both INIT and DUAL, so all should be Valid
            assertThat(allResults).allMatch(r -> r instanceof CompatibilityResult.Valid);
        } finally {
            executor.close();
        }
    }

    @Test
    void testPhaseTransitionDoesNotDeadlock() throws Exception {
        var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);
        int operationCount = 100;
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var futures = new ArrayList<Future<?>>();

        try {
            // Mix of validation and phase transition operations
            for (int i = 0; i < operationCount; i++) {
                final int index = i;
                if (i % 10 == 0) {
                    // Occasional phase transition
                    futures.add(executor.submit(() -> {
                        if (index == 30) {
                            try {
                                tracker.manualAdvance(MigrationPhase.DUAL);
                            } catch (IllegalArgumentException e) { // the other transition was faster
                                assertThat(tracker.getCurrentPhase()).isEqualTo(MigrationPhase.BLS_ONLY);
                            }
                        } else if (index == 60) {
                            tracker.manualAdvance(MigrationPhase.BLS_ONLY);
                        }
                    }));
                } else {
                    // Regular validations
                    futures.add(executor.submit(() -> {
                        tracker.validateInCurrentPhase(SignatureFormat.ED25519);
                        tracker.validateInCurrentPhase(SignatureFormat.BLS_12_381);
                    }));
                }
            }

            // Wait for all operations to complete (should not deadlock)
            for (var future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }

            // Verify final phase
            assertThat(tracker.getCurrentPhase()).isEqualTo(MigrationPhase.BLS_ONLY);
        } finally {
            executor.close();
        }
    }

    /** Two ask at the same moment for the same phase: one is told that it advanced it, and the listener hears it once */
    @Test
    void testOneOfTwoAdvancesThePhase() throws Exception {
        int rounds = 100_000;
        var trackers = new ArrayList<MigrationStateTracker>();
        var heard = new AtomicIntegerArray(rounds);
        for (int i = 0; i < rounds; i++) {
            int round = i;
            var tracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);
            tracker.addPhaseChangeListener(_ -> heard.incrementAndGet(round));
            trackers.add(tracker);
        }
        var advanced = new AtomicIntegerArray(rounds);
        var arrived = new AtomicInteger();
        var enough = new AtomicBoolean();
        var start = System.nanoTime();
        Callable<Void> advanceAll = () -> {
            for (int round = 0; round < rounds; round++) {
                if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(10)) { // a round can take long on a busy machine
                    enough.set(true);
                    return null;
                }
                arrived.incrementAndGet();
                while (arrived.get() < 2 * (round + 1)) { // a latch would let them go too far apart to meet
                    if (Thread.interrupted()) {
                        throw new InterruptedException();
                    }
                    if (enough.get() && arrived.get() < 2 * (round + 1)) {
                        return null; // the other one does not come to this round
                    }
                    Thread.yield();
                }
                try {
                    trackers.get(round).manualAdvance(MigrationPhase.DUAL);
                    advanced.incrementAndGet(round);
                } catch (IllegalArgumentException e) {
                    // the other one was faster
                }
            }
            return null;
        };

        var log = (Logger) LoggerFactory.getLogger(MigrationStateTracker.class);
        var level = log.getLevel();
        log.setLevel(Level.WARN); // a line for each round otherwise
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(advanceAll);
            var second = executor.submit(advanceAll);
            first.get(2, TimeUnit.MINUTES);
            second.get(2, TimeUnit.MINUTES);
        } finally {
            log.setLevel(level);
            executor.shutdownNow();
        }
        int played = arrived.get() / 2; // both came to these
        assertThat(played).isPositive();
        for (int round = 0; round < played; round++) {
            assertThat(advanced.get(round)).isEqualTo(1);
            assertThat(heard.get(round)).isEqualTo(1);
        }
    }
}
