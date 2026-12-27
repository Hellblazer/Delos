/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.processing.Delegations;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The logs of an identifier that its replicas answer, and the current state that follows from them if they are not the
 * same, as while an event spreads.
 * <p>
 * A log counts if a majority of the replicas have it or an earlier one. Of 3t + 1 replicas, t faulty, an event that is
 * stored has been taken by at least t + 1 honest ones. The log of an event that conflicts with it is then supported by
 * 2t at most, which is no majority.
 * <p>
 * This does not hold for an event that goes on from the stored one. A rotation needs the next key, so one replica that
 * has it is enough. An interaction needs the current key only, which may be stolen, so it counts if t + 1 replicas have
 * it, one of them honest.
 *
 * @author hal.hildebrand
 */
final class KeyLogs {
    private static final Logger log = LoggerFactory.getLogger(KeyLogs.class);

    private final DigestAlgorithm            algorithm;
    private final List<Log>                  answers = new ArrayList<>();
    private final Identifier                 identifier;
    private final int                        majority;
    private final Map<KERL_, Optional<Log>> read    = new HashMap<>();
    private final int                        tolerance;

    /** @param tolerance - how many replicas can be faulty */
    KeyLogs(Identifier identifier, int majority, int tolerance, DigestAlgorithm algorithm) {
        this.identifier = identifier;
        this.majority = majority;
        this.tolerance = tolerance;
        this.algorithm = algorithm;
    }

    /**
     * @param answer - the log that one more replica has. It has no events if the identifier is unknown there. A log that
     *               is not valid counts for nothing
     * @return the current state, or empty as long as the answers do not tell it
     */
    Optional<KeyState> add(KERL_ answer) {
        return told(answer).map(Log::state);
    }

    /** @return the log that the current state is of, see {@link #add} */
    synchronized Optional<Log> told(KERL_ answer) {
        read.computeIfAbsent(answer, a -> read(identifier, a, algorithm)).ifPresent(answers::add);
        Log furthest = null;
        for (var l : answers) {
            if (l.events.isEmpty() || answers.stream().filter(a -> a.precedes(l)).count() < majority
            || l.endsWithInteraction() && answers.stream().filter(a -> a.has(l)).count() <= tolerance) {
                continue;
            }
            if (furthest == null || furthest.precedes(l)) {
                furthest = l;
            } else if (!l.precedes(furthest)) {
                log.warn("Conflicting logs of: {}", identifier);
                return Optional.empty();
            }
        }
        return Optional.ofNullable(furthest);
    }

    /** @return the log, if it is one of the identifier and every event in it is valid */
    static Optional<Log> read(Identifier identifier, KERL_ answer, DigestAlgorithm algorithm) {
        var kerl = new MemKERL(algorithm, Delegations.NOT_CHECKED);
        var events = new ArrayList<Digest>();
        var establishments = new ArrayList<Digest>();
        var keyEvents = new ArrayList<KeyEvent>();
        var states = new ArrayList<KeyState>();
        try {
            for (var e : answer.getEventsList()) {
                var event = ProtobufEventFactory.from(e).event();
                // an event that is there twice would make the log look longer
                if (!identifier.equals(event.getIdentifier())
                || event.getSequenceNumber().longValue() != events.size()) {
                    log.warn("The log of: {} has event: {} in place: {}", identifier, event.getCoordinates(),
                             events.size());
                    return Optional.empty();
                }
                states.add(kerl.append(event));
                keyEvents.add(event);
                var hash = event.hash(algorithm);
                events.add(hash);
                if (event instanceof EstablishmentEvent) {
                    establishments.add(hash);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Invalid log of: {}", identifier, e);
            return Optional.empty();
        }
        return Optional.of(new Log(events, establishments, keyEvents, states));
    }

    /**
     * @param events         - the hash of each event
     * @param establishments - of these, the establishment events
     * @param keyEvents      - the events themselves
     * @param states         - the state after each event
     */
    record Log(List<Digest> events, List<Digest> establishments, List<KeyEvent> keyEvents, List<KeyState> states) {
        static boolean begins(List<Digest> beginning, List<Digest> all) {
            return beginning.size() <= all.size() && beginning.equals(all.subList(0, beginning.size()));
        }

        /** @return the state after the last event, null if there is none */
        KeyState state() {
            return states.isEmpty() ? null : states.getLast();
        }

        /** @return the log as it was after so many events */
        Log first(int count) {
            var kept = (int) keyEvents.subList(0, count).stream().filter(EstablishmentEvent.class::isInstance).count();
            return new Log(events.subList(0, count), establishments.subList(0, kept), keyEvents.subList(0, count),
                           states.subList(0, count));
        }

        private boolean endsWithInteraction() {
            return !events.getLast().equals(establishments.getLast());
        }

        /** @return true if this log begins with all events of the other one */
        private boolean has(Log other) {
            return begins(other.events, events);
        }

        /**
         * @return true if the other log is this one, or goes on from it. A rotation supersedes the interactions after
         * the establishment event before it, so with a later rotation in the other log these need not be the same
         */
        private boolean precedes(Log other) {
            return establishments.size() < other.establishments.size() ? begins(establishments, other.establishments)
                                                                       : begins(events, other.events);
        }
    }
}
