/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.google.protobuf.ByteString;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Objects;

/**
 * The caller's name for one logical write. Every attempt at the write carries the same key, and the state machine
 * executes at most one of them while it remembers the key (see {@link SqlStateMachine}). A key names one write: a
 * different write sent under a recorded key is not executed.
 *
 * @author hal.hildebrand
 */
public record IdempotencyKey(ByteString bytes) {

    public static final  int          MAX_BYTES = 128;
    private static final int          RANDOM    = 16;
    private static final SecureRandom ENTROPY   = new SecureRandom();

    public IdempotencyKey {
        Objects.requireNonNull(bytes, "bytes cannot be null");
        if (bytes.isEmpty() || bytes.size() > MAX_BYTES) {
            throw new IllegalArgumentException(
            "An idempotency key is 1 to " + MAX_BYTES + " bytes, not " + bytes.size());
        }
    }

    public static IdempotencyKey of(byte[] bytes) {
        return new IdempotencyKey(ByteString.copyFrom(bytes));
    }

    /**
     * @return a new key that no other caller will produce
     */
    public static IdempotencyKey random() {
        var bytes = new byte[RANDOM];
        ENTROPY.nextBytes(bytes);
        return of(bytes);
    }

    @Override
    public String toString() {
        return HexFormat.of().formatHex(bytes.toByteArray());
    }
}
