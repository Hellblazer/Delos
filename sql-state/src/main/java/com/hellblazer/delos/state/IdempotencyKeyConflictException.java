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
 * The outcome of a transaction whose idempotency key is recorded for a different write. It was not executed, and it will
 * not be: a key names one write. Retrying cannot help.
 *
 * @author hal.hildebrand
 */
public class IdempotencyKeyConflictException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final transient IdempotencyKey key;

    IdempotencyKeyConflictException(IdempotencyKey key) {
        super("Idempotency key recorded for a different write: " + key);
        this.key = key;
    }

    public IdempotencyKey key() {
        return key;
    }
}
