/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal.memberships;

import com.hellblazer.delos.cryptography.Digest;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * What this member gives to each of the others of the epochs that they have lost: the answer to one request at a time,
 * and over some time no more bytes a second than {@link #RATE}. An answer counts for {@link #LEAST} at least, for what
 * reading the log for it costs.
 *
 * @author hal.hildebrand
 */
final class Allowance {
    static final int RATE  = 16 * 1024 * 1024;
    /** The bytes an answer counts for at least */
    static final int LEAST = 4 * 1024;
    /** How far ahead of the rate a member may be, so that small answers follow one another */
    static final long AHEAD = TimeUnit.MILLISECONDS.toNanos(100);

    private final Set<Digest>       answering = new HashSet<>();
    // when all that a member was given would have been given at the rate
    private final Map<Digest, Long> given     = new HashMap<>();
    private final LongSupplier      nanoTime;

    Allowance(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    /** @return false if the member has to wait. If not, {@link #end} has to follow */
    synchronized boolean begin(Digest member) {
        final var until = given.get(member);
        return (until == null || until - nanoTime.getAsLong() <= AHEAD) && answering.add(member);
    }

    synchronized void end(Digest member, int size) {
        final var now = nanoTime.getAsLong();
        final var until = given.get(member);
        given.put(member, (until == null || until - now < 0 ? now : until)
                          + TimeUnit.SECONDS.toNanos(1) * Math.max(size, LEAST) / RATE);
        answering.remove(member);
    }
}
