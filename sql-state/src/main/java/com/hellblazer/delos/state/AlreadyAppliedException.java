/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import java.io.Serial;

/**
 * The outcome of a transaction whose idempotency key is already recorded: the work was not executed, because an earlier
 * transaction with the same key applied it. It carries the first application's result when that was kept. The keyed
 * methods of {@link Mutator} turn such a result back into a normal completion, so their callers see this exception only
 * when there is no result to give them.
 *
 * @author hal.hildebrand
 */
public class AlreadyAppliedException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final           IdempotencyKey key;
    private final           boolean        hasResult;
    private final transient Object         result;

    AlreadyAppliedException(IdempotencyKey key, boolean hasResult, Object result) {
        super("Already applied, idempotency key: " + key);
        this.key = key;
        this.hasResult = hasResult;
        this.result = result;
    }

    public IdempotencyKey key() {
        return key;
    }

    /**
     * @return true if {@link #result()} is the first application's result, which may itself be null
     */
    public boolean hasResult() {
        return hasResult;
    }

    /**
     * @return the first application's result in the shape this transaction would have returned it: a
     * {@link SqlStateMachine.CallResult} with the out values and no result sets for a call, the update counts for a
     * batch, and so on
     */
    public Object result() {
        return result;
    }
}
