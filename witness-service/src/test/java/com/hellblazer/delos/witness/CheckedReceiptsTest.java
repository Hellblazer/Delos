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
import com.hellblazer.delos.witness.committee.BLSKeyRegistration;
import com.hellblazer.delos.witness.migration.MigrationPhase;
import com.hellblazer.delos.witness.proto.ReceiptResponse;
import com.hellblazer.delos.witness.proto.WitnessReceipt;
import com.hellblazer.delos.witness.receipt.AggregateWitnessReceipt;
import com.hellblazer.delos.witness.validation.ValidationStatus;
import io.grpc.stub.StreamObserver;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static com.hellblazer.delos.witness.proto.ValidationStatus.INVALID;
import static com.hellblazer.delos.witness.proto.ValidationStatus.THRESHOLD_MET;
import static org.junit.jupiter.api.Assertions.*;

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

    @BeforeEach
    void start() throws Exception {
        var members = IntStream.range(0, MEMBERS)
                               .mapToObj(i -> new MockMember(ALGORITHM.digest("witness-" + i)))
                               .toList();
        var context = new StaticContext<>(ALGORITHM.digest("checked"), 0.1, members, 3);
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

        refused(event, committee.get(0), 0, sign(event("other"), committee.get(0)));
        refused(event, committee.get(0), 0, sign(event, committee.get(1)));
        refused(event, committee.get(0), 1, sign(event, committee.get(0)));
        refused(event, committee.get(0), MEMBERS, sign(event, committee.get(0)));
        refused(event, stranger, 0, sign(event, committee.get(0)));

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
        refused(event, committee.get(0), 0, sign(event, committee.get(0)));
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
        var event = event("one signer");
        committee(event).forEach(this::register);
        assertEquals(INVALID, validate(receipt(event, List.of(0), List.of(0, 1, 2))));
        assertEquals(INVALID, validate(receipt(event, List.of(0), List.of(0, 0, 0))));
        assertEquals(INVALID, validate(receipt(event, List.of(0), List.of(0))));
        assertEquals(THRESHOLD_MET, validate(receipt(event, List.of(0, 1, 2), List.of(0, 1, 2))));
    }

    @Test
    void aReceiptCountsForNoOtherEvent() {
        var signed = event("signed");
        var other = event("never signed");
        committee(signed).forEach(this::register);
        var signers = committee(signed).subList(0, THRESHOLD);
        // the same signers by their seats in the committee of the other event
        var seats = signers.stream().map(committee(other)::indexOf).sorted().toList();
        var signatures = seats.stream().map(seat -> sign(signed, committee(other).get(seat))).toList();
        var receipt = new AggregateWitnessReceipt(other, BLSAggregate.aggregate(signatures, seats), seats,
                                                  SignatureFormat.BLS_12_381, 1, 0).toProto();

        assertEquals(INVALID, validate(receipt));
        assertEquals(INVALID,
                     validate(receipt.toBuilder().setEventDigest(signed.getDigest().toDigeste()).build()));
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

    private void refused(EventCoordinates event, Identifier member, int seat, BLSSignature signature) {
        assertThrows(IllegalArgumentException.class,
                     () -> manager().addBLSSignature(event, member, seat, signature));
        assertEquals(ValidationStatus.REJECTED_INVALID_SIGNATURE,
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
        return keys.get(member).sign(event.getDigest().getBytes());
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
