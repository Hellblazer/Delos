/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */

package com.hellblazer.delos.stereotomy.caching;

import com.github.benmanes.caffeine.cache.CacheLoader;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KEL;
import com.hellblazer.delos.stereotomy.KeyCoordinates;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.Unanswered;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.Attachment;
import com.hellblazer.delos.stereotomy.event.DelegatedRotationEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.RotationEvent;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import com.hellblazer.delos.stereotomy.processing.MissingSealException;
import com.hellblazer.delos.stereotomy.processing.UnmetSigningThresholdException;
import com.hellblazer.delos.stereotomy.processing.UnmetWitnessThresholdException;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * A KEL that caches the state of the KEL with several caches
 * <ul>
 * <li>KeyState by event coordinate</li>
 * <li>Current KeyState by Identifier</li>
 * <li>KeyEvent by coordinates</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
public class CachingKEL<K extends KEL.AppendKEL> implements KEL.AppendKEL {
    private static final Logger                                   log = LoggerFactory.getLogger(CachingKEL.class);
    private final        Function<Function<K, ?>, ?>              kelSupplier;
    private final        LoadingCache<EventCoordinates, KeyEvent> keyCoords;
    private final        LoadingCache<EventCoordinates, KeyState> ksCoords;

    public CachingKEL(Function<Function<K, ?>, ?> kelSupplier) {
        this(kelSupplier, defaultKsCoordsBuilder(null), defaultEventCoordsBuilder(null));
    }

    public CachingKEL(Function<Function<K, ?>, ?> kelSupplier, Caffeine<EventCoordinates, KeyState> builder,
                      Caffeine<EventCoordinates, KeyEvent> eventBuilder) {
        ksCoords = builder.build(new CacheLoader<>() {

            @Override
            public @Nullable KeyState load(EventCoordinates key) {
                return complete(kel -> kel.getKeyState(key));
            }
        });
        this.kelSupplier = kelSupplier;
        this.keyCoords = eventBuilder.build(new CacheLoader<>() {

            @Override
            public @Nullable KeyEvent load(EventCoordinates key) {
                return complete(kel -> kel.getKeyEvent(key));
            }
        });
    }

    public static Caffeine<EventCoordinates, KeyEvent> defaultEventCoordsBuilder(MetricsStatsCounter metrics) {
        var builder = Caffeine.newBuilder()
                              .maximumSize(10_000)
                              .expireAfterWrite(Duration.ofMinutes(10))
                              .removalListener((EventCoordinates coords, KeyEvent e, RemovalCause cause) -> log.trace(
                              "KeyEvent {} was removed ({})", coords, cause));
        if (metrics != null) {
            builder.recordStats(() -> metrics);
        }
        return builder;
    }

    public static Caffeine<EventCoordinates, KeyState> defaultKsCoordsBuilder(MetricsStatsCounter metrics) {
        var builder = Caffeine.newBuilder()
                              .maximumSize(10_000)
                              .expireAfterWrite(Duration.ofMinutes(10))
                              .removalListener((EventCoordinates coords, KeyState ks, RemovalCause cause) -> log.trace(
                              "KeyState {} was removed ({})", coords, cause));
        if (metrics != null) {
            builder.recordStats(() -> metrics);
        }
        return builder;
    }

    public KeyState append(KeyEvent event) {
        try {
            return complete(kel -> kel.append(event));
        } catch (InvalidKeyEventException | UnmetSigningThresholdException | UnmetWitnessThresholdException
                 | MissingSealException e) {
            throw e;
        } catch (Throwable e) {
            Unanswered.rethrow(e);
            log.error("Cannot complete append", e);
            return null;
        } finally {
            forget(List.of(event));
        }
    }

    @Override
    public List<KeyState> append(KeyEvent... events) {
        if (events == null || events.length == 0) {
            return Collections.emptyList();
        }
        try {
            return complete(kel -> kel.append(events));
        } catch (InvalidKeyEventException | UnmetSigningThresholdException | UnmetWitnessThresholdException
                 | MissingSealException e) {
            throw e;
        } catch (Throwable e) {
            Unanswered.rethrow(e);
            log.error("Cannot complete append", e);
            return null;
        } finally {
            forget(List.of(events));
        }
    }

    @Override
    public List<KeyState> append(List<KeyEvent> events, List<AttachmentEvent> attachments) {
        if (events.isEmpty() && attachments.isEmpty()) {
            return Collections.emptyList();
        }
        try {
            return complete(kel -> kel.append(events, attachments));
        } catch (InvalidKeyEventException | UnmetSigningThresholdException | UnmetWitnessThresholdException
                 | MissingSealException e) {
            throw e;
        } catch (Throwable e) {
            Unanswered.rethrow(e);
            log.error("Cannot complete append", e);
            return null;
        } finally {
            // Invalidate cache entries for appended events - CRITICAL FIX for Delos-4026
            // Without this, cache gets out of sync with underlying KEL after append succeeds
            forget(events);
        }
    }

    /**
     * A rotation removes the interactions in its place and after it, and the events that come with it can replace others.
     * One of a delegated identifier can take the place of another rotation too.
     */
    private void forget(List<KeyEvent> events) {
        var rotated = events.stream()
                            .filter(RotationEvent.class::isInstance)
                            .map(KeyEvent::getIdentifier)
                            .collect(Collectors.toSet());
        if (!rotated.isEmpty()) {
            keyCoords.asMap().keySet().removeIf(c -> rotated.contains(c.getIdentifier()));
            ksCoords.asMap().keySet().removeIf(c -> rotated.contains(c.getIdentifier()));
        }
        for (var event : events) {
            keyCoords.invalidate(event.getCoordinates());
            ksCoords.invalidate(event.getCoordinates());
        }
    }

    public void clear() {
        keyCoords.invalidateAll();
        ksCoords.invalidateAll();
    }

    @Override
    public Attachment getAttachment(EventCoordinates coordinates) {
        try {
            return complete(kel -> kel.getAttachment(coordinates));
        } catch (Throwable e) {
            Unanswered.rethrow(e);
            log.error("Cannot complete append", e);
            return null;
        }
    }

    @Override
    public DigestAlgorithm getDigestAlgorithm() {
        try {
            return complete(KEL::getDigestAlgorithm);
        } catch (Throwable e) {
            Unanswered.rethrow(e);
            log.error("Cannot complete append", e);
            return null;
        }
    }

    @Override
    public KeyEvent getKeyEvent(EventCoordinates coordinates) {
        if (coordinates == null) {
            return null;
        }
        try {
            var event = keyCoords.get(coordinates);
            if (event instanceof DelegatedRotationEvent) {
                keyCoords.invalidate(coordinates); // another can take its place, see getKeyState()
            }
            return event;
        } catch (Throwable e) {
            Unanswered.rethrow(e);
            log.error("Cannot load key event for {}", coordinates, e);
            return null;
        }
    }

    @Override
    public KeyState getKeyState(EventCoordinates coordinates) {
        if (coordinates == null) {
            return null;
        }
        try {
            var state = ksCoords.get(coordinates);
            if (state != null && state.isDelegated()) {
                // What the delegator does can end it, and one with the same coordinates can take its place. This log does
                // not hear of that if it happens elsewhere
                ksCoords.invalidate(coordinates);
            }
            return state;
        } catch (Throwable e) {
            Unanswered.rethrow(e);
            log.error("Cannot load key state for {}", coordinates, e);
            return null;
        }
    }

    @Override
    public KeyState getKeyState(Identifier identifier) {
        try {
            return complete(kel -> kel.getKeyState(identifier));
        } catch (Throwable e) {
            Unanswered.rethrow(e);
            log.error("Cannot complete append", e);
            return null;
        }
    }

    @Override
    public KeyState getKeyState(Identifier identifier, ULong sequenceNumber) {
        try {
            return complete(kel -> kel.getKeyState(identifier, sequenceNumber));
        } catch (Throwable e) {
            Unanswered.rethrow(e);
            log.error("Cannot complete append", e);
            return null;
        }
    }

    @Override
    public KeyStateWithAttachments getKeyStateWithAttachments(EventCoordinates coordinates) {
        try {
            return complete(kel -> kel.getKeyStateWithAttachments(coordinates));
        } catch (Throwable e) {
            Unanswered.rethrow(e);
            log.error("Cannot complete append", e);
            return null;
        }
    }

    @Override
    public Verifier.DefaultVerifier getVerifier(KeyCoordinates coordinates) {
        try {
            return complete(kel -> kel.getVerifier(coordinates));
        } catch (Throwable e) {
            Unanswered.rethrow(e);
            log.error("Cannot complete append", e);
            return null;
        }
    }

    protected <T, I> T complete(Function<K, I> func) {
        try {
            @SuppressWarnings("unchecked")
            final var result = (T) kelSupplier.apply(func);
            return result;
        } catch (InvalidKeyEventException | UnmetSigningThresholdException | UnmetWitnessThresholdException
                 | MissingSealException e) {
            // The log did not take the event, and the caller has to know
            throw e;
        } catch (Throwable t) {
            Unanswered.rethrow(t);
            log.error("Error completing cache", t);
            return null;
        }
    }
}
