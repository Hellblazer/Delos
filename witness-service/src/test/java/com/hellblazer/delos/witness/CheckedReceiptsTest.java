/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.witness;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.bls.BLSAggregate;
import com.hellblazer.delos.cryptography.bls.BLSKeyPair;
import com.hellblazer.delos.cryptography.bls.BLSSignature;
import com.hellblazer.delos.cryptography.bls.BLSTestFixtures;
import com.hellblazer.delos.cryptography.bls.impl.TekuBLSProvider;
import com.hellblazer.delos.membership.MockMember;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.witness.aggregation.SignatureFormat;
import com.hellblazer.delos.witness.aggregation.storage.AggregateReceiptStore;
import com.hellblazer.delos.witness.aggregation.storage.StorageException;
import com.hellblazer.delos.witness.committee.BLSKeyRegistration;
import com.hellblazer.delos.witness.migration.MigrationPhase;
import com.hellblazer.delos.witness.validation.ByzantineWitnessDetector;
import com.hellblazer.delos.witness.proto.ReceiptResponse;
import com.hellblazer.delos.witness.proto.WitnessReceipt;
import com.hellblazer.delos.witness.receipt.AggregateWitnessReceipt;
import com.hellblazer.delos.witness.validation.RuntimeByzantineValidator;
import com.hellblazer.delos.witness.validation.ValidationStatus;
import io.grpc.stub.StreamObserver;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static com.hellblazer.delos.witness.proto.ValidationStatus.INVALID;
import static com.hellblazer.delos.witness.proto.ValidationStatus.THRESHOLD_MET;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * The service counts a signature, and takes a receipt, only if the members of the event's committee have signed the event
 *
 * @author hal.hildebrand
 */
class CheckedReceiptsTest {
    private static final DigestAlgorithm ALGORITHM = DigestAlgorithm.DEFAULT;
    private static final int             MEMBERS   = 4;
    private static final int             THRESHOLD = 3;

    private final Map<Identifier, BLSKeyPair> keys = new HashMap<>();
    private       WitnessBootstrap            service;
    private       WitnessContext              committees;
    private       Context<MockMember>         context;

    @BeforeEach
    void start() throws Exception {
        var members = IntStream.range(0, MEMBERS)
                               .mapToObj(i -> new MockMember(ALGORITHM.digest("witness-" + i)))
                               .toList();
        context = new StaticContext<>(ALGORITHM.digest("checked"), 0.1, members, 3);
        service = new WitnessBootstrap(
        WitnessServiceConfig.builder().port(0).committeeSize(MEMBERS).threshold(THRESHOLD).build());
        service.withMigrationPhase(MigrationPhase.DUAL).start(context);
        committees = new WitnessContext(context, WitnessParameters.newBuilder()
                                                                  .k(MEMBERS)
                                                                  .threshold(THRESHOLD)
                                                                  .epoch(0)
                                                                  .build(), ALGORITHM);
        for (int i = 0; i < MEMBERS; i++) {
            var id = new SelfAddressingIdentifier(members.get(i).getId());
            keys.put(id, BLSKeyPair.generate(BLSTestFixtures.deterministicRandom(i + 1),
                                             TekuBLSProvider.getInstance()));
        }
        assertEquals(keys.keySet(), committees.selectCommittee(event("any")));
    }

    @AfterEach
    void stop() {
        service.close();
    }

    @Test
    void aWrongSignatureTakesNoSeatOfAReceipt() {
        var event = event("checked");
        var committee = committee(event);
        committee.forEach(this::register);
        var stranger = new SelfAddressingIdentifier(ALGORITHM.digest("stranger"));

        var wrong = ValidationStatus.REJECTED_INVALID_SIGNATURE;
        refused(wrong, event, committee.get(0), 0, sign(event("other"), committee.get(0)));
        refused(wrong, event, committee.get(0), 0, sign(event, committee.get(1)));
        for (var other : elsewhere(event)) {
            refused(wrong, event, committee.get(0), 0, sign(other, committee.get(0)));
        }
        var noSeat = ValidationStatus.REJECTED_NOT_IN_COMMITTEE;
        refused(noSeat, event, committee.get(0), 1, sign(event, committee.get(0)));
        refused(noSeat, event, committee.get(0), MEMBERS, sign(event, committee.get(0)));
        refused(noSeat, event, stranger, 0, sign(event, committee.get(0)));

        for (int seat = 0; seat < THRESHOLD; seat++) {
            manager().addBLSSignature(event, committee.get(seat), seat, sign(event, committee.get(seat)));
        }
        var receipt = manager().getAggregateReceipt(event).orElseThrow();
        assertEquals(THRESHOLD_MET, validate(receipt.toProto()));
    }

    @Test
    void aMemberWithoutAKeyDoesNotCount() {
        var event = event("no key");
        var committee = committee(event);
        refused(ValidationStatus.REJECTED_INVALID_SIGNATURE, event, committee.get(0), 0,
                sign(event, committee.get(0)));
        register(committee.get(0));
        assertEquals(ValidationStatus.ACCEPTED,
                     manager().validateAndAddBLSSignature(event, committee.get(0), 0, sign(event, committee.get(0))));
    }

    /** The keys were taken without those that are missing, and each after them for that of another seat */
    @Test
    void theKeyOfAMemberThatHasNotSignedIsNotNeeded() {
        var event = event("first is missing");
        var committee = committee(event);
        committee.subList(1, MEMBERS).forEach(this::register);
        assertEquals(THRESHOLD_MET, validate(receipt(event, List.of(1, 2, 3), List.of(1, 2, 3))));
        assertEquals(INVALID, validate(receipt(event, List.of(0, 1, 2), List.of(0, 1, 2))));
    }

    @Test
    void theSignersThatAReceiptNamesHaveSigned() {
        var event = event("signers");
        committee(event).forEach(this::register);
        assertEquals(INVALID, validate(receipt(event, List.of(0), List.of(0, 1, 2))));
        assertEquals(INVALID, validate(receipt(event, List.of(0), List.of(0, 0, 0))));
        assertEquals(INVALID, validate(receipt(event, List.of(0), List.of(0))));
        assertEquals(INVALID, validate(receipt(event, List.of(0, 1, 2), List.of(0, 1, 3))));
        assertEquals(INVALID, validate(receipt(event, List.of(0, 1, 2), List.of(0, 1, 2, 3))));
        assertEquals(THRESHOLD_MET, validate(receipt(event, List.of(0, 1, 2), List.of(0, 1, 2))));
    }

    /** All members are in the committee of each event, so the signers have seats there too */
    @Test
    void aReceiptCountsForNoOtherEvent() {
        var signed = event("signed");
        committee(signed).forEach(this::register);
        var signers = committee(signed).subList(0, THRESHOLD);
        for (var other : elsewhere(signed)) {
            assertEquals(INVALID, validate(moved(signed, signers, other)));
        }
        assertEquals(THRESHOLD_MET, validate(moved(signed, signers, signed)));
        assertEquals(INVALID, validate(moved(signed, signers, signed).toBuilder()
                                                                     .setEventDigest(
                                                                     event("other").getDigest().toDigeste())
                                                                     .build()));
    }

    @Test
    void aBitmapWithMoreSeatsThanTheCommitteeIsRefused() {
        var event = event("long");
        committee(event).forEach(this::register);
        var receipt = receipt(event, List.of(0, 1, 2), List.of(0, 1, 2));
        var bitmap = receipt.getSignerBitmap().concat(ByteString.copyFrom(new byte[1]));
        assertEquals(INVALID, validate(receipt.toBuilder().setSignerBitmap(bitmap).build()));
    }

    /** One receipt cannot be of the witnesses of two views, as it is verified with those of one */
    @Test
    void theSignaturesOfAnotherCommitteeAreDropped() {
        var all = List.copyOf(keys.keySet());
        all.forEach(this::register);
        var service = manager().getSignatureCheck();
        manager().setByzantineValidator(
        new RuntimeByzantineValidator(committees, mock(ByzantineWitnessDetector.class)));
        for (var validate : List.of(true, false)) {
            var event = event("moved " + validate);
            var first = List.of(all.get(0), all.get(1), all.get(2));
            var second = List.of(all.get(3), all.get(1), all.get(2));
            var present = new AtomicReference<>(first);
            var manager = manager();
            manager.setSignatureCheck(new SignatureCheck() {
                @Override
                public List<Identifier> committee(EventCoordinates event) {
                    return present.get();
                }

                @Override
                public boolean verify(EventCoordinates event, Identifier member, BLSSignature signature) {
                    return service.verify(event, member, signature);
                }
            });
            add(validate, event, first, 0);
            add(validate, event, first, 1);
            present.set(second);
            add(validate, event, second, 1); // which has signed before
            add(validate, event, second, 2);
            assertEquals(2, manager.getCollectionState(event).signatureCount());
            assertTrue(manager.getAggregateReceipt(event).isEmpty());
            add(validate, event, second, 0);
            assertEquals(3, manager.getAggregateReceipt(event).orElseThrow().signerIndices().size());

            // what is complete stays
            present.set(first);
            assertEquals(ValidationStatus.REJECTED_QUORUM_MET,
                         manager.validateAndAddBLSSignature(event, first.get(0), 0, sign(event, first.get(0))));
            assertTrue(manager.getAggregateReceipt(event).isPresent());
        }
    }

    /** Whoever brought them may have checked them or not */
    @Test
    void whatWasCollectedWithoutTheCheckIsDropped() {
        var event = event("before");
        var committee = committee(event);
        committee.forEach(this::register);
        var check = manager().getSignatureCheck();
        manager().setSignatureCheck(null);
        manager().addBLSSignature(event, committee.get(3), 0, sign(event("other"), committee.get(3)));
        manager().setSignatureCheck(check);
        for (int seat = 0; seat < THRESHOLD; seat++) {
            manager().addBLSSignature(event, committee.get(seat), seat, sign(event, committee.get(seat)));
        }
        assertEquals(THRESHOLD_MET, validate(manager().getAggregateReceipt(event).orElseThrow().toProto()));
    }

    /** The committee, or the check, may change after a signature is verified and before it is counted */
    @Test
    void whatChangesWhileASignatureIsVerifiedCounts() {
        var all = List.copyOf(keys.keySet());
        var other = List.of(all.get(3), all.get(1), all.get(2));
        var present = new AtomicReference<List<Identifier>>();
        var next = new AtomicReference<Runnable>();
        SignatureCheck refusing = check(present, () -> false);
        SignatureCheck check = check(present, () -> {
            next.get().run();
            return true;
        });
        for (var change : List.<Runnable>of(() -> present.set(other), () -> manager().setSignatureCheck(refusing))) {
            next.set(change);
            var event = event("while");
            var signature = sign(event, all.get(0));
            present.set(all);
            manager().setSignatureCheck(check);
            assertFalse(manager().validateAndAddBLSSignature(event, all.get(0), 0, signature).isAccepted());
            present.set(all);
            manager().setSignatureCheck(check);
            assertThrows(IllegalArgumentException.class,
                         () -> manager().addBLSSignature(event, all.get(0), 0, signature));
            assertEquals(0, manager().getCollectionState(event).signatureCount());
        }
    }

    /** Also if the store does not have it */
    @Test
    void aCompleteCollectionStaysWhenTheCommitteeChanges() {
        AggregateReceiptStore store = mock(AggregateReceiptStore.class);
        when(store.retrieve(any())).thenReturn(Optional.empty());
        doThrow(new StorageException("full")).when(store).store(any(), any());
        var manager = new WitnessReceiptManager(WitnessParameters.newBuilder()
                                                                 .k(MEMBERS)
                                                                 .threshold(THRESHOLD)
                                                                 .epoch(0)
                                                                 .migrationPhase(MigrationPhase.DUAL)
                                                                 .signatureFormat(SignatureFormat.BLS_12_381)
                                                                 .build(), null, null, null, null, store, null);
        var all = List.copyOf(keys.keySet());
        var present = new AtomicReference<>(all);
        manager.setSignatureCheck(check(present, () -> true));
        var event = event("complete");
        for (int seat = 0; seat < THRESHOLD; seat++) {
            manager.addBLSSignature(event, all.get(seat), seat, sign(event, all.get(seat)));
        }
        var receipt = manager.getAggregateReceipt(event).orElseThrow();
        present.set(all.reversed());
        manager.addBLSSignature(event, all.get(3), 0, sign(event, all.get(3)));
        assertEquals(receipt, manager.getAggregateReceipt(event).orElseThrow());
    }

    /** A manager may have served another service before */
    @Test
    void theServiceSetsItsOwnCheck() throws Exception {
        var manager = new WitnessReceiptManager(WitnessParameters.newBuilder()
                                                                 .k(MEMBERS)
                                                                 .threshold(THRESHOLD)
                                                                 .epoch(0)
                                                                 .build());
        var before = check(new AtomicReference<>(List.of()), () -> false);
        manager.setSignatureCheck(before);
        try (var another = new WitnessBootstrap(
        WitnessServiceConfig.builder().port(0).committeeSize(MEMBERS).threshold(THRESHOLD).build())) {
            another.start(context, manager);
            assertNotSame(before, manager.getSignatureCheck());
        }
    }

    private static SignatureCheck check(AtomicReference<List<Identifier>> committee, BooleanSupplier verifies) {
        return new SignatureCheck() {
            @Override
            public List<Identifier> committee(EventCoordinates event) {
                return committee.get();
            }

            @Override
            public boolean verify(EventCoordinates event, Identifier member, BLSSignature signature) {
                return verifies.getAsBoolean();
            }
        };
    }

    private void add(boolean validate, EventCoordinates event, List<Identifier> committee, int seat) {
        var signature = sign(event, committee.get(seat));
        if (validate) {
            assertEquals(ValidationStatus.ACCEPTED,
                         manager().validateAndAddBLSSignature(event, committee.get(seat), seat, signature));
        } else {
            manager().addBLSSignature(event, committee.get(seat), seat, signature);
        }
    }

    /** The same digest at other places */
    private static List<EventCoordinates> elsewhere(EventCoordinates event) {
        var next = event.getSequenceNumber().add(1);
        return List.of(
        new EventCoordinates(event("other").getIdentifier(), event.getSequenceNumber(), event.getDigest(), event.getIlk()),
        new EventCoordinates(event.getIdentifier(), next, event.getDigest(), event.getIlk()),
        new EventCoordinates(event.getIdentifier(), event.getSequenceNumber(), event.getDigest(), "rot"));
    }

    /** A receipt for the event with signatures of the one that is signed */
    private WitnessReceipt moved(EventCoordinates signed, List<Identifier> signers, EventCoordinates event) {
        var seats = signers.stream().map(committee(event)::indexOf).sorted().toList();
        var signatures = seats.stream().map(seat -> sign(signed, committee(event).get(seat))).toList();
        return new AggregateWitnessReceipt(event, BLSAggregate.aggregate(signatures, seats), seats,
                                           SignatureFormat.BLS_12_381, 1, 0).toProto();
    }

    private List<Identifier> committee(EventCoordinates event) {
        return List.copyOf(committees.selectCommittee(event));
    }

    private static EventCoordinates event(String name) {
        return new EventCoordinates(new SelfAddressingIdentifier(ALGORITHM.digest(name)), ULong.valueOf(1),
                                    ALGORITHM.digest(name + "-1"), "ixn");
    }

    private WitnessReceiptManager manager() {
        return service.getReceiptManager();
    }

    /** @param named the signers that the receipt names */
    private WitnessReceipt receipt(EventCoordinates event, List<Integer> signers, List<Integer> named) {
        var signatures = signers.stream().map(seat -> sign(event, committee(event).get(seat))).toList();
        return new AggregateWitnessReceipt(event, BLSAggregate.aggregate(signatures, signers), named,
                                           SignatureFormat.BLS_12_381, 1, 0).toProto();
    }

    private void refused(ValidationStatus why, EventCoordinates event, Identifier member, int seat, BLSSignature signature) {
        assertThrows(IllegalArgumentException.class,
                     () -> manager().addBLSSignature(event, member, seat, signature));
        assertEquals(why,
                     manager().validateAndAddBLSSignature(event, member, seat, signature));
        assertEquals(0, manager().getCollectionState(event).signatureCount());
    }

    private void register(Identifier member) {
        var pair = keys.get(member);
        assertTrue(service.getCommitteeKeys()
                          .registerKey(BLSKeyRegistration.create(member, pair.publicKey(),
                                                                 pair.publicKey().proofOfPossession(),
                                                                 pair.sign("register".getBytes()), 0)));
    }

    private BLSSignature sign(EventCoordinates event, Identifier member) {
        return keys.get(member).sign(WitnessContext.signedBy(event));
    }

    private com.hellblazer.delos.witness.proto.ValidationStatus validate(WitnessReceipt receipt) {
        var status = new AtomicReference<com.hellblazer.delos.witness.proto.ValidationStatus>();
        service.getWitnessService().validateReceipt(receipt, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onCompleted() {
            }

            @Override
            public void onError(Throwable t) {
                fail(t);
            }

            @Override
            public void onNext(ReceiptResponse response) {
                status.set(response.getStatus());
            }
        });
        return status.get();
    }
}
