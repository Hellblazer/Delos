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
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;
import java.util.function.Predicate;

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

    /** For the log of one stranger. An answer holds 100 events if there are that many */
    private static final int MAX_ANSWERS   = 100;
    /** Of all logs of strangers together, in bytes. One of them has a quarter of it at most */
    private static final int MAX_STRANGERS = 16 * 1024 * 1024;

    private final KERL.AppendKERL                                 kerl;
    private final FirstSight                                      firstSight;
    /** The last establishment events, as they are read for each note in each round of gossip */
    private final ConcurrentMap<Identifier, EstablishmentSeal> last = new ConcurrentHashMap<>();

    /** Those that no view has installed. In memory, so that made up identifiers leave nothing. The oldest come first */
    private final Map<Identifier, Stranger>                       strangers = new LinkedHashMap<>();
    private final int                                             maxStrangers;
    private       long                                            strangerBytes; // guarded by strangers

    /**
     * @param kerl       - see {@link #KnownKeys(KERL.AppendKERL)}
     * @param firstSight - asked before the log of an unknown identifier is taken
     */
    public KnownKeys(KERL.AppendKERL kerl, FirstSight firstSight) {
        this(kerl, firstSight, MAX_STRANGERS);
    }

    KnownKeys(KERL.AppendKERL kerl, FirstSight firstSight, int maxStrangers) {
        this.kerl = kerl;
        this.firstSight = firstSight;
        this.maxStrangers = maxStrangers;
    }

    /**
     * Takes nobody at first sight. The logs have to be given with {@link #learn(Identifier, KERL_)}
     *
     * @param kerl - the copy of this node. Nothing else is asked, so it answers at once. New events have to come through
     *             {@link #learn(Identifier, KERL_)}
     */
    public KnownKeys(KERL.AppendKERL kerl) {
        this(kerl, (_, _) -> FirstSight.Verdict.REFUSE);
    }

    /**
     * Take the log of one that asks for something. One that is known here has to go on from what is known. That of a
     * stranger is compared with what others have of it, and is kept aside until a view installs it, see
     * {@link #keep(Collection)}.
     *
     * @param log       - the events after the last establishment event known here, or all
     * @param statement - what the stranger said. A log that does not verify it is refused, so that nobody can bring a
     *                  false one for another
     */
    @Override
    public FirstSight.Verdict meet(Identifier identifier, KERL_ log, Predicate<Verifiers> statement) {
        if (establishment(identifier).isPresent()) {
            learn(identifier, log);
            return FirstSight.Verdict.TAKE;
        }
        var stranger = new Stranger(identifier);
        return stranger.add(log) ? take(stranger, statement, firstSight) : FirstSight.Verdict.REFUSE;
    }

    /**
     * Take the log of a stranger from one that has it, see {@link #meet(Identifier, KERL_, Predicate)}. An answer may
     * hold only some of the events.
     *
     * @param source - gives the events that follow the one with the digest, or all if it is null
     */
    @Override
    public FirstSight.Verdict meet(Identifier identifier, Function<Digest, KERL_> source,
                                   Predicate<Verifiers> statement) {
        if (establishment(identifier).isPresent()) {
            learn(identifier, source);
            return FirstSight.Verdict.TAKE;
        }
        var stranger = new Stranger(identifier);
        for (int i = 0; i < MAX_ANSWERS; i++) {
            var answer = source.apply(stranger.end);
            if (answer.getEventsCount() == 0) {
                return take(stranger, statement, firstSight);
            }
            if (!stranger.add(answer)) {
                return FirstSight.Verdict.REFUSE;
            }
        }
        return FirstSight.Verdict.REFUSE; // or it could go on forever
    }

    /** Take a log that has been compared with those of others already, see {@link #meet(Identifier, KERL_, Predicate)} */
    @Override
    public void adopt(Identifier identifier, KERL_ log) {
        if (establishment(identifier).isPresent()) {
            learn(identifier, log);
            return;
        }
        var stranger = new Stranger(identifier);
        if (stranger.add(log)) {
            take(stranger, _ -> true, (_, _) -> FirstSight.Verdict.TAKE);
        }
    }

    private FirstSight.Verdict take(Stranger stranger, Predicate<Verifiers> statement, FirstSight firstSight) {
        if (stranger.end == null || !statement.test(new KnownKeys(stranger.kerl))) {
            return FirstSight.Verdict.REFUSE;
        }
        var identifier = stranger.identifier;
        var log = stranger.log.build();
        var verdict = firstSight.compare(identifier, log);
        if (verdict != FirstSight.Verdict.TAKE) {
            return verdict;
        }
        var gone = new ArrayList<Identifier>();
        synchronized (strangers) {
            if (kerl.getKeyState(identifier) == null && strangers.putIfAbsent(identifier, stranger) == null) {
                strangerBytes += stranger.size;
                for (var i = strangers.entrySet().iterator(); strangerBytes > maxStrangers; ) {
                    var oldest = i.next();
                    i.remove();
                    strangerBytes -= oldest.getValue().size;
                    gone.add(oldest.getKey());
                }
            }
        }
        gone.forEach(last::remove); // not with the lock, as the reads for this map take it
        learn(identifier, log); // if it was met by another way meanwhile
        return FirstSight.Verdict.TAKE;
    }

    /** Take those that were met into the copy of this node: from now on the first of two events binds */
    @Override
    public void keep(Collection<? extends Identifier> identifiers) {
        for (var identifier : identifiers) {
            Stranger stranger;
            synchronized (strangers) {
                stranger = strangers.get(identifier);
            }
            if (stranger == null) {
                continue;
            }
            // The copy may be on disk, and all that verify wait for the lock
            learn(identifier, eventsOf(stranger), kerl);
            synchronized (strangers) {
                if (strangers.remove(identifier, stranger)) {
                    strangerBytes -= stranger.size;
                }
            }
            learn(identifier, eventsOf(stranger)); // with what it has learned meanwhile
        }
    }

    private static KERL_ eventsOf(Stranger stranger) {
        return KERL_.newBuilder()
                    .addAllEvents(stranger.kerl.kerl(stranger.identifier)
                                               .stream()
                                               .map(EventWithAttachments::toKeyEvente)
                                               .toList())
                    .build();
    }

    /** The store that has the log of the identifier */
    private KERL.AppendKERL storeOf(Identifier identifier) {
        synchronized (strangers) {
            var stranger = strangers.get(identifier);
            return stranger == null ? kerl : stranger.kerl;
        }
    }

    /**
     * @param after - an event of the identifier, or null for all
     * @param limit - the most events to return
     * @return the events of the identifier that follow, the first one first, up to the last establishment event. All
     * from the inception on if the event is not in the log
     */
    @Override
    public KERL_ eventsAfter(Identifier identifier, Digest after, int limit) {
        var kerl = storeOf(identifier);
        var events = new ArrayList<EventWithAttachments>();
        var state = kerl.getKeyState(identifier);
        for (var at = state == null ? null : kerl.getKeyEvent(state.getLastEstablishmentEvent());
             at != null && !at.hash(kerl.getDigestAlgorithm()).equals(after); at = previous(kerl, at)) {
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
        var kerl = storeOf(identifier);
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
        learn(identifier, events, storeOf(identifier));
        return !before.equals(Optional.ofNullable(last.compute(identifier, (i, _) -> read(i))));
    }

    private static void learn(Identifier identifier, KERL_ events, KERL.AppendKERL kerl) {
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
            var held = storeOf(identifier).getKeyEvent(end.getCoordinates());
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
        if (Long.compareUnsigned(named.sequenceNumber(), current.get().sequenceNumber()) > 0) {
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
        return storeOf(identifier).getKeyState(identifier) == null ? Optional.empty() : Optional.of(new Current(identifier));
    }

    private static KeyEvent previous(KERL kerl, KeyEvent event) {
        return event.getSequenceNumber().longValue() == 0 ? null : kerl.getKeyEvent(event.getPrevious());
    }

    /** The log of an identifier that is not kept yet. Every event in it is valid and follows the one before */
    private class Stranger {
        private final Identifier    identifier;
        private final MemKERL       kerl = new MemKERL(KnownKeys.this.kerl.getDigestAlgorithm());
        private final KERL_.Builder log  = KERL_.newBuilder();
        private       Digest        end;
        private       int           size;

        private Stranger(Identifier identifier) {
            this.identifier = identifier;
        }

        /** @return false if the events do not go on from those before, or the log is too long */
        private boolean add(KERL_ events) {
            size += events.getSerializedSize();
            if (size > maxStrangers / 4) {
                log.clear();
                return false;
            }
            for (var e : events.getEventsList()) {
                try {
                    var event = ProtobufEventFactory.from(e).event();
                    if (!identifier.equals(event.getIdentifier())
                    || event.getSequenceNumber().longValue() != log.getEventsCount()) {
                        return false;
                    }
                    kerl.append(event);
                    log.addEvents(e);
                    end = event.hash(kerl.getDigestAlgorithm());
                } catch (RuntimeException refused) {
                    KnownKeys.log.info("Refused the log of: {} : {}", identifier, refused.toString());
                    return false;
                }
            }
            return true;
        }
    }

    /** Reads the state for each signature, so whoever keeps it does not go on with replaced keys */
    private class Current implements Verifier {
        private final Identifier identifier;

        private Current(Identifier identifier) {
            this.identifier = identifier;
        }

        @Override
        public List<PublicKey> getKeys() {
            var state = storeOf(identifier).getKeyState(identifier);
            return state == null ? List.of() : state.getKeys(); // a stranger may have been dropped
        }

        @Override
        public boolean verify(JohnHancock signature, InputStream message) {
            var state = storeOf(identifier).getKeyState(identifier);
            return state != null && new DefaultVerifier(state.getKeys()).verify(state.getSigningThreshold(), signature,
                                                                                message);
        }

        @Override
        public boolean verify(SigningThreshold threshold, JohnHancock signature, InputStream message) {
            return new DefaultVerifier(getKeys()).verify(threshold, signature, message);
        }
    }
}
