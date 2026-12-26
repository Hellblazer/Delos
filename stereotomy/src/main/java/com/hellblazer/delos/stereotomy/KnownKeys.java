/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SigningThreshold;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.stereotomy.KERL.EventWithAttachments;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;

/**
 * The keys that this node knows of others, from its own copy of their key event logs. A statement counts here if it is
 * signed with the current keys. A key that was replaced stops to count as soon as this node has the rotation.
 * <p>
 * The first of two conflicting events is kept, as KERI has it. So the copy should be on disk, or a restart would forget
 * which one was first.
 *
 * @author hal.hildebrand
 */
public class KnownKeys implements Verifiers {
    private static final Logger log = LoggerFactory.getLogger(KnownKeys.class);

    private final KERL.AppendKERL                                 kerl;
    /** The last establishment events, as they are read for each note in each round of gossip */
    private final ConcurrentMap<Identifier, EstablishmentSeal> last = new ConcurrentHashMap<>();

    /**
     * @param kerl - the copy of this node. Nothing else is asked, so it answers at once. New events have to come through
     *             {@link #learn(Identifier, KERL_)}
     */
    public KnownKeys(KERL.AppendKERL kerl) {
        this.kerl = kerl;
    }

    /**
     * @param after - an event of the identifier, or null for all
     * @param limit - the most events to return
     * @return the events of the identifier that follow, the first one first, up to the last establishment event. All
     * from the inception on if the event is not in the log
     */
    @Override
    public KERL_ eventsAfter(Identifier identifier, Digest after, int limit) {
        var events = new ArrayList<EventWithAttachments>();
        var state = kerl.getKeyState(identifier);
        for (var at = state == null ? null : kerl.getKeyEvent(state.getLastEstablishmentEvent());
             at != null && !at.hash(kerl.getDigestAlgorithm()).equals(after); at = previous(at)) {
            events.add(new EventWithAttachments(at, kerl.getAttachment(at.getCoordinates())));
        }
        Collections.reverse(events);
        return KERL_.newBuilder()
                    .addAllEvents(events.stream().limit(limit).map(EventWithAttachments::toKeyEvente).toList())
                    .build();
    }

    /** The establishment event of the current keys, or empty if the identifier is unknown */
    @Override
    public Optional<EstablishmentSeal> establishment(Identifier identifier) {
        return Optional.ofNullable(last.computeIfAbsent(identifier, this::read));
    }

    private EstablishmentSeal read(Identifier identifier) {
        var state = kerl.getKeyState(identifier);
        return state == null ? null : EstablishmentSeal.of(kerl.getKeyEvent(state.getLastEstablishmentEvent()),
                                                           kerl.getDigestAlgorithm());
    }

    /**
     * Take the events that are new here and valid. One that is refused does not end it: a rotation that follows the last
     * establishment event is good whatever interactions were stored in between.
     *
     * @return true if the identifier has other keys now
     */
    @Override
    public boolean learn(Identifier identifier, KERL_ events) {
        var before = establishment(identifier);
        for (var e : events.getEventsList()) {
            try {
                var event = ProtobufEventFactory.from(e).event();
                if (!identifier.equals(event.getIdentifier())) {
                    log.warn("Event: {} is not one of: {}", event.getCoordinates(), identifier);
                    break;
                }
                kerl.append(event);
            } catch (RuntimeException refused) {
                log.info("Refused an event of: {} : {}", identifier, refused.toString());
            }
        }
        return !before.equals(Optional.ofNullable(last.compute(identifier, (i, _) -> read(i))));
    }

    /**
     * Ask for the events after the last establishment event until there is another one. An answer may hold only some.
     *
     * @param source - gives the events that follow the one with the digest, or all if it is null
     * @return true if the identifier has other keys now
     */
    @Override
    public boolean learn(Identifier identifier, Function<Digest, KERL_> source) {
        var after = establishment(identifier).map(EstablishmentSeal::digest).orElse(null);
        var reached = -1L;
        while (true) {
            var answer = source.apply(after);
            if (learn(identifier, answer)) {
                return true;
            }
            if (answer.getEventsCount() == 0) {
                return false;
            }
            var end = ProtobufEventFactory.from(answer.getEvents(answer.getEventsCount() - 1)).event();
            var digest = end.hash(kerl.getDigestAlgorithm());
            var held = kerl.getKeyEvent(end.getCoordinates());
            if (held == null || !held.hash(kerl.getDigestAlgorithm()).equals(digest)
            || end.getSequenceNumber().longValue() <= reached) {
                return false; // made up or sent before, and there could be more of it without an end
            }
            reached = end.getSequenceNumber().longValue();
            after = digest;
        }
    }

    @Override
    public Standing standing(Identifier identifier, EstablishmentSeal named) {
        var current = establishment(identifier);
        if (current.isEmpty()) {
            return Standing.UNKNOWN;
        }
        if (Long.compareUnsigned(named.sequenceNumber(),
                                                          current.get().sequenceNumber()) > 0) {
            return Standing.LATER;
        }
        // establishment events are never superseded, so another one at that place is never taken here
        return named.equals(current.get()) ? Standing.CURRENT : Standing.REPLACED;
    }

    @Override
    public Optional<Verifier> verifierFor(EventCoordinates coordinates) {
        return verifierFor(coordinates.getIdentifier());
    }

    @Override
    public Optional<Verifier> verifierFor(Identifier identifier) {
        return kerl.getKeyState(identifier) == null ? Optional.empty() : Optional.of(new Current(identifier));
    }

    private KeyEvent previous(KeyEvent event) {
        return event.getSequenceNumber().longValue() == 0 ? null : kerl.getKeyEvent(event.getPrevious());
    }

    /** Reads the state for each signature, so whoever keeps it does not go on with replaced keys */
    private class Current implements Verifier {
        private final Identifier identifier;

        private Current(Identifier identifier) {
            this.identifier = identifier;
        }

        @Override
        public List<PublicKey> getKeys() {
            return kerl.getKeyState(identifier).getKeys();
        }

        @Override
        public boolean verify(JohnHancock signature, InputStream message) {
            var state = kerl.getKeyState(identifier);
            return new DefaultVerifier(state.getKeys()).verify(state.getSigningThreshold(), signature, message);
        }

        @Override
        public boolean verify(SigningThreshold threshold, JohnHancock signature, InputStream message) {
            return new DefaultVerifier(getKeys()).verify(threshold, signature, message);
        }
    }
}
