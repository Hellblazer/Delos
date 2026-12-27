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

    /** The service kept each finished collection for good, to answer who polls */
    @Test
    void aFinishedCollectionIsForgottenAndItsReceiptIsNot() throws Exception {
        var event = event("finished long ago");
        var future = sign(event);
        witness(event, 0, THRESHOLD);
        Thread.sleep(600); // longer than the drain period
        service.cleanupExpired(Duration.ZERO);

        assertEquals(ValidationStatus.THRESHOLD_MET, poll(future).getStatus());
        assertEquals(ValidationStatus.INVALID, poll(future.toBuilder().clearEventCoordinates().build()).getStatus());
    }

    /** An event that never gets its signatures was kept for good, and so was who asked for it */
    @Test
    void anEventThatDoesNotGetItsSignaturesIsForgotten() {
        var unfinished = event("unfinished");
        var finished = event("finished");
        var asked = sign(unfinished);
        var answered = sign(finished);
        witness(unfinished, 0, THRESHOLD - 1);
        witness(finished, 0, THRESHOLD);

        service.cleanupExpired(Duration.ofMinutes(10));
        assertEquals(ValidationStatus.PENDING, poll(asked).getStatus());

        service.cleanupExpired(Duration.ZERO);

        assertEquals(1, receiptManager.getInFlightCount());
        assertEquals(1, receiptManager.getBLSInFlightCount(), "the signatures are still kept");
        assertEquals(ValidationStatus.INVALID, poll(asked).getStatus());
        assertEquals(ValidationStatus.THRESHOLD_MET, poll(answered).getStatus());

        // and can be witnessed when it is asked for again
        var again = sign(unfinished);
        witness(unfinished, 0, THRESHOLD);
        assertEquals(ValidationStatus.THRESHOLD_MET, poll(again).getStatus());
        assertEquals(THRESHOLD, receiptManager.getCollectionState(unfinished).signatureCount());
    }

    @Test
    void aSubscriberToViewChangesThatLeavesIsForgotten() {
        @SuppressWarnings("unchecked")
        ServerCallStreamObserver<ViewChange> call = mock(ServerCallStreamObserver.class);
        service.subscribeViewChanges(ViewChangeSubscription.getDefaultInstance(), call);
        var left = ArgumentCaptor.forClass(Runnable.class);
        verify(call).setOnCancelHandler(left.capture());

        left.getValue().run();
        service.propagateViewChange(ViewChange.newBuilder().setNewEpoch(1).build());

        verify(call, never()).onNext(any());
    }

    /** Asking for a receipt is not news to those who have it */
    @Test
    void subscribersAreNotSentAReceiptAgainWhenSomeoneAsksForIt() {
        var event = event("asked for");
        var aggregates = new Collected<WitnessReceipt>();
        service.subscribeAggregateReceipts(ReceiptFilter.getDefaultInstance(), aggregates);
        witness(event, 0, THRESHOLD);

        service.getAggregateReceipt(
        ReceiptRequest.newBuilder().setEventCoordinates(event.toEventCoords()).setTimeoutMs(200).build(),
        new Collected<>());

        assertEquals(1, aggregates.values.size());
    }

    /** They were kept under 48 bits of the digest and the number, so one event had the signatures of another */
    @Test
    void eventsOfTwoIdentifiersAreCollectedApart() {
        var one = event("one");
        var other = new EventCoordinates(event("other").getIdentifier(), one.getSequenceNumber(), one.getDigest(),
                                         one.getIlk());
        witness(one, 0, THRESHOLD);

        assertEquals(THRESHOLD, receiptManager.getCollectionState(one).signatureCount());
        assertEquals(0, receiptManager.getCollectionState(other).signatureCount());
        assertNotEquals(sign(one).getCollectionId(), sign(other).getCollectionId());
    }

    @Test
    void signaturesOfTwoFormatsDoNotAddUp() {
        var event = event("mixed");
        witness(event, 0, THRESHOLD - 1);
        receiptManager.addSignature(event, event("ed25519").getIdentifier(), ALGORITHM.digest("signature"));

        assertFalse(receiptManager.getCollectionState(event).isThresholdAchieved());
        assertEquals(THRESHOLD - 1, receiptManager.getCollectionState(event).signatureCount());
        assertEquals(1, receiptManager.getInFlightCount());

        receiptManager.completeCollection(event);
        assertEquals(0, receiptManager.getInFlightCount());
    }

    /** Two signatures for one seat are one bit in the receipt, which then never verifies */
    @Test
    void aSeatOfTheCommitteeCountsOnce() {
        var event = event("one seat");
        witness(event, 0, THRESHOLD - 1);
        var signature = BLSKeyPair.generate(BLSTestFixtures.deterministicRandom(99), TekuBLSProvider.getInstance())
                                  .sign("one seat".getBytes());
        receiptManager.addBLSSignature(event, event("second in seat 0").getIdentifier(), 0, signature);

        assertFalse(receiptManager.getCollectionState(event).isThresholdAchieved());
        assertEquals(THRESHOLD - 1, receiptManager.getCollectionState(event).signatureCount());

        witness(event, THRESHOLD - 1, THRESHOLD);
        assertTrue(receiptManager.getCollectionState(event).isThresholdAchieved());
    }

    @Test
    void askingForASignatureAgainDoesNotStartOver() {
        var event = event("again");
        var future = sign(event);
        witness(event, 0, THRESHOLD);

        assertEquals(future.getCollectionId(), sign(event).getCollectionId());
        assertEquals(ValidationStatus.THRESHOLD_MET, poll(future).getStatus());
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
