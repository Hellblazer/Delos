/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography.batch;

/**
 * Verifies each signature of a batch by itself, as the {@link FallbackBatchVerifier}. Bouncy Castle has no public
 * arithmetic of the points of Ed25519, which the check of a whole batch at once needs.
 *
 * @author hal.hildebrand
 */
public class BouncyCastleBatchVerifier implements BatchVerifier {
    private final FallbackBatchVerifier each = new FallbackBatchVerifier();

    @Override
    public boolean[] batchVerify(byte[][] messages, byte[][] signatures, byte[][] publicKeys) {
        return each.batchVerify(messages, signatures, publicKeys);
    }

    @Override
    public boolean isAvailable() {
        return each.isAvailable();
    }

    @Override
    public int minBatchSize() {
        return each.minBatchSize();
    }
}
