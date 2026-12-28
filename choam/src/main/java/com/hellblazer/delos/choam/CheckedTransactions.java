/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Checks the signatures of transactions, and remembers the last good ones. A member sees most transactions more than once:
 * when they are submitted to it, when they are submitted again, and in the units of the others.
 * <p>
 * They are remembered by all that is in them. The hash of a transaction does not cover its signature, so by that hash a
 * member that has the genuine one would take one with another signature, and the others would not.
 *
 * @author hal.hildebrand
 */
class CheckedTransactions {
    static final int MOST = 16 * 1024;

    private final DigestAlgorithm      algorithm;
    private final Map<Digest, Boolean> good; // guarded by itself, the one longest unused first

    CheckedTransactions(DigestAlgorithm algorithm) {
        this(algorithm, MOST);
    }

    CheckedTransactions(DigestAlgorithm algorithm, int most) {
        this.algorithm = algorithm;
        this.good = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Digest, Boolean> eldest) {
                return size() > most;
            }
        };
    }

    /**
     * @param source - of the transaction, which is up to the caller to look up
     * @return whether the source signed the transaction
     */
    boolean isSigned(Transaction transaction, Verifier source) {
        final var all = algorithm.digest(transaction.toByteString());
        synchronized (good) {
            if (good.get(all) != null) {
                return true;
            }
        }
        if (!Session.verify(transaction, source)) {
            return false;
        }
        synchronized (good) {
            good.put(all, true);
        }
        return true;
    }
}
