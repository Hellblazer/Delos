/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.identifier.Identifier;

import java.util.HashMap;
import java.util.Map;

/**
 * The key logs that others have of a member which the view has installed, and whose keys are not known here. The view has
 * decided on it, so it goes by its log if more of the successors of this node have it than can be faulty. Without that,
 * a node that could not compare the log at first sight would not take what the member signs, and would be shunned for not
 * answering its accusations.
 *
 * @author hal.hildebrand
 */
class MemberLogs {
    private final DigestAlgorithm                                algorithm;
    private final Map<Identifier, Map<Digest, GatewayLogs.Log>> offered = new HashMap<>();
    private       Digest                                         view;

    MemberLogs(DigestAlgorithm algorithm) {
        this.algorithm = algorithm;
    }

    /**
     * @param view      - the one that is installed. What was offered in another one is dropped
     * @param from      - a successor of this node. Its last log counts
     * @param events    - the whole log
     * @param tolerance - how many of the successors can be faulty
     * @return whether more than that have this log, and none goes on from it
     */
    synchronized boolean agreed(Digest view, Identifier identifier, Digest from, KERL_ events, int tolerance) {
        if (!view.equals(this.view)) {
            offered.clear();
            this.view = view;
        }
        var read = GatewayLogs.read(events, algorithm).filter(l -> l.identifier().equals(identifier));
        if (read.isEmpty()) {
            return false;
        }
        var log = read.get();
        var logs = offered.computeIfAbsent(identifier, _ -> new HashMap<>());
        logs.put(from, log.withoutEvents());
        var agreed = logs.values().stream().allMatch(l -> l.precedes(log) || !log.precedes(l))
        && logs.values().stream().filter(l -> l.precedes(log) && log.precedes(l)).count() > tolerance;
        if (agreed) {
            offered.remove(identifier);
        }
        return agreed;
    }
}
