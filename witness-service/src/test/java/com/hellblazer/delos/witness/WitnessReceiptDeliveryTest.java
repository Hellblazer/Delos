/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.witness;

import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.bls.BLSKeyPair;
import com.hellblazer.delos.cryptography.bls.BLSProvider;
import com.hellblazer.delos.cryptography.bls.BLSTestFixtures;
import com.hellblazer.delos.cryptography.bls.impl.TekuBLSProvider;
import com.hellblazer.delos.membership.MockMember;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.witness.aggregation.SignatureFormat;
import com.hellblazer.delos.witness.migration.MigrationPhase;
import com.hellblazer.delos.witness.migration.MigrationStateTracker;
import com.hellblazer.delos.witness.migration.ReceiptCompatibilityLayer;
import com.hellblazer.delos.witness.proto.*;
import com.hellblazer.delos.witness.validation.AggregateValidator;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * A receipt whose signatures reach the threshold reaches whoever asked for it
 */
class WitnessReceiptDeliveryTest {

    private static final int             COMMITTEE_SIZE = 7;
    private static final int             THRESHOLD      = 5;
    private static final DigestAlgorithm ALGORITHM      = DigestAlgorithm.DEFAULT;

    private WitnessReceiptManager receiptManager;
    private WitnessServiceImpl    service;

    @BeforeEach
    void setUp() {
        var pool = IntStream.range(0, 21)
                            .mapToObj(i -> new MockMember(ALGORITHM.digest(("witness-" + i).getBytes())))
                            .toList();
        var context = new StaticContext<>(ALGORITHM.digest("delivery".getBytes()), 0.1, pool, COMMITTEE_SIZE);
        var parameters = WitnessParameters.newBuilder()
                                          .k(COMMITTEE_SIZE)
                                          .threshold(THRESHOLD)
                                          .epoch(0)
                                          .drainPeriod(Duration.ofMillis(500))
                                          .signatureFormat(SignatureFormat.BLS_12_381)
                                          .migrationPhase(MigrationPhase.DUAL)
                                          .build();
        var witnessContext = new WitnessContext(context, parameters, ALGORITHM);
        receiptManager = new WitnessReceiptManager(parameters);
        var witnessCHOAM = new WitnessCHOAM(null, null,
                                            new WitnessStateMachine(receiptManager, parameters, ALGORITHM), parameters);
        var migration = new MigrationStateTracker(MigrationPhase.DUAL, 0L);
        var compatibility = new ReceiptCompatibilityLayer(migration,
                                                          new AggregateValidator(BLSProvider.getDefault()),
                                                          witnessContext, parameters);
        service = new WitnessServiceImpl(witnessCHOAM, witnessContext, receiptManager, parameters, ALGORITHM, migration,
                                         compatibility);
    }

    @Test
    void pollFutureFindsTheCollectionThatSignEventStarted() {
        var future = sign(event("polled"));

        assertEquals(ValidationStatus.PENDING, poll(future).getStatus());
    }

    @Test
    void aReceiptThatReachesItsThresholdCanBePolledAndFetched() {
        var event = event("witnessed");
        var future = sign(event);
        witness(event, 0, THRESHOLD - 1);
        assertEquals(ValidationStatus.PENDING, poll(future).getStatus());

        witness(event, THRESHOLD - 1, THRESHOLD);

        for (var response : List.of(poll(future), get(event))) {
            assertEquals(ValidationStatus.THRESHOLD_MET, response.getStatus());
            assertEquals(event.toEventCoords(), response.getReceipt().getEventCoordinates());
            assertEquals(THRESHOLD, response.getSignatureCount());
        }
    }

    @Test
    void subscribersAreSentEachReceiptThatReachesItsThreshold() {
        var event = event("subscribed");
        var all = new Collected<WitnessReceipt>();
        var aggregates = new Collected<WitnessReceipt>();
        var others = new Collected<WitnessReceipt>();
        service.subscribeReceipts(ReceiptFilter.getDefaultInstance(), all);
        service.subscribeAggregateReceipts(ReceiptFilter.getDefaultInstance(), aggregates);
        service.subscribeReceipts(ReceiptFilter.newBuilder()
                                               .addControllers(event("someone else").getIdentifier().toIdent())
                                               .build(), others);
        assertFalse(all.completed, "the subscription was closed at once");

        witness(event, 0, THRESHOLD - 1);
        assertEquals(0, all.values.size());
        witness(event, THRESHOLD - 1, COMMITTEE_SIZE);

        assertEquals(1, all.values.size());
        assertEquals(event.toEventCoords(), all.values.getFirst().getEventCoordinates());
        assertEquals(1, aggregates.values.size());
        assertEquals(0, others.values.size());

        service.shutdown();
        assertTrue(all.completed);
    }

    @SuppressWarnings("unchecked")
    @Test
    void aCancelledSubscriptionIsSentNothing() {
        ServerCallStreamObserver<WitnessReceipt> observer = mock(ServerCallStreamObserver.class);
        var onCancel = ArgumentCaptor.forClass(Runnable.class);
        service.subscribeReceipts(ReceiptFilter.getDefaultInstance(), observer);
        verify(observer).setOnCancelHandler(onCancel.capture());

        onCancel.getValue().run();
        witness(event("cancelled"), 0, THRESHOLD);

        verify(observer, never()).onNext(any());
    }

    private static EventCoordinates event(String name) {
        return new EventCoordinates(new SelfAddressingIdentifier(ALGORITHM.digest(name.getBytes())), ULong.valueOf(1),
                                    ALGORITHM.digest((name + "-1").getBytes()), "icp");
    }

    private ReceiptResponse get(EventCoordinates event) {
        var response = new Collected<ReceiptResponse>();
        service.getReceipt(ReceiptRequest.newBuilder()
                                         .setEventCoordinates(event.toEventCoords())
                                         .setTimeoutMs(200)
                                         .build(), response);
        return response.values.getFirst();
    }

    private ReceiptResponse poll(ReceiptFuture future) {
        var response = new Collected<ReceiptResponse>();
        service.pollFuture(future, response);
        return response.values.getFirst();
    }

    private ReceiptFuture sign(EventCoordinates event) {
        var observer = new Collected<ReceiptFuture>();
        service.signEvent(EventSigningRequest.newBuilder().setEventCoordinates(event.toEventCoords()).build(),
                          observer);
        return observer.values.getFirst();
    }

    /** The committee members [from, to) sign the event */
    private void witness(EventCoordinates event, int from, int to) {
        var message = ALGORITHM.digest((event.getDigest().toString() + ":" + event.getSequenceNumber()).getBytes())
                               .getBytes();
        for (int i = from; i < to; i++) {
            var keys = BLSKeyPair.generate(BLSTestFixtures.deterministicRandom(i + 1), TekuBLSProvider.getInstance());
            var member = new SelfAddressingIdentifier(ALGORITHM.digest(("signer-" + i).getBytes()));
            receiptManager.addBLSSignature(event, member, i, keys.sign(message));
        }
    }

    private static class Collected<T> implements StreamObserver<T> {
        private final List<T> values = new CopyOnWriteArrayList<>();
        private volatile boolean completed;

        @Override
        public void onCompleted() {
            completed = true;
        }

        @Override
        public void onError(Throwable t) {
            fail(t);
        }

        @Override
        public void onNext(T value) {
            values.add(value);
        }
    }
}
