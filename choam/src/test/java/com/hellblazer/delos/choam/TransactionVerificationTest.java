/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.SubmitResult.Result;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A transaction enters a block only with the signature of its source, and a member submits only its own.
 */
public class TransactionVerificationTest {
    private static final int CARDINALITY = 4;

    private final List<CHOAM>        choams   = new ArrayList<>();
    private final List<List<Digest>> executed = new ArrayList<>();
    private final List<Router>       routers  = new ArrayList<>();
    private       List<SigningMember> members;

    @AfterEach
    public void after() {
        choams.forEach(CHOAM::stop);
        routers.forEach(r -> r.close(Duration.ZERO));
    }

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        members = IntStream.range(0, CARDINALITY)
                           .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                           .toList();
        var context = new StaticContext<>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2, members, 3);
        var prefix = UUID.randomUUID().toString();
        for (var member : members) {
            var router = new LocalServer(prefix, member).router(
            ServerConnectionCache.newBuilder().setTarget(CARDINALITY));
            routers.add(router);
            var transactions = new CopyOnWriteArrayList<Digest>();
            executed.add(transactions);
            var params = Parameters.newBuilder()
                                   .setGossipDuration(Duration.ofMillis(10))
                                   .setProducer(ProducerParameters.newBuilder()
                                                                  .setGossipDuration(Duration.ofMillis(10))
                                                                  .setBatchInterval(Duration.ofMillis(50))
                                                                  .build());
        params.setFoundWithoutStore(true)
              .setFounding(Founding.among(context, params.settings(_ -> List.of()), DigestAlgorithm.DEFAULT.getLast()));
            params.getProducer().ethereal().setSigner(member);
            choams.add(new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                               .setMember(member)
                                                               .setContext(context)
                                                               .setCommunications(router)
                                                               .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                               .setProcessor((_, hash, _, _) -> transactions.add(hash))
                                                               .build())));
        }
    }

    @Test
    public void aCommitteeMemberCannotPutAnUnsignedTransactionInABlock() {
        routers.forEach(Router::start);
        choams.forEach(CHOAM::start);
        assertTrue(Utils.waitForCondition(60_000, 50, () -> choams.stream().allMatch(CHOAM::active)));

        // Member 0 is Byzantine: it gives its own producer transactions CHOAM.submit would refuse.
        var forged = transaction(1, 0, members.get(0));
        var stranger = Session.transactionOf(DigestAlgorithm.DEFAULT.digest("stranger"), 0, message(0),
                                             members.get(0));
        var produced = new AtomicInteger();
        var nonce = new AtomicInteger();

        // The other three go on without it. A producer can refuse a transaction or drop it at the end of an epoch, so
        // all keep offering. The transactions of the second round are first offered when all have executed one of the
        // first, after member 0 had its chance.
        for (int round = 1; round <= 2; round++) {
            var valid = ConcurrentHashMap.<Digest>newKeySet();
            assertTrue(Utils.waitForCondition(60_000, 50, () -> {
                for (var bad : List.of(forged, stranger)) {
                    if (produce(0, bad) == Result.PUBLISHED) {
                        produced.incrementAndGet();
                    }
                }
                for (int i = 1; i < CARDINALITY; i++) {
                    var transaction = transaction(i, nonce.incrementAndGet(), members.get(i));
                    valid.add(hashOf(transaction));
                    produce(i, transaction);
                }
                return executed.stream().allMatch(e -> e.stream().anyMatch(valid::contains));
            }), "round: " + round + " not executed by all: " + executed);
        }

        assertTrue(produced.get() > 0, "member 0 had nothing bad to put in a unit");
        for (var transactions : executed) {
            assertFalse(transactions.contains(hashOf(forged)), "executed a transaction its source did not sign");
            assertFalse(transactions.contains(hashOf(stranger)), "executed a transaction of a non member");
        }
    }

    @Test
    public void aMemberSubmitsItsOwnTransaction() {
        // no committee before the start: the transaction got past the checks
        assertEquals(Result.NO_COMMITTEE, submit(transaction(1, 0, members.get(1)), 1));
    }

    @Test
    public void aTransactionOfAnotherMemberIsRefused() {
        // a valid transaction, submitted again by a member that has seen it
        assertEquals(Result.INVALID_SUBMIT, submit(transaction(1, 0, members.get(1)), 2));
    }

    @Test
    public void aTransactionTheSourceDidNotSignIsRefused() {
        assertEquals(Result.INVALID_SUBMIT, submit(transaction(1, 0, members.get(2)), 1));
    }

    @Test
    public void alteredTransactionsAreRefused() {
        var valid = transaction(1, 0, members.get(1));

        assertEquals(Result.INVALID_SUBMIT, submit(valid.toBuilder().setNonce(1).build(), 1));
        assertEquals(Result.INVALID_SUBMIT, submit(valid.toBuilder().setContent(ByteString.EMPTY).build(), 1));
        assertEquals(Result.INVALID_SUBMIT, submit(valid.toBuilder().clearSignature().build(), 1));
        assertEquals(Result.INVALID_SUBMIT, submit(valid.toBuilder().clearSource().build(), 1));
        assertEquals(Result.INVALID_SUBMIT,
                     submit(valid.toBuilder().setSignature(Sig.newBuilder().setCode(-1)).build(), 1));
    }

    /**
     * The other members may have taken a unit with its transaction, or be about to: their views change at other times.
     */
    @Test
    public void aSourceThatLeftIsKnownUntilTheReconfigurationAfterTheNext() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 7, 7, 7 });
        var visitor = new ControlledIdentifierMember(
        new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier());
        var transaction = Session.transactionOf(visitor.getId(), 0, message(0), visitor);
        var choam = choams.get(0);
        var views = choam.viewStateHolder();
        var without = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getLast(), 0.2, new ArrayList<>(members), 3);
        assertFalse(choam.isValid(transaction));

        views.addPendingView(DigestAlgorithm.DEFAULT.digest("with"),
                             new StaticContext<Member>(DigestAlgorithm.DEFAULT.getLast(), 0.2, List.of(visitor), 3));
        views.addPendingView(DigestAlgorithm.DEFAULT.digest("without"), without);
        assertTrue(choam.isValid(transaction));

        views.advancePendingViews();
        assertTrue(choam.isValid(transaction));

        views.advancePendingViews();
        assertFalse(choam.isValid(transaction));
    }

    /**
     * Records a limit, not a requirement: CHOAM keeps no record of what it executed. A change that rejects replays has to
     * change this test.
     */
    @Test
    public void knownLimitACommittedTransactionExecutesAgainWhenItsSourceResubmitsIt() {
        var transaction = commit();

        assertEquals(Result.INVALID_SUBMIT, submit(transaction, 2), "another member submits it");
        assertExecutedAgain(transaction, () -> submit(transaction, 1));
    }

    /**
     * Records a limit, not a requirement, as above: the transaction is valid, so the other members vouch for the unit.
     */
    @Test
    public void knownLimitACommittedTransactionExecutesAgainWhenACommitteeMemberPutsItInAUnit() {
        var transaction = commit();

        assertExecutedAgain(transaction, () -> produce(0, transaction));
    }

    // offers, as a client would when a producer refuses or drops it, until every member has executed it a second time
    private void assertExecutedAgain(Transaction transaction, Runnable offer) {
        assertTrue(Utils.waitForCondition(60_000, 50, () -> {
            offer.run();
            return executed.stream().allMatch(e -> e.stream().filter(hashOf(transaction)::equals).count() > 1);
        }), "not executed again by all: " + executed);
    }

    // a transaction of member 1, submitted until PUBLISHED and executed once by every member
    private Transaction commit() {
        routers.forEach(Router::start);
        choams.forEach(CHOAM::start);
        assertTrue(Utils.waitForCondition(60_000, 50, () -> choams.stream().allMatch(CHOAM::active)));
        var transaction = transaction(1, 0, members.get(1));
        assertTrue(Utils.waitForCondition(60_000, 50, () -> submit(transaction, 1) == Result.PUBLISHED));
        assertTrue(Utils.waitForCondition(60_000, 50, () -> executed.stream()
                                                                    .allMatch(e -> e.contains(hashOf(transaction)))));
        return transaction;
    }

    private Digest hashOf(Transaction transaction) {
        return CHOAM.hashOf(transaction, DigestAlgorithm.DEFAULT);
    }

    private ByteMessage message(int i) {
        return ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("message " + i)).build();
    }

    // straight to the producer of the member, as a member that does not check would
    private Result produce(int member, Transaction transaction) {
        return choams.get(member).committeeState().getCommittee().submit(transaction).getResult();
    }

    private Result submit(Transaction transaction, int from) {
        return choams.get(0).submit(transaction, members.get(from).getId()).getResult();
    }

    private Transaction transaction(int source, int nonce, Signer signer) {
        return Session.transactionOf(members.get(source).getId(), nonce, message(nonce), signer);
    }
}
