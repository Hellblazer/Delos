/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.cryptography.Digest;
import org.joou.ULong;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Executor interface for CHOAM transaction processing. Implementations receive transaction
 * execution callbacks at various points in the block lifecycle (begin block, execute, end block, genesis).
 *
 * @author hal.hildebrand
 */
@FunctionalInterface
public interface TransactionExecutor {
    /** Throws if this executor cannot go on from its state. The member then stops, as it does if endBlock throws */
    default void beginBlock(ULong height, Digest hash) {
    }

    default void endBlock(ULong height, Digest hash) {
    }

    /** What this throws is logged, and the block goes on. An executor that has lost its state refuses to end the block */
    @SuppressWarnings("rawtypes")
    void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete);

    default void genesis(Digest hash, List<Transaction> initialization) {
    }

    /**
     * How far this executor has got, by the state it holds. CHOAM asks when it starts on a block store that is not empty,
     * and executes the stored blocks after it. An executor whose state outlives the process must implement this: without
     * an answer, CHOAM takes it to have no state and executes the stored chain from the last checkpoint, or the genesis.
     *
     * @return the last block this executor began, null if it holds no state
     */
    default Executed lastExecuted() {
        return null;
    }

    /**
     * @param height      - of the block
     * @param block       - the hash of the block
     * @param transaction - the index of the last transaction of the block that is executed, negative if none is
     */
    record Executed(ULong height, Digest block, int transaction) {
    }
}
