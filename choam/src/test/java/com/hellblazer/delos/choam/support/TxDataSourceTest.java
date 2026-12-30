/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.choam.proto.Assemblies;
import com.hellblazer.delos.choam.proto.SignedJoin;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.proto.UnitData;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * @author hal.hildebrand
 */
public class TxDataSourceTest {

    /** Near its end an epoch has no unit left for a transaction. One that comes then waits for the next epoch */
    @Test
    public void aTransactionAfterTheLastUnitIsAReasonToGoOnToTheNextEpoch() throws Exception {
        var ds = new TxDataSource(mock(Member.class), 2, null, 1024, Duration.ofMillis(1), 100);
        var told = new AtomicInteger();
        ds.whenFilled(told::incrementAndGet);
        ds.getData();
        ds.getData();
        assertFalse(ds.hasData());

        var txn = Transaction.newBuilder().setContent(ByteString.copyFromUtf8("one")).build();
        assertTrue(ds.offer(txn), "refused, though the next epoch can carry it");
        assertEquals(1, told.get());
        assertTrue(ds.hasData());
        assertEquals(List.of(), take(ds), "in a unit too many");
        assertTrue(ds.hasData());

        ds.reset();
        assertEquals(List.of("one"), take(ds));
        assertFalse(ds.hasData());
    }

    /** The next epoch or committee has room for what is refused, and comes only if members go on */
    @Test
    public void whatIsRefusedIsAReasonToGoOn() throws Exception {
        var ds = new TxDataSource(mock(Member.class), 2, null, 1024, Duration.ofMillis(1), 100);
        var told = new AtomicInteger();
        ds.whenFilled(told::incrementAndGet);
        ds.lastEpoch();
        ds.getData();
        ds.getData();
        assertFalse(ds.hasData());

        assertFalse(ds.offer(Transaction.newBuilder().setContent(ByteString.copyFromUtf8("one")).build()));
        assertEquals(1, told.get());
        assertTrue(ds.hasData());
        assertEquals(List.of(), take(ds));
        assertTrue(ds.hasData(), "nothing waits, and the one who submitted it is not served yet");

        ds.reset();
        assertFalse(ds.hasData());
    }

    /** What a member that rests goes by: whether there is something to say, and that it is told when there is */
    @Test
    public void tellsWhenThereIsSomethingToSay() {
        var busy = new AtomicBoolean();
        var ds = new TxDataSource(mock(Member.class), 100, null, 1024,
                                  Duration.ofSeconds(10), 100, busy::get);
        var told = new AtomicInteger();
        ds.whenFilled(() -> {
            assertTrue(ds.hasData(), "told before there is anything");
            told.incrementAndGet();
        });
        assertFalse(ds.hasData());
        // nothing is waited for, as what comes after this has another unit made
        assertTimeout(Duration.ofSeconds(5), () -> assertTrue(ds.getData().isEmpty(), "data that says nothing"));

        var txn = Transaction.newBuilder().setContent(ByteString.copyFromUtf8("one")).build();
        assertTrue(ds.offer(txn));
        ds.getData();
        assertFalse(ds.hasData());
        assertTrue(ds.offer(Assemblies.getDefaultInstance()));
        ds.getData();
        assertTrue(ds.offer(Assemblies.getDefaultInstance()));
        ds.getData();
        ds.offerAgain(List.of(txn));
        assertEquals(4, told.get());

        // they are not taken any more, so they are no reason to go on
        ds.drain();
        assertFalse(ds.hasData());
        busy.set(true);
        assertTrue(ds.hasData());
    }

    /** A member that is behind makes up for many units in a row. What there is to say goes with them */
    @Test
    public void doesNotWaitForOneThatIsBehind() {
        var ds = new TxDataSource(mock(Member.class), 100, null, 1024, Duration.ofSeconds(30), 100);
        assertTimeout(Duration.ofSeconds(10), () -> {
            assertTrue(ds.getDataAtOnce().isEmpty());
            assertTrue(ds.offer(Transaction.newBuilder().setContent(ByteString.copyFromUtf8("one")).build()));
            assertFalse(ds.getDataAtOnce().isEmpty());
            assertTrue(ds.getDataAtOnce().isEmpty());
        });
    }

    @Test
    public void oneSubmitterLeavesRoomForTheOthers() {
        var ds = new TxDataSource(mock(Member.class), 3, null, 1024, Duration.ofMillis(1), 100);
        var content = ByteString.copyFrom(new byte[100]);
        var busy = Transaction.newBuilder().setSource(DigestAlgorithm.DEFAULT.getOrigin().toDigeste()).setContent(content);
        while (ds.offer(busy.build())) {
            // until refused
        }
        var other = Transaction.newBuilder().setSource(DigestAlgorithm.DEFAULT.getLast().toDigeste()).setContent(content);
        assertTrue(ds.offer(other.build()), "refused with nothing waiting");
        assertFalse(ds.offer(busy.build()));
    }

    @Test
    public void func() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        TxDataSource ds = new TxDataSource(new ControlledIdentifierMember(stereotomy.newIdentifier()), 100, null, 1024,
                                           Duration.ofMillis(100), 100);
        Transaction tx = Transaction.newBuilder()
                                    .setContent(ByteString.copyFromUtf8("Give me food or give me slack or kill me"))
                                    .build();
        int count = 0;
        while (ds.offer(tx)) {
            count++;
        }
        assertEquals(2277, count, "99 of 100 batches: a submitter leaves the last one to the others");
        assertEquals(2277, ds.getRemainingTransactions());

        var data = ds.getData();
        assertNotNull(data);
        assertEquals(1012, data.size());

        assertTrue(ds.offer(tx), "there is room for what comes in place of the batch taken");

        data = ds.getData();
        assertNotNull(data);
        assertEquals(1012, data.size());

        data = ds.getData();
        assertNotNull(data);
        assertEquals(1012, data.size());

        data = ds.getData();
        assertNotNull(data);
        assertEquals(1012, data.size());

        data = ds.getData();
        assertNotNull(data);
        assertEquals(1012, data.size());

        data = ds.getData();
        assertNotNull(data);
        assertEquals(1012, data.size());

        for (int i = 0; i < 93; i++) {
            data = ds.getData();
            assertNotNull(data);
            assertEquals(1012, data.size());
        }

        assertEquals(1, ds.getRemainingTransactions());
        assertEquals(1, take(ds).size());
        assertTrue(ds.offer(tx), "there is room for the next epoch");

        data = ds.getData();
        assertNotNull(data);
        assertEquals(0, data.size(), "the epoch's units have all been made");

        ds.reset();
        assertEquals(1, take(ds).size());
        assertEquals(0, ds.getRemainingTransactions());
    }

    /** Small transactions, whose tags and lengths add up. The other members refuse a unit over the limit */
    @Test
    public void unitOfManySmallTransactionsIsWithinTheLimit() throws Exception {
        var limit = 1024 * 1024;
        var ds = dataSource(2, 100_000, limit);
        var small = tx("x".repeat(20));
        for (int i = 0; i < 60_000; i++) {
            assertTrue(ds.offer(small));
        }
        var data = ds.getData();
        assertTrue(data.size() > limit - 100, "not filled: " + data.size());
        assertTrue(data.size() <= limit, "too large: " + data.size());
    }

    @Test
    public void unitIsWithinTheLimitHoweverManyAssembliesWait() throws Exception {
        var batch = 1024;
        var ds = dataSource(100, 10, batch);
        var assembly = Assemblies.newBuilder().addJoins(SignedJoin.newBuilder().setMember(
        DigestAlgorithm.DEFAULT.digest("member").toDigeste())).build();
        for (int i = 0; i < 10_000; i++) {
            ds.offer(assembly);
        }
        var assemblies = 0;
        for (int i = 0; i < 20; i++) {
            var data = ds.getData();
            assertTrue(data.size() < TxDataSource.maxUnitSize(batch) - 16 * 1024, "too large: " + data.size());
            var unit = UnitData.parseFrom(data);
            assemblies += unit.getAssembliesCount();
        }
        assertEquals(10_000, assemblies);
    }

    /** No unit can take it, so it would hold up all that is offered after it */
    /** These are not refused for want of room, as they had been taken before */
    @Test
    public void whatIsOfferedAgainComesFirst() throws Exception {
        var ds = dataSource(1, 1, 1024);
        assertTrue(ds.offer(tx("new")));
        var before = List.of(tx("a"), tx("b".repeat(600)), tx("c".repeat(600)));

        ds.offerAgain(before);

        assertEquals(List.of("a", "b".repeat(600)), take(ds));
        assertEquals(List.of("c".repeat(600)), take(ds));
        assertEquals(List.of("new"), take(ds));
        assertEquals(0, ds.getRemainingTransactions());
    }

    @Test
    public void refusesATransactionThatFitsIntoNoUnit() throws Exception {
        var ds = dataSource(10, 10, 1024);
        var large = tx("x".repeat(1024));
        assertFalse(ds.fits(large));
        assertFalse(ds.offer(large));
        assertTrue(ds.offer(tx("a")));
        assertEquals(List.of("a"), take(ds));
    }

    @Test
    public void unitFitsIntoAMessageWhateverTheParameters() throws Exception {
        var ds = dataSource(10, 10, 200 * 1024 * 1024);
        var large = tx("x".repeat(1536 * 1024));
        assertTrue(ds.offer(large));
        assertTrue(ds.offer(large));
        assertEquals(1, take(ds).size());
        assertEquals(1, take(ds).size());
        assertTrue(TxDataSource.maxUnitSize(200 * 1024 * 1024) < 3 * 1024 * 1024);
    }

    /**
     * The data source is reset at every epoch change. A transaction it accepted and has not yet put into a unit has to
     * go into a unit of a later epoch: the submitter was told it was published.
     */
    @Test
    public void resetKeepsWhatWasNotTaken() throws Exception {
        var ds = dataSource(10, 2);
        for (var name : List.of("a", "b", "c", "d", "e")) {
            assertTrue(ds.offer(tx(name)));
        }
        assertEquals(List.of("a", "b"), take(ds));

        ds.reset();

        assertEquals(3, ds.getRemainingTransactions());
        var taken = new ArrayList<String>();
        for (int i = 0; i < 3; i++) {
            taken.addAll(take(ds));
        }
        assertEquals(List.of("c", "d", "e"), taken);
        assertEquals(0, ds.getRemainingTransactions());
    }

    @Test
    public void resetRestoresTheEpochBudget() throws Exception {
        var ds = dataSource(2, 2);
        assertTrue(ds.offer(tx("a")));
        assertEquals(List.of("a"), take(ds));
        assertTrue(ds.offer(tx("b")));
        assertEquals(List.of("b"), take(ds));
        assertTrue(ds.offer(tx("c")), "there is room in the queue");
        assertEquals(List.of(), take(ds), "the epoch's two units are taken");
        ds.reset();

        // c was carried over, and the queue still holds two batches of two, c included
        assertTrue(ds.offer(tx("d")));
        assertTrue(ds.offer(tx("e")));
        assertTrue(ds.offer(tx("f")));
        assertFalse(ds.offer(tx("refused")), "two batches of two are the whole of the queue");
        assertEquals(List.of("c", "d"), take(ds));
        assertEquals(List.of("e", "f"), take(ds));
        assertEquals(List.of(), take(ds));
    }

    /** Nothing accepted then may wait for an epoch that carries none: its submitter would be told it was published */
    @Test
    public void theLastEpochTakesOnlyWhatItsOwnUnitsHaveRoomFor() throws Exception {
        var ds = dataSource(3, 2);
        assertTrue(ds.offer(tx("a")));
        assertEquals(List.of("a"), take(ds));
        ds.lastEpoch();
        for (var name : List.of("b", "c", "d", "e")) {
            assertTrue(ds.offer(tx(name)), name);
        }
        assertFalse(ds.offer(tx("refused")), "two units of two are left");
        assertEquals(List.of("b", "c"), take(ds));
        assertEquals(List.of("d", "e"), take(ds));
        assertFalse(ds.offer(tx("refused")), "no unit is left");
        assertTrue(ds.hasData(), "rests, though a transaction waits for the next committee");

        // it was not the last after all: the next committee is not chosen yet
        ds.reset();
        assertEquals(List.of(), take(ds));
        assertEquals(List.of(), take(ds));
        assertEquals(List.of(), take(ds));
        assertTrue(ds.offer(tx("f")), "refused, though there is another epoch");
    }

    private static TxDataSource dataSource(int maxElements, int maxBatchCount) throws Exception {
        return dataSource(maxElements, maxBatchCount, 1024);
    }

    private static TxDataSource dataSource(int maxElements, int maxBatchCount, int maxBatchByteSize) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        return new TxDataSource(new ControlledIdentifierMember(stereotomy.newIdentifier()), maxElements, null, maxBatchByteSize,
                                Duration.ofMillis(1), maxBatchCount);
    }

    private static Transaction tx(String name) {
        return Transaction.newBuilder().setContent(ByteString.copyFromUtf8(name)).build();
    }

    private static List<String> take(TxDataSource ds) throws InvalidProtocolBufferException {
        return UnitData.parseFrom(ds.getData())
                       .getTransactionsList()
                       .stream()
                       .map(t -> t.getContent().toStringUtf8())
                       .toList();
    }
}
