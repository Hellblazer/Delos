/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.delphinius;

import org.joou.ULong;

/**
 * A check for a time that the oracle has not come to, so that it cannot say yet what holds then. With replicated state
 * this is common: the time of a recent write, taken as a token, is ahead of a member that has not applied that write.
 * The same check is answered once {@link #now()} has come to {@link #time()}.
 *
 * @author hal.hildebrand
 * @see Oracle#check(Oracle.Assertion, ULong)
 */
public class FutureCheckRefusedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final ULong now;
    private final ULong time;

    public FutureCheckRefusedException(ULong time, ULong now) {
        super("Cannot answer a check for time %s yet: it is %s here".formatted(time, now));
        this.time = time;
        this.now = now;
    }

    /**
     * @return the time of the oracle when it refused
     */
    public ULong now() {
        return now;
    }

    /**
     * @return the time of the refused check
     */
    public ULong time() {
        return time;
    }
}
