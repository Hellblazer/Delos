/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy;

/**
 * Marks a failure to answer: it says nothing about what is in a log, and must not be passed on as if it did
 *
 * @author hal.hildebrand
 */
public interface Unanswered {

    /** Throw the failure if it is one to answer */
    static void rethrow(Throwable failure) {
        if (failure instanceof Unanswered && failure instanceof RuntimeException e) {
            throw e;
        }
    }
}
