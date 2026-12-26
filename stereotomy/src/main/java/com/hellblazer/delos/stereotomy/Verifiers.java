/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SigningThreshold;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.InceptionEvent;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.proto.KeyState_;
import com.hellblazer.delos.stereotomy.event.protobuf.KeyStateImpl;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import org.joou.ULong;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * @author hal.hildebrand
 */
public interface Verifiers {

    Verifiers NONE = new Verifiers() {
        @Override
        public Optional<Verifier> verifierFor(EventCoordinates coordinates) {
            return Optional.of(v());
        }

        @Override
        public Optional<Verifier> verifierFor(Identifier identifier) {
            return Optional.of(v());
        }

        Verifier v() {
            return new Verifier() {

                @Override
                public boolean verify(JohnHancock signature, InputStream message) {
                    return true;
                }

                @Override
                public boolean verify(SigningThreshold threshold, JohnHancock signature, InputStream message) {
                    return true;
                }
            };
        }
    };

    /** @return the establishment event of the identifier with that sequence number, if the log has it */
    static Optional<EstablishmentEvent> establishmentIn(KERL kerl, Identifier identifier, long sequenceNumber) {
        try {
            var state = kerl.getKeyState(identifier, ULong.valueOf(sequenceNumber));
            return state != null && kerl.getKeyEvent(state.getCoordinates()) instanceof EstablishmentEvent event
            && event.getSequenceNumber().longValue() == sequenceNumber ? Optional.of(event) : Optional.empty();
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(Verifiers.class)
                         .debug("Cannot read the event: {} of: {}", sequenceNumber, identifier, e);
            return Optional.empty();
        }
    }

    static Verifiers from(KERL kerl) {
        return new Verifiers() {
            @Override
            public boolean keepsLogs() {
                return true;
            }

            @Override
            public Optional<EstablishmentSeal> lastEstablishment(Identifier identifier) {
                try {
                    var state = kerl.getKeyState(identifier);
                    return state == null ? Optional.empty() : Optional.of(
                    EstablishmentSeal.of(kerl.getKeyEvent(state.getLastEstablishmentEvent()),
                                         kerl.getDigestAlgorithm()));
                } catch (RuntimeException e) {
                    LoggerFactory.getLogger(Verifiers.class).debug("Cannot read the log of: {}", identifier, e);
                    return Optional.empty();
                }
            }

            @Override
            public Optional<EstablishmentEvent> establishmentEvent(Identifier identifier, long sequenceNumber) {
                return establishmentIn(kerl, identifier, sequenceNumber);
            }

            @Override
            public Optional<Verifier> verifierFor(EventCoordinates coordinates) {
                return verifierFor(coordinates.getIdentifier());
            }

            @Override
            public Optional<Verifier> verifierFor(Identifier identifier) {
                return Optional.of(new KerlVerifier<>(identifier, kerl));
            }
        };
    }

    static Verifiers fromEvents(List<InceptionEvent> states) {
        return new FixedVerifiers(FixedVerifiers.fromEvents(states));
    }

    static Verifiers fromEventState(List<com.hellblazer.delos.stereotomy.event.proto.InceptionEvent> states) {
        return new FixedVerifiers(FixedVerifiers.fromEventState(states));
    }

    static Verifiers fromKeyState(List<KeyState> states) {
        return new FixedVerifiers(FixedVerifiers.fromKeyState(states));
    }

    static Verifiers fromKeyState_(List<KeyState_> states) {
        return new FixedVerifiers(FixedVerifiers.fromKeyState_(states));
    }

    /** @return true if nobody else is asked, so that every answer comes at once */
    default boolean isLocal() {
        return false;
    }

    /** @see KnownKeys#establishment(Identifier) */
    default Optional<EstablishmentSeal> establishment(Identifier identifier) {
        return Optional.empty();
    }

    /** @return true if logs are kept here, so that establishment events can be read */
    default boolean keepsLogs() {
        return false;
    }

    /** @return the last establishment event of the identifier in the logs kept here */
    default Optional<EstablishmentSeal> lastEstablishment(Identifier identifier) {
        return establishment(identifier);
    }

    /** @return the establishment event of the identifier with that sequence number in the logs kept here */
    default Optional<EstablishmentEvent> establishmentEvent(Identifier identifier, long sequenceNumber) {
        return Optional.empty();
    }

    /** @see KnownKeys#isMadeWithKnownKeys(Identifier, JohnHancock) */
    default boolean isMadeWithKnownKeys(Identifier identifier, JohnHancock signature) {
        return true;
    }

    /** @see KnownKeys#eventsAfter(Identifier, Digest, int) */
    default KERL_ eventsAfter(Identifier identifier, Digest after, int limit) {
        return KERL_.getDefaultInstance();
    }

    /** @see KnownKeys#meet(Identifier, KERL_, Predicate) */
    default FirstSight.Verdict meet(Identifier identifier, KERL_ log, Predicate<Verifiers> statement) {
        return FirstSight.Verdict.TAKE;
    }

    /** @see KnownKeys#meet(Identifier, Function, Predicate) */
    default FirstSight.Verdict meet(Identifier identifier, Function<Digest, KERL_> source,
                                    Predicate<Verifiers> statement) {
        return FirstSight.Verdict.TAKE;
    }

    /** @see KnownKeys#adopt(Identifier, KERL_) */
    default boolean adopt(Identifier identifier, KERL_ log) {
        return true;
    }

    /** @see KnownKeys#compareAgain(Identifier) */
    default boolean compareAgain(Identifier identifier) {
        return false;
    }

    /** @see KnownKeys#keep(Collection) */
    default void keep(Collection<? extends Identifier> identifiers) {
    }

    /** @see KnownKeys#learn(Identifier, KERL_) */
    default boolean learn(Identifier identifier, KERL_ events) {
        return false;
    }

    /** @see KnownKeys#learn(Identifier, Function) */
    default boolean learn(Identifier identifier, Function<Digest, KERL_> source) {
        return false;
    }

    /**
     * @param named - the event that a statement of the identifier names as the one of its keys
     * @return where that event stands in the log of the identifier. Those that keep no logs cannot tell
     */
    default Standing standing(Identifier identifier, EstablishmentSeal named) {
        return Standing.UNCHECKED;
    }

    Optional<Verifier> verifierFor(EventCoordinates coordinates);

    Optional<Verifier> verifierFor(Identifier identifier);

    /** @see KnownKeys#verifierFor(Identifier, List) */
    default Optional<Verifier> verifierFor(Identifier identifier, List<EstablishmentEvent> shown) {
        return verifierFor(identifier);
    }

    /** @see KnownKeys#unproven(Identifier, List) */
    default Optional<Verifier> unproven(Identifier identifier, List<EstablishmentEvent> shown) {
        return Optional.empty();
    }

    enum Standing {
        /** The keys are the current ones */
        CURRENT,
        /** A later establishment event is known here, or another one in this place. Such a statement does not count */
        REPLACED,
        /** Later than the last establishment event that is known here */
        LATER,
        /** No event of the identifier is known here */
        UNKNOWN,
        /** No logs are kept here, so nothing is known of the place that a statement names */
        UNCHECKED
    }

    class DelegatedVerifiers implements Verifiers {
        private volatile Verifiers delegate;

        public DelegatedVerifiers(Verifiers delegate) {
            this.delegate = delegate;
        }

        public void setDelegate(Verifiers delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean isLocal() {
            return delegate().isLocal();
        }

        @Override
        public Optional<EstablishmentSeal> establishment(Identifier identifier) {
            return delegate().establishment(identifier);
        }

        @Override
        public boolean keepsLogs() {
            return delegate().keepsLogs();
        }

        @Override
        public Optional<EstablishmentSeal> lastEstablishment(Identifier identifier) {
            return delegate().lastEstablishment(identifier);
        }

        @Override
        public Optional<EstablishmentEvent> establishmentEvent(Identifier identifier, long sequenceNumber) {
            return delegate().establishmentEvent(identifier, sequenceNumber);
        }

        @Override
        public boolean isMadeWithKnownKeys(Identifier identifier, JohnHancock signature) {
            return delegate().isMadeWithKnownKeys(identifier, signature);
        }

        @Override
        public Optional<Verifier> unproven(Identifier identifier, List<EstablishmentEvent> shown) {
            return delegate().unproven(identifier, shown);
        }

        @Override
        public KERL_ eventsAfter(Identifier identifier, Digest after, int limit) {
            return delegate().eventsAfter(identifier, after, limit);
        }

        @Override
        public FirstSight.Verdict meet(Identifier identifier, KERL_ log, Predicate<Verifiers> statement) {
            return delegate().meet(identifier, log, statement);
        }

        @Override
        public FirstSight.Verdict meet(Identifier identifier, Function<Digest, KERL_> source,
                                       Predicate<Verifiers> statement) {
            return delegate().meet(identifier, source, statement);
        }

        @Override
        public boolean adopt(Identifier identifier, KERL_ log) {
            return delegate().adopt(identifier, log);
        }

        @Override
        public boolean compareAgain(Identifier identifier) {
            return delegate().compareAgain(identifier);
        }

        @Override
        public void keep(Collection<? extends Identifier> identifiers) {
            delegate().keep(identifiers);
        }

        @Override
        public boolean learn(Identifier identifier, KERL_ events) {
            return delegate().learn(identifier, events);
        }

        @Override
        public boolean learn(Identifier identifier, Function<Digest, KERL_> source) {
            return delegate().learn(identifier, source);
        }

        @Override
        public Standing standing(Identifier identifier, EstablishmentSeal named) {
            return delegate().standing(identifier, named);
        }

        @Override
        public Optional<Verifier> verifierFor(Identifier identifier) {
            return delegate().verifierFor(identifier);
        }

        @Override
        public Optional<Verifier> verifierFor(Identifier identifier, List<EstablishmentEvent> shown) {
            return delegate().verifierFor(identifier, shown);
        }

        @Override
        public Optional<Verifier> verifierFor(EventCoordinates coordinates) {
            return delegate().verifierFor(coordinates);
        }

        private Verifiers delegate() {
            final var current = delegate;
            return current;
        }
    }

    class FixedVerifiers implements Verifiers {
        private final Map<EventCoordinates, Verifier> verifiersByCoordinates;
        private final Map<Identifier, Verifier>       verifiersByIdentifier;

        public FixedVerifiers(Map<EventCoordinates, Verifier> verifiersByCoordinates,
                              Map<Identifier, Verifier> verifiersByIdentifier) {
            this.verifiersByCoordinates = verifiersByCoordinates;
            this.verifiersByIdentifier = verifiersByIdentifier;
        }

        private FixedVerifiers(Pair verifiers) {
            verifiersByCoordinates = verifiers.coords;
            verifiersByIdentifier = verifiers.ids;
        }

        private static Pair fromEvents(Collection<InceptionEvent> states) {
            Map<EventCoordinates, Verifier> coords = new HashMap<>();
            Map<Identifier, Verifier> ids = new HashMap<>();
            states.forEach(ks -> coords.put(ks.getCoordinates(), new DefaultVerifier(ks.getKeys())));
            states.forEach(ks -> ids.put(ks.getIdentifier(), new DefaultVerifier(ks.getKeys())));
            return new Pair(coords, ids);
        }

        private static Pair fromEventState(
        Collection<com.hellblazer.delos.stereotomy.event.proto.InceptionEvent> states) {
            return fromEvents(states.stream().map(ProtobufEventFactory::toKeyEvent).toList());
        }

        private static Pair fromKeyState(Collection<KeyState> states) {
            Map<EventCoordinates, Verifier> coords = new HashMap<>();
            Map<Identifier, Verifier> ids = new HashMap<>();
            states.forEach(ks -> coords.put(ks.getCoordinates(), new DefaultVerifier(ks.getKeys())));
            states.forEach(ks -> ids.put(ks.getIdentifier(), new DefaultVerifier(ks.getKeys())));
            return new Pair(coords, ids);
        }

        private static Pair fromKeyState_(Collection<KeyState_> states) {
            return fromKeyState(states.stream().map(KeyStateImpl::new).map(ks -> (KeyState) ks).toList());
        }

        @Override
        public Optional<Verifier> verifierFor(EventCoordinates coordinates) {
            return Optional.ofNullable(verifiersByCoordinates.get(coordinates));
        }

        @Override
        public Optional<Verifier> verifierFor(Identifier identifier) {
            return Optional.ofNullable(verifiersByIdentifier.get(identifier));
        }

        record Pair(Map<EventCoordinates, Verifier> coords, Map<Identifier, Verifier> ids) {
        }
    }

}
