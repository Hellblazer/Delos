/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.membership.GroupIterator;
import com.hellblazer.delos.membership.Member;

import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * The committee members a transaction can be forwarded to, taken in turn. A member that could not take a transaction
 * loses its turns for a while: the submitter pays a backoff for every forward to it.
 *
 * @author hal.hildebrand
 */
class SubmissionTargets {
    static final Duration AVOIDANCE = Duration.ofSeconds(5);

    private final Map<Member, Long> avoidedSince = new ConcurrentHashMap<>();
    private final LongSupplier      nanoTime;
    private final GroupIterator     servers;
    private final int               size;

    SubmissionTargets(Collection<Member> members, LongSupplier nanoTime) {
        this.servers = new GroupIterator(members);
        this.size = members.size();
        this.nanoTime = nanoTime;
    }

    /**
     * Do not choose the member for the next {@link #AVOIDANCE}, unless there is no other.
     */
    void avoid(Member member) {
        avoidedSince.put(member, nanoTime.getAsLong());
    }

    boolean hasNext() {
        return servers.hasNext();
    }

    /**
     * @return the next member that is not being avoided, or the next in turn when all are
     */
    Member next() {
        var candidate = servers.next();
        // the order is shuffled between rounds, so it takes up to two rounds to have seen every member
        for (int i = 1; i < 2 * size && isAvoided(candidate); i++) {
            candidate = servers.next();
        }
        return candidate;
    }

    private boolean isAvoided(Member member) {
        var since = avoidedSince.get(member);
        if (since == null) {
            return false;
        }
        if (nanoTime.getAsLong() - since < AVOIDANCE.toNanos()) {
            return true;
        }
        avoidedSince.remove(member, since);
        return false;
    }
}
