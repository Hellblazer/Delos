/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.cryptography.Digest;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The calls to other members that are open outside the view, by the member that is called and the one it is about
 *
 * @author hal.hildebrand
 */
class Asides {
    private final ConcurrentMap<Digest, Set<Digest>> open = new ConcurrentHashMap<>();

    /** @return false if there is such a call already, or as many to the member as the limit */
    boolean begin(Digest to, Digest about, int limit) {
        var added = new AtomicBoolean();
        open.compute(to, (_, calls) -> {
            var now = calls == null ? new HashSet<Digest>() : calls;
            added.set(now.size() < limit && now.add(about));
            return now.isEmpty() ? null : now;
        });
        return added.get();
    }

    void end(Digest to, Digest about) {
        open.computeIfPresent(to, (_, calls) -> {
            calls.remove(about);
            return calls.isEmpty() ? null : calls;
        });
    }
}
