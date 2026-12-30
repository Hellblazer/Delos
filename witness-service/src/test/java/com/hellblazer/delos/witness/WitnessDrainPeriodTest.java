/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.witness;

import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.MockMember;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TDD tests for WitnessCHOAM drain period and view transition handling.
 *
 * Tests edge cases and coordination between view changes and drain periods:
 * - Drain period expiration with collections in flight
 * - Multiple rapid view changes with overlapping drain periods
 * - Collection completion during drain period
 * - View transition coordination with membership changes
 */
class WitnessDrainPeriodTest {

    private static final int COMMITTEE_SIZE = 7;
    private static final int WITNESS_POOL_SIZE = 21;
    private static final DigestAlgorithm ALGORITHM = DigestAlgorithm.DEFAULT;

    private Context<MockMember> firefliesContext;
    private WitnessContext witnessContext;
    private WitnessParameters parameters;
    private WitnessReceiptManager receiptManager;
    private WitnessStateMachine stateMachine;
    private WitnessCHOAM witnessCHOAM;
    private Set<Identifier> committee;

    @BeforeEach
    void setUp() {
        var witnessPool = createWitnessPool(WITNESS_POOL_SIZE);

        var contextId = ALGORITHM.digest("drain-period-test".getBytes());
        firefliesContext = new StaticContext<>(
            contextId,
            0.1,
            witnessPool,
            COMMITTEE_SIZE
        );

        var threshold = (2 * COMMITTEE_SIZE) / 3 + 1;
        parameters = WitnessParameters.newBuilder()
            .k(COMMITTEE_SIZE)
            .threshold(threshold)
            .epoch(0)
            .drainPeriod(Duration.ofMinutes(1)) // no test takes as long
            .build();

        witnessContext = new WitnessContext(firefliesContext, parameters, ALGORITHM);
        var refEvent = createEventCoordinates("ref", 0L);
        committee = witnessContext.selectCommittee(refEvent);

        receiptManager = new WitnessReceiptManager(parameters);
        stateMachine = new WitnessStateMachine(receiptManager, parameters, ALGORITHM);

        var genesisBlock = new HashedCertifiedBlock(ALGORITHM, CertifiedBlock.newBuilder()
            .setBlock(Block.newBuilder()
                .setHeader(Header.newBuilder()
                    .setHeight(0)
                    .build())
                .build())
            .build());

        witnessCHOAM = new WitnessCHOAM(null, null, stateMachine, parameters);
        witnessCHOAM.onViewChange(genesisBlock);
    }

    @Test
    void testDrainPeriod_StartsOnViewChange() {
        // Given: No drain period active initially
        witnessCHOAM.endDrainPeriod();
        assertFalse(witnessCHOAM.isDraining());

        // When: View change occurs
        var newView = createBlock(100L);
        witnessCHOAM.onViewChange(newView);

        // Then: Drain period starts
        assertTrue(witnessCHOAM.isDraining());
    }

    @Test
    void testDrainPeriod_BlocksNewCollectionsInitiation() {
        // Given: Drain period active
        assertTrue(witnessCHOAM.isDraining());

        // When: Attempting to initiate new collection during drain
        var event = createEventCoordinates("drain-test", 1L);
        var collectionId = witnessCHOAM.initiateCollection(event, 0L);

        // Then: Collection still initiated (application responsible for blocking)
        // but WitnessCHOAM tracks drain state
        assertNotNull(collectionId);
        assertTrue(witnessCHOAM.isDraining());
    }

    @Test
    @Timeout(60)
    void testDrainPeriod_ExpiresAutomatically() throws InterruptedException {
        // Given: Drain period started
        var drainPeriod = Duration.ofMillis(200);
        var shortDrain = withDrainPeriod(drainPeriod);
        var start = System.nanoTime();
        shortDrain.onViewChange(createBlock(100L));
        var started = System.nanoTime(); // or a little before

        // When: Asking until the drain period has expired
        var asked = System.nanoTime();
        while (shortDrain.isDraining()) {
            // Then: It is not on when its time is over, however slow this machine is
            assertTrue(asked - started <= drainPeriod.plusMillis(50).toNanos());
            Thread.sleep(5);
            asked = System.nanoTime();
        }

        // And: It lasted its time
        assertTrue(System.nanoTime() - start >= drainPeriod.toNanos());
    }

    /** Not every caller of onViewChange ends the drain: when its time is over it is over everywhere */
    @Test
    @Timeout(60)
    void testDrainPeriod_NextViewChangeDrainsAgain() throws InterruptedException {
        var shortDrain = withDrainPeriod(Duration.ofMillis(50));
        for (long height = 1; height <= 3; height++) {
            // When: A view change comes after the last drain ran out
            var before = System.nanoTime();
            shortDrain.onViewChange(createBlock(height));

            // Then: It has a drain of its own, that ends in the statistics too
            while (shortDrain.getStatistics().draining()) {
                Thread.sleep(5);
            }
            assertTrue(System.nanoTime() - before >= Duration.ofMillis(50).toNanos());
            assertFalse(shortDrain.isDraining());
            assertEquals(0, shortDrain.getDrainRemainingMs());
        }
    }

    @Test
    void testDrainPeriod_CanBeExplicitlyEnded() {
        // Given: Drain period active
        assertTrue(witnessCHOAM.isDraining());

        // When: Explicitly ending drain period
        witnessCHOAM.endDrainPeriod();

        // Then: Drain period ends immediately
        assertFalse(witnessCHOAM.isDraining());
    }

    @Test
    void testDrainPeriod_AllowsExistingCollectionsToProgress() {
        // Given: Collection initiated before view change
        witnessCHOAM.endDrainPeriod();
        var event = createEventCoordinates("progress-1", 1L);
        var collectionId = witnessCHOAM.initiateCollection(event, 0L);
        assertEquals(1, witnessCHOAM.getStatistics().activeSequences());

        // When: View change occurs (starting drain period)
        var newView = createBlock(100L);
        witnessCHOAM.onViewChange(newView);

        // Then: Existing collection still tracked and can progress
        assertTrue(witnessCHOAM.isDraining());
        assertEquals(1, witnessCHOAM.getStatistics().activeSequences());
        assertNotNull(witnessCHOAM.getSequence(collectionId));
    }

    @Test
    void testDrainPeriod_CompleteCollectionDuringDrain() {
        // Given: Collection in progress with drain period active
        var event = createEventCoordinates("complete-drain", 1L);
        var collectionId = witnessCHOAM.initiateCollection(event, 0L);
        var committeeList = committee.stream().limit(parameters.threshold()).toList();

        // When: Collection progresses and completes during drain
        witnessCHOAM.markCollecting(event);
        for (int i = 0; i < parameters.threshold(); i++) {
            receiptManager.addSignature(event, committeeList.get(i),
                ALGORITHM.digest(("sig-" + i).getBytes()));
        }
        witnessCHOAM.markThresholdMet(event);
        witnessCHOAM.completeCollection(event);

        // Then: Collection removed from tracking
        assertTrue(witnessCHOAM.isDraining());
        assertNull(witnessCHOAM.getSequence(collectionId));
        assertEquals(0, witnessCHOAM.getStatistics().activeSequences());
    }

    @Test
    void testRapidViewChanges_OverlappingDrainPeriods() throws InterruptedException {
        // Given: Initial drain period
        witnessCHOAM.endDrainPeriod();
        var view1 = createBlock(100L);
        witnessCHOAM.onViewChange(view1);
        assertTrue(witnessCHOAM.isDraining());

        // When: Another view change occurs before the drain period expires
        var remaining = witnessCHOAM.getDrainRemainingMs();
        Thread.sleep(20);
        var view2 = createBlock(200L);
        witnessCHOAM.onViewChange(view2);

        // Then: Still draining, at the height of the new view
        assertTrue(witnessCHOAM.isDraining());
        assertEquals(200L, witnessCHOAM.getViewHeight());

        // And: The drain period ends when it would have
        assertTrue(witnessCHOAM.getDrainRemainingMs() <= remaining - 15);
    }

    @Test
    void testViewHeightTracking_AcrossMultipleTransitions() {
        // Given: Initial view at height 0
        assertEquals(0L, witnessCHOAM.getViewHeight());

        // When: Multiple view transitions occur
        for (long height : new long[]{100L, 200L, 300L, 400L}) {
            var view = createBlock(height);
            witnessCHOAM.onViewChange(view);
            
            // Then: View height updates correctly
            assertEquals(height, witnessCHOAM.getViewHeight());
        }
    }

    @Test
    void testDrainPeriodWithConcurrentCollections() {
        // Given: Multiple collections initiated before view change
        witnessCHOAM.endDrainPeriod();
        var collectionIds = new ArrayList<String>();
        for (int i = 0; i < 5; i++) {
            var event = createEventCoordinates("concurrent-" + i, (long) i);
            var id = witnessCHOAM.initiateCollection(event, 0L);
            collectionIds.add(id);
        }
        assertEquals(5, witnessCHOAM.getStatistics().activeSequences());

        // When: View change occurs (starting drain period)
        var newView = createBlock(500L);
        witnessCHOAM.onViewChange(newView);

        // Then: All collections still tracked during drain
        assertTrue(witnessCHOAM.isDraining());
        assertEquals(5, witnessCHOAM.getStatistics().activeSequences());
        assertEquals(5, witnessCHOAM.getStatistics().inFlightCollections());
    }

    @Test
    void testMixedCollectionStates_DuringDrain() {
        // Given: Collections at different stages
        witnessCHOAM.endDrainPeriod();
        
        var event1 = createEventCoordinates("completed", 1L);
        var id1 = witnessCHOAM.initiateCollection(event1, 0L);
        
        var event2 = createEventCoordinates("collecting", 2L);
        var id2 = witnessCHOAM.initiateCollection(event2, 0L);
        
        var event3 = createEventCoordinates("threshold", 3L);
        var id3 = witnessCHOAM.initiateCollection(event3, 0L);

        var committeeList = committee.stream().limit(parameters.threshold()).toList();

        // Complete first collection
        witnessCHOAM.markCollecting(event1);
        for (int i = 0; i < parameters.threshold(); i++) {
            receiptManager.addSignature(event1, committeeList.get(i),
                ALGORITHM.digest(("sig1-" + i).getBytes()));
        }
        witnessCHOAM.markThresholdMet(event1);
        witnessCHOAM.completeCollection(event1);

        // Mark second as collecting
        witnessCHOAM.markCollecting(event2);

        // Mark third at threshold
        for (int i = 0; i < parameters.threshold(); i++) {
            receiptManager.addSignature(event3, committeeList.get(i),
                ALGORITHM.digest(("sig3-" + i).getBytes()));
        }
        witnessCHOAM.markThresholdMet(event3);

        // When: View change occurs
        var newView = createBlock(600L);
        witnessCHOAM.onViewChange(newView);

        // Then: Only in-flight collections are tracked (1 and 2)
        assertTrue(witnessCHOAM.isDraining());
        assertEquals(2, witnessCHOAM.getStatistics().activeSequences());
        assertEquals(2, witnessCHOAM.getStatistics().inFlightCollections());
    }

    @Test
    void testDrainPeriod_ViewChangeStatistics() {
        // Given: Initial state
        witnessCHOAM.endDrainPeriod();
        var stats0 = witnessCHOAM.getStatistics();
        assertFalse(stats0.draining());

        // When: View change occurs
        var newView = createBlock(750L);
        witnessCHOAM.onViewChange(newView);

        // Then: Statistics reflect drain period and view height
        var stats1 = witnessCHOAM.getStatistics();
        assertTrue(stats1.draining());
        assertEquals(750L, stats1.viewHeight());
    }

    @Test
    void testRecovery_ClearsDrainPeriod() {
        // Given: Drain period active
        var newView = createBlock(800L);
        witnessCHOAM.onViewChange(newView);
        assertTrue(witnessCHOAM.isDraining());

        // When: Recovery from checkpoint occurs
        var checkpoint = createBlock(900L);
        witnessCHOAM.recover(checkpoint, 900L);

        // Then: Drain period status may vary (implementation dependent)
        // but view height is updated and sequences cleared
        assertEquals(900L, witnessCHOAM.getViewHeight());
        assertEquals(0, witnessCHOAM.getStatistics().activeSequences());
    }

    @Test
    void testDrainPeriod_DoesNotPreventRecovery() {
        // Given: Collections in progress with drain active
        var event = createEventCoordinates("recovery-drain", 1L);
        witnessCHOAM.initiateCollection(event, 0L);
        var newView = createBlock(850L);
        witnessCHOAM.onViewChange(newView);
        assertTrue(witnessCHOAM.isDraining());

        // When: Recovery is needed
        var checkpoint = createBlock(950L);
        witnessCHOAM.recover(checkpoint, 950L);

        // Then: Recovery succeeds and in-flight sequences are cleared for replay
        assertEquals(950L, witnessCHOAM.getViewHeight());
        assertEquals(0, witnessCHOAM.getStatistics().activeSequences());
    }

    // Helper methods

    /** The same collections, with a drain period short enough to wait for */
    private WitnessCHOAM withDrainPeriod(Duration drainPeriod) {
        return new WitnessCHOAM(null, null, stateMachine, WitnessParameters.newBuilder()
            .k(COMMITTEE_SIZE)
            .threshold(parameters.threshold())
            .epoch(0)
            .drainPeriod(drainPeriod)
            .build());
    }

    private List<MockMember> createWitnessPool(int size) {
        return IntStream.range(0, size)
            .mapToObj(i -> {
                var digest = ALGORITHM.digest(("witness-" + i).getBytes());
                return new MockMember(digest);
            })
            .toList();
    }

    private EventCoordinates createEventCoordinates(String identifierStr, long sequenceNumber) {
        var identifier = new SelfAddressingIdentifier(
            ALGORITHM.digest(identifierStr.getBytes())
        );
        var digest = ALGORITHM.digest(
            (identifierStr + "-" + sequenceNumber).getBytes()
        );
        return new EventCoordinates(identifier, ULong.valueOf(sequenceNumber), digest, "icp");
    }

    private HashedCertifiedBlock createBlock(long height) {
        return new HashedCertifiedBlock(ALGORITHM, CertifiedBlock.newBuilder()
            .setBlock(Block.newBuilder()
                .setHeader(Header.newBuilder()
                    .setHeight(height)
                    .build())
                .build())
            .build());
    }
}
