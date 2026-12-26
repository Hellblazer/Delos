/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.FirstSight.Verdict;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.identifier.Identifier;

import java.util.Optional;

/**
 * Compares the log that an identifier presents with those that its replicas have. Only the establishment events count, as
 * they give the keys.
 * <p>
 * A log that goes on from the presented one shows by itself that the presented keys were replaced, since a rotation needs
 * the next key. One replica that has it is enough. A log with another rotation in some place needs more than t replicas,
 * as one that is faulty may work with a thief.
 * <p>
 * Of an event that is stored more than t honest replicas know. So the presented log is taken only once those that have
 * another one and those that did not answer are t at most: then no conflicting event is stored, and no later one either.
 *
 * @author hal.hildebrand
 */
final class LogComparison {
    private final DigestAlgorithm       algorithm;
    private final Identifier            identifier;
    private final Optional<KeyLogs.Log> presented;
    private final int                   tolerance;
    private       int                   conflicting;
    private       boolean               replaced;
    private       int                   unanswered;

    /**
     * @param replicas  - how many replicas the identifier has
     * @param tolerance - how many of them can be faulty
     */
    LogComparison(Identifier identifier, KERL_ presented, int replicas, int tolerance, DigestAlgorithm algorithm) {
        this.identifier = identifier;
        this.algorithm = algorithm;
        this.tolerance = tolerance;
        this.unanswered = replicas;
        this.presented = KeyLogs.read(identifier, presented, algorithm).filter(l -> !l.events().isEmpty());
    }

    /**
     * @param answer - the log that one more replica has, without events if the identifier is unknown there. One that is
     *               not valid is no answer
     */
    synchronized Verdict add(KERL_ answer) {
        if (presented.isPresent()) {
            KeyLogs.read(identifier, answer, algorithm).ifPresent(log -> {
                unanswered--;
                var ours = presented.get().establishments();
                var theirs = log.establishments();
                if (KeyLogs.Log.begins(theirs, ours)) {
                    return; // the same, or an earlier one
                }
                if (KeyLogs.Log.begins(ours, theirs)) {
                    replaced = true;
                } else {
                    conflicting++;
                }
            });
        }
        return verdict();
    }

    /** @return what follows from the answers so far. RETRY means that they do not tell */
    synchronized Verdict verdict() {
        if (presented.isEmpty() || replaced || conflicting > tolerance) {
            return Verdict.REFUSE;
        }
        return conflicting + unanswered <= tolerance ? Verdict.TAKE : Verdict.RETRY;
    }
}
