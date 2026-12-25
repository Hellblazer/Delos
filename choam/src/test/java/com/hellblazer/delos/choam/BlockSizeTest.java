/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.choam.proto.Executions;
import com.hellblazer.delos.choam.proto.Transaction;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The transactions of one round of consensus go into as many blocks as it takes for each to fit into a message.
 *
 * @author hal.hildebrand
 */
public class BlockSizeTest {

    private static Transaction transaction(int id, int size) {
        var content = new byte[size];
        content[0] = (byte) id;
        return Transaction.newBuilder().setContent(ByteString.copyFrom(content)).build();
    }

    private static void check(List<Transaction> transactions, int blocks) {
        var cut = Producer.blocksOf(transactions);
        assertEquals(blocks, cut.size());
        cut.forEach(b -> assertTrue(b.getExecutionsCount() > 0, "empty block"));
        assertEquals(transactions, cut.stream().flatMap(b -> b.getExecutionsList().stream()).toList());
    }

    @Test
    public void cutsWhereABlockIsFull() {
        var transactions = IntStream.range(0, 7).mapToObj(i -> transaction(i, 1024 * 1024)).toList();
        check(transactions, 4);
        assertTrue(Producer.blocksOf(transactions)
                           .stream()
                           .mapToInt(Executions::getSerializedSize)
                           .allMatch(size -> size <= Producer.MAX_BLOCK_BYTES));
    }

    @Test
    public void makesOneBlockOfWhatFits() {
        check(IntStream.range(0, 100).mapToObj(i -> transaction(i, 1024)).toList(), 1);
    }

    @Test
    public void givesALargerTransactionABlockOfItsOwn() {
        check(List.of(transaction(0, 10), transaction(1, Producer.MAX_BLOCK_BYTES), transaction(2, 10)), 3);
    }

    @Test
    public void makesNoBlockOfNothing() {
        check(List.of(), 0);
    }
}
