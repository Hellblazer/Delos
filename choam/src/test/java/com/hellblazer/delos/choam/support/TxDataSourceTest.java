/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.proto.UnitData;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class TxDataSourceTest {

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
        assertEquals(2400, count);
        assertEquals(2400, ds.getRemainingTransactions());

        var data = ds.getData();
        assertNotNull(data);
        assertEquals(1056, data.size());

        assertFalse(ds.offer(tx));

        data = ds.getData();
        assertNotNull(data);
        assertEquals(1056, data.size());

        data = ds.getData();
        assertNotNull(data);
        assertEquals(1056, data.size());

        data = ds.getData();
        assertNotNull(data);
        assertEquals(1056, data.size());

        data = ds.getData();
        assertNotNull(data);
        assertEquals(1056, data.size());

        data = ds.getData();
        assertNotNull(data);
        assertEquals(1056, data.size());

        for (int i = 0; i < 94; i++) {
            data = ds.getData();
            assertNotNull(data);
            assertEquals(1056, data.size());
        }

        assertEquals(0, ds.getRemainingTransactions());

        data = ds.getData();
        assertNotNull(data);
        assertEquals(0, data.size());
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
        assertFalse(ds.offer(tx("refused")), "the epoch's two units are taken");

        ds.reset();
        assertTrue(ds.offer(tx("c")));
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

    private static TxDataSource dataSource(int maxElements, int maxBatchCount) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        return new TxDataSource(new ControlledIdentifierMember(stereotomy.newIdentifier()), maxElements, null, 1024,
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
