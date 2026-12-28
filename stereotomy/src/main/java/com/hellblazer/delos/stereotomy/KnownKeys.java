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
import com.hellblazer.delos.stereotomy.event.InteractionEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import com.hellblazer.delos.stereotomy.processing.KeyEventProcessingException;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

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
    private       long                                            largeBytes;    // guarded by strangers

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
        return answered(() -> meetWith(identifier, log, statement), FirstSight.Verdict.RETRY);
    }

    private FirstSight.Verdict meetWith(Identifier identifier, KERL_ log, Predicate<Verifiers> statement) {
        if (kerl.getKeyState(identifier) != null) {
            learn(identifier, log);
            return FirstSight.Verdict.TAKE;
        }
        var held = stranger(identifier);
        if (held != null && held.log.build().equals(log)) {
            return FirstSight.Verdict.TAKE; // it tries again
        }
        var stranger = new Stranger(identifier);
        return stranger.add(log) ? take(stranger, statement, firstSight) : FirstSight.Verdict.REFUSE;
    }

    /**
     * Take the log of a stranger from one that has it, see {@link #meet(Identifier, KERL_, Predicate)}. An answer may
     * hold only some of the events. There are {@value #MAX_ANSWERS} answers at most.
     *
     * @param source - gives the events that follow the one with the digest, or all if it is null
     */
    @Override
    public FirstSight.Verdict meet(Identifier identifier, Function<Digest, KERL_> source,
                                   Predicate<Verifiers> statement) {
        return answered(() -> meetWith(identifier, source, statement), FirstSight.Verdict.RETRY);
    }

    private FirstSight.Verdict meetWith(Identifier identifier, Function<Digest, KERL_> source,
                                        Predicate<Verifiers> statement) {
        if (current(identifier).isPresent()) {
            var held = stranger(identifier);
            if (held != null) {
                learn(held, source, statement);
                return FirstSight.Verdict.TAKE;
            }
            // Each time up to the next answer with other keys, and there may be more than one answer holds
            for (int i = 0; i < MAX_ANSWERS && learn(identifier, source) && !statement.test(this); i++) {
            }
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

    /**
     * Take a log that has been compared with those of others already, see {@link #meet(Identifier, KERL_, Predicate)}
     *
     * @return false if it was not taken: it is not valid, another one was met meanwhile, or the store fails
     */
    @Override
    public boolean adopt(Identifier identifier, KERL_ log) {
        return answered(() -> adoptFrom(identifier, log), false);
    }

    private boolean adoptFrom(Identifier identifier, KERL_ log) {
        if (kerl.getKeyState(identifier) != null) {
            learn(identifier, log);
            return true;
        }
        var stranger = new Stranger(identifier);
        if (!stranger.add(log)) {
            return false;
        }
        // Enough others agree on this one, so it takes the place of another one that is held
        var held = stranger(identifier);
        var other = held == null ? null : held.log.build();
        return take(stranger, _ -> true, (_, compared) -> compared.equals(other) ? FirstSight.Verdict.REFUSE
                                                                                 : FirstSight.Verdict.TAKE)
        == FirstSight.Verdict.TAKE;
    }

    /**
     * Compare the log of one that no view has installed once more. It was taken when nobody had another one, which may
     * not be so any more. It is dropped if it is refused now.
     *
     * @return true if it was dropped, so that the identifier can be met again
     */
    @Override
    public boolean compareAgain(Identifier identifier) {
        for (var held = stranger(identifier); held != null; held = stranger(identifier)) {
            if (compareAgain(held, firstSight) != FirstSight.Verdict.REFUSE) {
                return false;
            }
            if (stranger(identifier) == null) {
                return true;
            }
            // It learned more while the others were asked, and that log has not been compared
        }
        return false;
    }

    private FirstSight.Verdict compareAgain(Stranger held, FirstSight firstSight) {
        var verdict = firstSight.compare(held.identifier, held.log.build());
        if (verdict == FirstSight.Verdict.REFUSE) {
            log.info("Dropped the log of: {}, others have a conflicting one now", held.identifier);
            drop(held);
        }
        return verdict;
    }

    private FirstSight.Verdict take(Stranger stranger, Predicate<Verifiers> statement, FirstSight firstSight) {
        if (stranger.end == null || !statement.test(new KnownKeys(stranger.kerl))) {
            return FirstSight.Verdict.REFUSE;
        }
        var identifier = stranger.identifier;
        var events = stranger.log.build();
        var verdict = firstSight.compare(identifier, events);
        if (verdict != FirstSight.Verdict.TAKE) {
            return verdict;
        }
        var held = stranger(identifier);
        if (held != null && !stranger.goesOnFrom(held) && !held.goesOnFrom(stranger)) {
            // Both were taken when nobody had another log. That may not be so any more for the one that came first
            switch (compareAgain(held, firstSight)) {
                case TAKE -> {
                    return FirstSight.Verdict.REFUSE;
                }
                case RETRY -> {
                    return FirstSight.Verdict.RETRY;
                }
                case REFUSE -> {
                }
            }
        }
        if (put(stranger)) {
            learn(identifier, events); // it was met by another way meanwhile
        }
        return FirstSight.Verdict.TAKE;
    }

    /**
     * Put the log of a stranger in the place of the one held, if it goes on from that one. The logs of others go if there
     * are too many.
     *
     * @return true if the identifier is not a stranger any more
     */
    private boolean put(Stranger stranger) {
        var changed = new ArrayList<Identifier>();
        synchronized (strangers) {
            var held = strangers.get(stranger.identifier);
            if (held == null && kerl.getKeyState(stranger.identifier) != null) {
                return true;
            }
            // While it is held the copy proper may have a part of its log, see keep
            if (held != null && !stranger.goesOnFrom(held)) {
                return false;
            }
            if (held != null) {
                count(held, -1);
            }
            strangers.put(stranger.identifier, stranger);
            changed.add(stranger.identifier);
            count(stranger, 1);
            while (strangerBytes > maxStrangers) {
                // A few large ones would push out all others, so they go first if they have more than half of the room
                var large = largeBytes > maxStrangers / 2;
                var oldest = strangers.values().stream().filter(s -> s.isLarge() == large).findFirst().orElseThrow();
                strangers.remove(oldest.identifier);
                count(oldest, -1);
                changed.add(oldest.identifier);
            }
        }
        changed.forEach(last::remove); // not with the lock, as the reads for this map take it
        return false;
    }

    private void count(Stranger stranger, int sign) {
        strangerBytes += (long) sign * stranger.size;
        if (stranger.isLarge()) {
            largeBytes += (long) sign * stranger.size;
        }
    }

    private Stranger stranger(Identifier identifier) {
        synchronized (strangers) {
            return strangers.get(identifier);
        }
    }

    /**
     * Take those that were met into the copy of this node: from now on the first of two events binds. One that cannot be
     * stored stays where it is.
     */
    @Override
    public void keep(Collection<? extends Identifier> identifiers) {
        RuntimeException failed = null;
        for (var identifier : identifiers) {
            try {
                for (var stranger = stranger(identifier); stranger != null; stranger = stranger(identifier)) {
                    keep(stranger);
                }
            } catch (RuntimeException e) {
                failed = e;
            }
        }
        if (failed != null) {
            throw failed;
        }
    }

    private void keep(Stranger stranger) {
        // The copy may be on disk, and all that verify wait for the lock
        var events = stranger.log.getEventsList().stream().map(e -> ProtobufEventFactory.from(e).event()).toList();
        try {
            kerl.append(events, Collections.emptyList()); // all or none: a part would end with keys that are replaced
        } catch (KeyEventProcessingException | InvalidKeyEventException refused) {
            append(events, kerl);
        }
        drop(stranger); // unless it has learned more meanwhile
    }

    private void drop(Stranger stranger) {
        synchronized (strangers) {
            if (strangers.remove(stranger.identifier, stranger)) {
                count(stranger, -1);
            }
        }
        last.remove(stranger.identifier);
    }

    /** The store that has the log of the identifier */
    private KERL.AppendKERL storeOf(Identifier identifier) {
        var stranger = stranger(identifier);
        return stranger == null ? kerl : stranger.kerl;
    }

    /**
     * @param after - an event of the identifier, or null for all
     * @param limit - the most events to return
     * @return the events of the identifier that follow, the first one first, up to the last establishment event. All
     * from the inception on if the event is not in the log
     */
    @Override
    public KERL_ eventsAfter(Identifier identifier, Digest after, int limit) {
        return answered(() -> readAfter(identifier, after, limit), KERL_.getDefaultInstance());
    }

    private KERL_ readAfter(Identifier identifier, Digest after, int limit) {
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

    @Override
    public boolean isLocal() {
        return true;
    }

    /**
     * The result of what reads the store, or the other one if the store fails. Nobody is verified while it does, and
     * nobody known is taken for a stranger.
     */
    private static <T> T answered(Supplier<T> read, T otherwise) {
        try {
            return read.get();
        } catch (RuntimeException e) {
            if (e instanceof Unanswered) {
                log.warn("Cannot read the key event logs", e);
                return otherwise;
            }
            throw e;
        }
    }

    @Override
    public boolean keepsLogs() {
        return true;
    }

    @Override
    public Optional<EstablishmentEvent> establishmentEvent(Identifier identifier, long sequenceNumber) {
        return answered(() -> Verifiers.establishmentIn(storeOf(identifier), identifier, sequenceNumber),
                        Optional.empty());
    }

    /** The establishment event of the current keys, or empty if the identifier is unknown or the store fails */
    @Override
    public Optional<EstablishmentSeal> establishment(Identifier identifier) {
        return answered(() -> current(identifier), Optional.empty());
    }

    private Optional<EstablishmentSeal> current(Identifier identifier) {
        return Optional.ofNullable(last.computeIfAbsent(identifier, this::read));
    }

    /**
     * A signature carries the number of the last event its maker had. If that comes after the events stored here, there
     * can be a rotation among the ones that are missing, and if it comes before the last rotation the keys were others.
     *
     * @return true if the number lies between the event that established the keys known here and the last one stored
     */
    @Override
    public boolean isMadeWithKnownKeys(Identifier identifier, JohnHancock signature) {
        return answered(() -> {
            var state = storeOf(identifier).getKeyState(identifier);
            var at = signature.getSequenceNumber();
            return state != null && at.compareTo(state.getLastEstablishmentEvent().getSequenceNumber()) >= 0
            && at.compareTo(state.getSequenceNumber()) <= 0;
        }, false);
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
        return answered(() -> learnFrom(identifier, events), false);
    }

    private boolean learnFrom(Identifier identifier, KERL_ events) {
        var stranger = stranger(identifier);
        if (stranger != null) {
            var sent = new AtomicBoolean();
            return learn(stranger, _ -> sent.getAndSet(true) ? KERL_.getDefaultInstance() : events, _ -> true);
        }
        var before = current(identifier);
        learn(identifier, events, storeOf(identifier));
        last.remove(identifier); // first, or the keys before would stay if the store fails now
        return !before.equals(current(identifier));
    }

    /**
     * The events go into another copy, which replaces the one held if it has later keys. So its size stays known
     *
     * @param enough - whether to stop at the keys reached
     */
    private boolean learn(Stranger held, Function<Digest, KERL_> source, Predicate<Verifiers> enough) {
        var stranger = held.upToTheKeys();
        for (int i = 0;
             i < MAX_ANSWERS && (stranger.keys <= held.keys || !enough.test(new KnownKeys(stranger.kerl))); i++) {
            var answer = source.apply(stranger.end);
            if (answer.getEventsCount() == 0 || !stranger.add(answer)) {
                break;
            }
        }
        if (stranger.keys <= held.keys) {
            return false;
        }
        if (put(stranger)) {
            return learn(stranger.identifier, stranger.log.build());
        }
        return true;
    }

    private static void learn(Identifier identifier, KERL_ events, KERL.AppendKERL kerl) {
        var own = new ArrayList<KeyEvent>();
        for (var e : events.getEventsList()) {
            KeyEvent event;
            try {
                event = ProtobufEventFactory.from(e).event();
            } catch (RuntimeException refused) {
                log.info("Refused an event of: {} : {}", identifier, refused.toString());
                continue;
            }
            if (!identifier.equals(event.getIdentifier())) {
                log.warn("Event: {} is not one of: {}", event.getCoordinates(), identifier);
                break;
            }
            own.add(event);
        }
        try {
            append(own, kerl);
        } catch (RuntimeException failed) {
            log.warn("Cannot store the events of: {}", identifier, failed);
        }
    }

    /**
     * Append events, a rotation together with the interactions before it: the log may have others in their place, and
     * takes these only with the rotation. What is refused is left out.
     *
     * @throws RuntimeException if the log fails
     */
    private static void append(List<KeyEvent> events, KERL.AppendKERL kerl) {
        for (int from = 0, to = 1; from < events.size(); from = to, to++) {
            while (to < events.size() && !(events.get(to - 1) instanceof EstablishmentEvent)) {
                to++;
            }
            var together = events.subList(from, to);
            if (together.size() > 1) {
                try {
                    kerl.append(together, Collections.emptyList());
                    continue;
                } catch (KeyEventProcessingException | InvalidKeyEventException refused) {
                    log.info("Refused the events up to: {} : {}", together.getLast().getCoordinates(),
                             refused.toString());
                }
            }
            for (var event : together) {
                try {
                    kerl.append(event);
                } catch (KeyEventProcessingException | InvalidKeyEventException refused) {
                    log.info("Refused: {} : {}", event.getCoordinates(), refused.toString());
                }
            }
        }
    }

    /**
     * Ask for the events after the last establishment event until there is another one. An answer may hold only some.
     * One that is not known has to be met first. It may be a stranger that has just made room for others.
     *
     * @param source - gives the events that follow the one with the digest, or all if it is null
     * @return true if the identifier has other keys now
     */
    @Override
    public boolean learn(Identifier identifier, Function<Digest, KERL_> source) {
        return answered(() -> learnFrom(identifier, source), false);
    }

    private boolean learnFrom(Identifier identifier, Function<Digest, KERL_> source) {
        var stranger = stranger(identifier);
        if (stranger != null) {
            return learn(stranger, source, _ -> true);
        }
        var after = current(identifier).map(EstablishmentSeal::digest).orElse(null);
        var reached = -1L;
        var waiting = KERL_.newBuilder(); // those that are refused without the rotation that follows them
        for (int i = 0; i < MAX_ANSWERS; i++) {
            var answer = source.apply(after);
            if (answer.getEventsCount() == 0) {
                return false;
            }
            var first = ProtobufEventFactory.from(answer.getEvents(0)).event();
            if (first.getSequenceNumber().longValue() != 0 && !first.getPriorEventDigest().equals(after)) {
                return false; // it does not go on from what was asked for
            }
            var refused = waiting.getEventsCount() > 0;
            var rotated = rotates(identifier, answer);
            waiting.addAllEvents(answer.getEventsList());
            var events = waiting.build();
            if (stranger(identifier) == null && kerl.getKeyState(identifier) == null) {
                return false;
            }
            // Only a rotation changes that those before were refused
            if ((!refused || rotated) && learnFrom(identifier, events)) {
                return true;
            }
            var end = ProtobufEventFactory.from(answer.getEvents(answer.getEventsCount() - 1)).event();
            var digest = end.hash(kerl.getDigestAlgorithm());
            if (end.getSequenceNumber().longValue() <= reached) {
                return false; // sent before, and there could be more of it without an end
            }
            if (isFollowed(identifier, end)) {
                waiting.clear();
            } else if (rotated || !(end instanceof InteractionEvent) || events.getSerializedSize() > maxStrangers / 4) {
                return false;
            }
            reached = end.getSequenceNumber().longValue();
            after = digest;
        }
        return false;
    }

    /**
     * Whether there is an establishment event that the log does not follow. One of a delegate can take the place of a
     * later one, so its number does not tell.
     */
    private boolean rotates(Identifier identifier, KERL_ events) {
        for (var e : events.getEventsList()) {
            KeyEvent event;
            try {
                event = ProtobufEventFactory.from(e).event();
            } catch (RuntimeException refused) {
                continue; // it is left out when the others are appended
            }
            if (event instanceof EstablishmentEvent && !isFollowed(identifier, event)) {
                return true;
            }
        }
        return false;
    }

    /** Whether the log leads to its current keys by this event. It also keeps those that others took the place of */
    private boolean isFollowed(Identifier identifier, KeyEvent event) {
        var state = storeOf(identifier).getKeyState(identifier, event.getSequenceNumber());
        return state != null && state.getDigest().equals(event.hash(kerl.getDigestAlgorithm()));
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
        // another one takes that place only for a delegated identifier, by the word of its delegator
        return named.equals(current.get()) ? Standing.CURRENT : Standing.REPLACED;
    }

    @Override
    public Optional<Verifier> verifierFor(EventCoordinates coordinates) {
        return verifierFor(coordinates.getIdentifier());
    }

    @Override
    public Optional<Verifier> verifierFor(Identifier identifier) {
        return state(identifier).map(_ -> new Current(identifier));
    }

    /**
     * The verifier for a certificate, with the keys of the last event that it shows, if the events go on from the last
     * establishment event known here. Whoever held the keys of an event that is not known here could have made another
     * one in its place, and this cannot tell which is the first. The events of one that is not known have to start with
     * its inception: whether others know of a later one is asked when it wants to join.
     *
     * @param shown - the establishment events in the certificate, the first one first
     */
    @Override
    public Optional<Verifier> verifierFor(Identifier identifier, List<EstablishmentEvent> shown) {
        return answered(() -> verifierOf(identifier, shown), Optional.empty());
    }

    private Optional<Verifier> verifierOf(Identifier identifier, List<EstablishmentEvent> shown) {
        var known = current(identifier);
        var last = ShownKeys.last(identifier, shown, known.orElse(null), kerl.getDigestAlgorithm());
        if (last.isEmpty() || known.isPresent() && last.get().getSequenceNumber().longValue() == known.get()
                                                                                                      .sequenceNumber()) {
            return verifierFor(identifier);
        }
        return last.map(e -> new Shown(e.getKeys(), e.getSigningThreshold()));
    }

    /**
     * The verifier for a certificate whose events are in order, but do not go on from what is known here. Anyone can make
     * such events for any identifier. The log of the identifier shows whether they are its own.
     */
    @Override
    public Optional<Verifier> unproven(Identifier identifier, List<EstablishmentEvent> shown) {
        return answered(() -> ShownKeys.unproven(identifier, shown, current(identifier).orElse(null))
                                       .map(e -> new Shown(e.getKeys(), e.getSigningThreshold())), Optional.empty());
    }

    private Optional<KeyState> state(Identifier identifier) {
        return answered(() -> Optional.ofNullable(storeOf(identifier).getKeyState(identifier)), Optional.empty());
    }

    private static KeyEvent previous(KERL kerl, KeyEvent event) {
        return event.getSequenceNumber().longValue() == 0 ? null : kerl.getKeyEvent(event.getPrevious());
    }

    /**
     * The log of an identifier that is not kept yet. Every event in it is valid and follows the one before. It has no
     * events of a delegator, so it takes none of a delegate
     */
    private class Stranger {
        private final Identifier    identifier;
        private final MemKERL       kerl = new MemKERL(KnownKeys.this.kerl.getDigestAlgorithm());
        private final KERL_.Builder log  = KERL_.newBuilder();
        private       Digest        end;
        private       int           keys = -1; // the place of the last establishment event
        private       int           size;

        private Stranger(Identifier identifier) {
            this.identifier = identifier;
        }

        /** @return a copy without the interactions after the last keys, as others may have come in their place */
        private Stranger upToTheKeys() {
            var copy = new Stranger(identifier);
            copy.add(KERL_.newBuilder().addAllEvents(log.getEventsList().subList(0, keys + 1)).build());
            return copy;
        }

        private boolean isLarge() {
            return size > maxStrangers / 64;
        }

        private boolean goesOnFrom(Stranger other) {
            return keys >= other.keys && log.getEvents(other.keys).equals(other.log.getEvents(other.keys));
        }

        /**
         * Events that are here already are left out
         *
         * @return false if none is new, one does not go on from those before, or the log is too long
         */
        private boolean add(KERL_ events) {
            var before = log.getEventsCount();
            for (var e : events.getEventsList()) {
                try {
                    var event = ProtobufEventFactory.from(e).event();
                    var place = event.getSequenceNumber().longValue();
                    if (place >= 0 && place < log.getEventsCount() && log.getEvents((int) place).equals(e)) {
                        continue;
                    }
                    var bytes = size + e.getSerializedSize();
                    if (bytes > maxStrangers / 4 || !identifier.equals(event.getIdentifier())
                    || place != log.getEventsCount() || end != null && !end.equals(event.getPriorEventDigest())) {
                        return false;
                    }
                    kerl.append(event);
                    log.addEvents(e);
                    size = bytes;
                    end = event.hash(kerl.getDigestAlgorithm());
                    if (event instanceof EstablishmentEvent) {
                        keys = (int) place;
                    }
                } catch (RuntimeException refused) {
                    KnownKeys.log.info("Refused the log of: {} : {}", identifier, refused.toString());
                    return false;
                }
            }
            return log.getEventsCount() > before;
        }
    }

    private static class Shown extends DefaultVerifier {
        private final SigningThreshold threshold;

        private Shown(List<PublicKey> keys, SigningThreshold threshold) {
            super(keys);
            this.threshold = threshold;
        }

        @Override
        public boolean verify(JohnHancock signature, InputStream message) {
            return verify(threshold, signature, message);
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
            return state(identifier).map(KeyState::getKeys).orElse(List.of()); // a stranger may have been dropped
        }

        @Override
        public boolean verify(JohnHancock signature, InputStream message) {
            var state = state(identifier).orElse(null);
            return state != null && new DefaultVerifier(state.getKeys()).verify(state.getSigningThreshold(), signature,
                                                                                message);
        }

        @Override
        public boolean verify(SigningThreshold threshold, JohnHancock signature, InputStream message) {
            return new DefaultVerifier(getKeys()).verify(threshold, signature, message);
        }
    }
}
