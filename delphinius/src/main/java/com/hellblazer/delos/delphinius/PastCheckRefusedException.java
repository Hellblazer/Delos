/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.delphinius;

/**
 * A check for a past time that the oracle will not answer, as the answer depends on how things were then, which is not
 * kept. It is not a failure of the database: asking again for the same time gets the same refusal.
 *
 * @author hal.hildebrand
 * @see Oracle#check(Oracle.Assertion, org.joou.ULong)
 */
public class PastCheckRefusedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final long time;

    public PastCheckRefusedException(long time) {
        super(("Cannot answer a check for time %s: since then a mapping was made or removed, or a subject or object "
        + "was deleted with its grants, and no history of that is kept").formatted(Long.toUnsignedString(time)));
        this.time = time;
    }

    /**
     * @return the time of the refused check
     */
    public long time() {
        return time;
    }
}
