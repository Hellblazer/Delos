/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.choam.comm.Submitter;
import com.hellblazer.delos.choam.comm.TxnSubmission;
import com.hellblazer.delos.choam.proto.SubmitResult;
import com.hellblazer.delos.choam.proto.SubmitResult.Result;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.ControlStateHolder;
import com.hellblazer.delos.choam.support.SubmittedTransaction;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import io.grpc.Status;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * A committee forwards its clients' transactions to its members in turn. One that cannot take them must not get every
 * fourth one: each of those costs the client a backoff.
 *
 * @author hal.hildebrand
 */
public class AdministrationSubmissionTest {

    @Test
    public void aMemberWithoutACommitteeIsPassedOver() {
        assertEquals(1, callsToTheFailingMember(() -> SubmitResult.newBuilder().setResult(Result.NO_COMMITTEE).build()));
    }

    @Test
    public void aMemberThatCannotBeReachedIsPassedOver() {
        assertEquals(1, callsToTheFailingMember(() -> {
            throw Status.UNAVAILABLE.asRuntimeException();
        }));
    }

    @Test
    public void aFullMemberIsStillAsked() {
        var calls = callsToTheFailingMember(() -> SubmitResult.newBuilder().setResult(Result.BUFFER_FULL).build());
        assertEquals(25, calls, "a full buffer empties within an epoch: its member keeps its turn");
    }

    /** The session counts them: one member alone cannot fail a submission, and more than can be faulty do */
    @Test
    public void onlyAMemberThatRefusesIsNoted() {
        for (var refusal : List.of(Result.INVALID_SUBMIT, Result.ERROR_SUBMITTING, Result.INVALID_RESULT)) {
            var submitted = submitted();
            callsToTheFailingMember(() -> SubmitResult.newBuilder().setResult(refusal).build(), submitted);
            assertEquals(Set.of(DigestAlgorithm.DEFAULT.digest("member-3")), submitted.refusedBy(), refusal.toString());
            assertFalse(submitted.answerLost().get(), refusal.toString());
        }
        for (var other : List.of(Result.NO_COMMITTEE, Result.INACTIVE, Result.BUFFER_FULL, Result.RATE_LIMITED,
                                   Result.UNAVAILABLE)) {
            var submitted = submitted();
            callsToTheFailingMember(() -> SubmitResult.newBuilder().setResult(other).build(), submitted);
            assertEquals(Set.of(), submitted.refusedBy(), other.toString());
            assertFalse(submitted.answerLost().get(), other.toString());
        }
        for (var lost : List.of(Status.UNAVAILABLE.asRuntimeException(), new IllegalStateException("no status"))) {
            var submitted = submitted();
            callsToTheFailingMember(() -> {
                throw lost;
            }, submitted);
            assertEquals(Set.of(), submitted.refusedBy(), lost.toString());
            assertTrue(submitted.answerLost().get(), lost.toString());
        }
    }

    private static SubmittedTransaction submitted() {
        return new SubmittedTransaction(ULong.valueOf(0), DigestAlgorithm.DEFAULT.getOrigin(),
                                        Transaction.getDefaultInstance(), new CompletableFuture<>(), 0);
    }

    private int callsToTheFailingMember(Supplier<SubmitResult> failure) {
        return callsToTheFailingMember(failure, submitted());
    }

    /**
     * Submit 100 transactions to a committee of four of which one member answers as supplied, and count what that member
     * was sent.
     */
    @SuppressWarnings("unchecked")
    private int callsToTheFailingMember(Supplier<SubmitResult> failure, SubmittedTransaction submitted) {
        var members = IntStream.range(0, 4).mapToObj(i -> member("member-" + i)).toList();
        var failing = members.getLast();

        var choam = mock(CHOAM.class);
        var control = mock(ControlStateHolder.class);
        when(control.isStarted()).thenReturn(true);
        when(choam.controlState()).thenReturn(control);
        var self = mock(SigningMember.class);
        var selfId = members.getFirst().getId();
        when(self.getId()).thenReturn(selfId);
        var params = Parameters.newBuilder().build(Parameters.RuntimeParameters.newBuilder().setMember(self)
                                                                     .setProcessor(Parameters.RuntimeParameters.NOOP_PROCESSOR)
                                                                     .setRestorer(Parameters.RuntimeParameters.NOOP_RESTORER)
                                                                     .build());
        when(choam.params()).thenReturn(params);

        var comm = (CommonCommunications<TxnSubmission, Submitter>) mock(CommonCommunications.class);
        var links = members.stream().collect(Collectors.toMap(m -> m, m -> {
            var link = mock(TxnSubmission.class);
            when(link.getMember()).thenReturn(m);
            when(link.submit(any())).thenAnswer(_ -> m.equals(failing) ? failure.get()
                                                                       : SubmitResult.newBuilder()
                                                                                     .setResult(Result.PUBLISHED)
                                                                                     .build());
            return link;
        }));
        when(comm.connect(any())).thenAnswer(i -> links.get(i.<Member>getArgument(0)));
        when(choam.submissionComm()).thenReturn(comm);

        Map<Member, Verifier> validators = members.stream()
                                                  .collect(Collectors.toMap(m -> m, _ -> mock(Verifier.class)));
        var committee = new Client(choam, validators, validators.size(), DigestAlgorithm.DEFAULT.getOrigin());
        for (int i = 0; i < 100; i++) {
            committee.submitTxn(submitted);
        }
        return (int) mockingDetails(links.get(failing)).getInvocations()
                                                       .stream()
                                                       .filter(i -> i.getMethod().getName().equals("submit"))
                                                       .count();
    }

    private static Member member(String name) {
        var member = mock(Member.class);
        Digest id = DigestAlgorithm.DEFAULT.digest(name);
        when(member.getId()).thenReturn(id);
        return member;
    }
}
