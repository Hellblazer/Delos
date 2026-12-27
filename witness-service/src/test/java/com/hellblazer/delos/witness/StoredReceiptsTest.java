/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.witness;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.bls.BLSKeyPair;
import com.hellblazer.delos.cryptography.bls.BLSTestFixtures;
import com.hellblazer.delos.cryptography.bls.impl.TekuBLSProvider;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.witness.aggregation.SignatureFormat;
import com.hellblazer.delos.witness.aggregation.compression.AggregateWitnessReceiptCompressor;
import com.hellblazer.delos.witness.aggregation.recursive.compression.CompressionConfig;
import com.hellblazer.delos.witness.aggregation.storage.AggregateReceiptStore;
import com.hellblazer.delos.witness.aggregation.storage.StorageException;
import com.hellblazer.delos.witness.aggregation.storage.jdbc.JdbcAggregateReceiptStore;
import com.hellblazer.delos.witness.aggregation.storage.memory.InMemoryAggregateReceiptStore;
import com.hellblazer.delos.witness.migration.MigrationPhase;
import com.hellblazer.delos.witness.receipt.AggregateWitnessReceipt;
import com.hellblazer.delos.witness.validation.ValidationStatus;
import org.h2.jdbcx.JdbcDataSource;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.hellblazer.delos.context.StaticContext;

import com.hellblazer.delos.membership.Member;

import com.hellblazer.delos.witness.aggregation.storage.config.WitnessReceiptConfiguration;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * A finished receipt goes into the store, and its signatures are dropped after a while
 *
 * @author hal.hildebrand
 */
class StoredReceiptsTest {
    private static final int             THRESHOLD = 4;
    private static final DigestAlgorithm ALGORITHM = DigestAlgorithm.DEFAULT;

    private final WitnessParameters             parameters = WitnessParameters.newBuilder()
                                                                              .k(5)
                                                                              .threshold(THRESHOLD)
                                                                              .epoch(0)
                                                                              .drainPeriod(Duration.ofMillis(1))
                                                                              .signatureFormat(
                                                                              SignatureFormat.BLS_12_381)
                                                                              .migrationPhase(MigrationPhase.DUAL)
                                                                              .build();
    private final List<AggregateWitnessReceipt> announced  = new CopyOnWriteArrayList<>();

    @TempDir
    private Path           dir;
    private JdbcDataSource database;

    @BeforeEach
    void createTheTable() throws Exception {
        database = new JdbcDataSource();
        database.setURL("jdbc:h2:file:" + dir.resolve("receipts"));
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                              CREATE TABLE aggregate_receipts (receipt_key VARCHAR(255) PRIMARY KEY,
                              receipt_data BLOB NOT NULL, epoch INT NOT NULL, compressed BOOLEAN NOT NULL,
                              compression_codec TINYINT, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL)""");
        }
    }

    @Test
    void theReceiptOutlivesTheSignaturesAndARestart() throws Exception {
        var store = store();
        var manager = manager(store);
        var event = event("kept", "1");
        witness(manager, event, 0, THRESHOLD);

        assertEquals(1, announced.size());
        var receipt = announced.getFirst();
        assertEquals(receipt, store().retrieve(WitnessReceiptManager.keyOf(event)).orElseThrow());

        Thread.sleep(5);
        cleanup(manager);
        assertEquals(0, manager.getInFlightCount());
        assertEquals(0, manager.getBLSInFlightCount());

        for (var each : List.of(manager, manager(store()))) {
            assertEquals(receipt, each.getAggregateReceipt(event).orElseThrow());
            assertTrue(each.isWitnessed(event));
            // more signatures, or the same ones, do not make another receipt
            witness(each, event, 0, 5);
            assertEquals(ValidationStatus.REJECTED_QUORUM_MET, validate(each, event, 0));
            assertEquals(0, each.getInFlightCount());
            assertEquals(1, announced.size());
        }
    }

    @Test
    void twoEventsForOnePlaceHaveAReceiptEach() {
        var manager = manager(store());
        var one = event("twice", "1");
        var other = event("twice", "2");
        witness(manager, one, 0, THRESHOLD);
        witness(manager, other, 0, THRESHOLD);

        manager.completeBLSCollection(one);
        manager.completeBLSCollection(other);
        assertEquals(one, manager.getAggregateReceipt(one).orElseThrow().event());
        assertEquals(other, manager.getAggregateReceipt(other).orElseThrow().event());
    }

    @Test
    void theFirstReceiptOfAnEventStays() {
        var store = store();
        witness(manager(store), event("first", "1"), 0, THRESHOLD);
        var first = announced.getFirst();
        var key = WitnessReceiptManager.keyOf(first.event());

        store.store(key, new AggregateWitnessReceipt(first.event(), first.aggregate(), first.signerIndices(),
                                                     first.format(), first.timestamp() + 1, first.epoch()));
        assertEquals(first, store().retrieve(key).orElseThrow());
    }

    @Test
    void aReceiptThatIsNotStoredStaysInMemory() throws Exception {
        AggregateReceiptStore store = mock(AggregateReceiptStore.class);
        doThrow(new StorageException("full")).when(store).store(any(), any());
        when(store.retrieve(any())).thenThrow(new StorageException("full"));
        var manager = manager(store);
        var event = event("full", "1");
        witness(manager, event, 0, THRESHOLD);
        assertEquals(1, announced.size());

        Thread.sleep(5);
        cleanup(manager);
        assertEquals(announced.getFirst(), manager.getAggregateReceipt(event).orElseThrow());

        doNothing().when(store).store(any(), any());
        cleanup(manager);
        Thread.sleep(5);
        cleanup(manager);
        assertEquals(0, manager.getInFlightCount());
        verify(store, times(3)).store(WitnessReceiptManager.keyOf(event), announced.getFirst());
    }

    @Test
    void theStoreInMemoryKeepsTheNewest() {
        var store = new InMemoryAggregateReceiptStore(2);
        var manager = manager(store);
        var events = List.of(event("a", "1"), event("b", "1"), event("c", "1"));
        events.forEach(event -> witness(manager, event, 0, THRESHOLD));

        assertEquals(2, store.getStorageSize());
        assertTrue(store.retrieve(WitnessReceiptManager.keyOf(events.get(0))).isEmpty());
        assertTrue(store.retrieve(WitnessReceiptManager.keyOf(events.get(2))).isPresent());
    }

    @Test
    void theReceiptIsStoredBeforeItIsAnnounced() {
        var store = store();
        var manager = manager(store);
        var event = event("order", "1");
        var stored = new CopyOnWriteArrayList<Boolean>();
        manager.addReceiptListener(
        receipt -> stored.add(store().retrieve(WitnessReceiptManager.keyOf(event)).isPresent()));
        witness(manager, event, 0, THRESHOLD);
        assertEquals(List.of(true), stored);
    }

    /** The collection can be completed by another thread before the one with the last signature comes to store it */
    @Test
    void aCollectionThatIsCompletedAtOnceIsStored() {
        for (var how : List.<BiConsumer<WitnessReceiptManager, EventCoordinates>>of(
        WitnessReceiptManager::completeCollection, WitnessReceiptManager::completeBLSCollection)) {
            AggregateReceiptStore store = mock(AggregateReceiptStore.class);
            when(store.retrieve(any())).thenReturn(Optional.empty());
            doThrow(new StorageException("not yet")).doNothing().when(store).store(any(), any());
            var manager = manager(store);
            var event = event("race", "1");
            witness(manager, event, 0, THRESHOLD);
            how.accept(manager, event);
            verify(store, times(2)).store(eq(WitnessReceiptManager.keyOf(event)), any());
            assertEquals(0, manager.getInFlightCount());
            assertEquals(0, manager.getBLSInFlightCount());
        }
    }

    @Test
    void aCollectionThatIsCompletedStaysUntilTheStoreTakesItsReceipt() {
        for (var how : List.<BiConsumer<WitnessReceiptManager, EventCoordinates>>of(
        WitnessReceiptManager::completeCollection, WitnessReceiptManager::completeBLSCollection)) {
            AggregateReceiptStore store = mock(AggregateReceiptStore.class);
            when(store.retrieve(any())).thenReturn(Optional.empty());
            doThrow(new StorageException("full")).when(store).store(any(), any());
            var manager = manager(store);
            var event = event("refused", "1");
            witness(manager, event, 0, THRESHOLD);
            how.accept(manager, event);
            assertTrue(manager.getAggregateReceipt(event).isPresent());
        }
    }

    /** The last signature comes just when the collection is ended */
    @Test
    void theReceiptIsNotLostToACompletionThatCameJustBefore() throws Exception {
        for (int i = 0; i < 300; i++) {
            var store = new InMemoryAggregateReceiptStore();
            var manager = manager(store);
            var event = event("race", "" + i);
            witness(manager, event, 0, THRESHOLD - 1);
            announced.clear();
            var last = keys(THRESHOLD - 1).sign(message(event));
            var wait = i % 60 * 20_000L; // so that it comes at another place each time
            var start = new CyclicBarrier(2);
            var completion = new Thread(() -> {
                try {
                    start.await();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                for (var at = System.nanoTime(); System.nanoTime() - at < wait; ) {
                    Thread.onSpinWait();
                }
                manager.completeCollection(event);
            });
            completion.start();
            start.await();
            manager.addBLSSignature(event, member(THRESHOLD - 1), THRESHOLD - 1, last);
            completion.join();

            // either the signature was in time, and there is a receipt, or it was the first of the next collection
            if (announced.isEmpty()) {
                assertEquals(1, manager.getCollectionState(event).signatureCount());
                witness(manager, event, 0, THRESHOLD);
            }
            assertEquals(1, announced.size());
            assertTrue(store.retrieve(WitnessReceiptManager.keyOf(event)).isPresent());
        }
    }

    @Test
    void askingAgainForAFinishedEventLeavesNothingBehind() throws Exception {
        var manager = manager(store());
        var choam = choam(manager);
        var event = event("again", "1");
        var id = choam.initiateCollection(event, 0);
        witness(manager, event, 0, THRESHOLD);
        Thread.sleep(5);
        choam.cleanupExpired(Duration.ofMinutes(10));
        assertNull(choam.getSequence(id));

        choam.initiateCollection(event, 0);
        assertNull(choam.getSequence(id));
    }

    @Test
    void theCleanupKeepsWhatHasItsSignaturesAndNoReceiptYet() throws Exception {
        AggregateReceiptStore store = mock(AggregateReceiptStore.class);
        when(store.retrieve(any())).thenReturn(Optional.empty());
        doThrow(new StorageException("full")).when(store).store(any(), any());
        var manager = manager(store);
        var choam = choam(manager);
        var event = event("late", "1");
        var id = choam.initiateCollection(event, 0);
        witness(manager, event, 0, THRESHOLD);
        Thread.sleep(5);

        choam.failCollection(event, "timeout");
        choam.cleanupExpired(Duration.ZERO);
        assertEquals(announced.getFirst(), manager.getAggregateReceipt(event).orElseThrow());

        doNothing().when(store).store(any(), any());
        choam.cleanupExpired(Duration.ZERO);
        Thread.sleep(5);
        choam.cleanupExpired(Duration.ZERO);
        assertEquals(0, manager.getInFlightCount());
        assertNull(choam.getSequence(id), "kept for good");
    }

    @Test
    void aWitnessServiceFindsItsReceiptsAfterARestart() throws Exception {
        var event = event("service", "1");
        AggregateWitnessReceipt receipt = null;
        for (int start = 0; start < 2; start++) {
            try (var service = new WitnessBootstrap(
            WitnessServiceConfig.builder().port(0).committeeSize(5).threshold(THRESHOLD).build())) {
                service.withMigrationPhase(MigrationPhase.DUAL)
                       .withReceiptConfiguration(WitnessReceiptConfiguration.PRODUCTION)
                       .withDataSource(database)
                       .start(new StaticContext<>(ALGORITHM.digest("context"), 0.1, List.<Member>of(), 5));
                var manager = service.getReceiptManager();
                if (start == 0) {
                    manager.setSignatureCheck(null); // the signers are in no committee, see CheckedReceiptsTest
                    witness(manager, event, 0, THRESHOLD);
                    receipt = manager.getAggregateReceipt(event).orElseThrow();
                } else {
                    assertEquals(0, manager.getInFlightCount());
                    assertEquals(receipt, manager.getAggregateReceipt(event).orElseThrow());
                }
            }
        }
    }

    /** What the service does each minute */
    private void cleanup(WitnessReceiptManager manager) {
        choam(manager).cleanupExpired(Duration.ofMinutes(10));
    }

    private WitnessCHOAM choam(WitnessReceiptManager manager) {
        return new WitnessCHOAM(null, null, new WitnessStateMachine(manager, parameters, ALGORITHM), parameters);
    }

    private static EventCoordinates event(String name, String content) {
        return new EventCoordinates(new SelfAddressingIdentifier(ALGORITHM.digest(name.getBytes())), ULong.valueOf(1),
                                    ALGORITHM.digest((name + content).getBytes()), "icp");
    }

    private WitnessReceiptManager manager(AggregateReceiptStore store) {
        var manager = new WitnessReceiptManager(parameters, null, null, null, null, store, null);
        manager.addReceiptListener(announced::add);
        return manager;
    }

    private JdbcAggregateReceiptStore store() {
        return new JdbcAggregateReceiptStore(database, new AggregateWitnessReceiptCompressor(),
                                             CompressionConfig.DEFAULT, 10, 1);
    }

    private ValidationStatus validate(WitnessReceiptManager manager, EventCoordinates event, int member) {
        return manager.validateAndAddBLSSignature(event, member(member), member, keys(member).sign(message(event)));
    }

    private void witness(WitnessReceiptManager manager, EventCoordinates event, int from, int to) {
        for (int i = from; i < to; i++) {
            manager.addBLSSignature(event, member(i), i, keys(i).sign(message(event)));
        }
    }

    private static BLSKeyPair keys(int member) {
        return BLSKeyPair.generate(BLSTestFixtures.deterministicRandom(member + 1), TekuBLSProvider.getInstance());
    }

    private static SelfAddressingIdentifier member(int member) {
        return new SelfAddressingIdentifier(ALGORITHM.digest(("signer-" + member).getBytes()));
    }

    private static byte[] message(EventCoordinates event) {
        return ALGORITHM.digest((event.getDigest().toString() + ":" + event.getSequenceNumber()).getBytes()).getBytes();
    }
}
