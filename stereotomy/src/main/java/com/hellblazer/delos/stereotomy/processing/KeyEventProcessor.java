/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy.processing;

import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.Attachment;
import com.hellblazer.delos.stereotomy.event.DelegatedEstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.DelegatedInceptionEvent;
import com.hellblazer.delos.stereotomy.event.DelegatedRotationEvent;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.InceptionEvent;
import com.hellblazer.delos.stereotomy.event.InteractionEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.RotationEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * @author hal.hildebrand
 */
public class KeyEventProcessor implements Validator, KeyEventVerifier {
    private static final Logger log = LoggerFactory.getLogger(KeyEventProcessor.class);

    private final KERL kerl;
    private final BiFunction<KeyState, KeyEvent, KeyState> keyStateProcessor;
    private final Delegations                              delegations;

    /** For a log that has the events of the delegators as well */
    public KeyEventProcessor(KERL kerl) {
        this(kerl, Delegations.SAME_LOG);
    }

    public KeyEventProcessor(KERL kerl, Delegations delegations) {
        this(kerl, new KeyStateProcessor(kerl), delegations);
    }

    public KeyEventProcessor(KERL kerl, BiFunction<KeyState, KeyEvent, KeyState> keyStateProcessor) {
        this(kerl, keyStateProcessor, Delegations.SAME_LOG);
    }

    public KeyEventProcessor(KERL kerl, BiFunction<KeyState, KeyEvent, KeyState> keyStateProcessor,
                             Delegations delegations) {
        this.kerl = kerl;
        this.keyStateProcessor = keyStateProcessor;
        this.delegations = delegations;
    }

    public Attachment process(AttachmentEvent attachmentEvent) throws AttachmentEventProcessingException {
        KeyEvent event;
        event = kerl.getKeyEvent(attachmentEvent.coordinates());
        if (event == null) {
            throw new MissingAttachmentEventException(attachmentEvent, attachmentEvent.coordinates());
        }
        var state = kerl.getKeyState(attachmentEvent.coordinates());
        if (state == null) {
            throw new MissingAttachmentEventException(attachmentEvent, attachmentEvent.coordinates());
        }
        return verify(state, event, attachmentEvent.attachments());
    }

    /**
     * Decide whether an event may be appended to the log. An event extends an identifier from the identifier's current
     * state: the controlling keys of an earlier state may have been rotated out, so an event chained to an earlier state
     * is a fork, whatever its signature.
     * <p>
     * The one exception is recovery. A rotation may also chain to an earlier event if only interactions follow that
     * event. It then supersedes those interactions, because the pre-committed next key outranks the key that signed
     * them. An interaction supersedes nothing, and a rotation supersedes a rotation only by the word of a delegator, see
     * {@link #givesWay}.
     *
     * @param event the event to append
     * @return the stored key state if this very event is already in the log, or empty if the event is new and may be
     * processed
     * @throws InvalidKeyEventException if the event conflicts with the log
     * @throws MissingSealException     if the delegator has not sealed the event, as far as is known here
     */
    public Optional<KeyState> admit(KeyEvent event) throws InvalidKeyEventException {
        var coordinates = event.getCoordinates();
        var algorithm = kerl.getDigestAlgorithm();
        // Coordinates carry the digest of the prior event, so conflicting successors can share them
        var existing = kerl.getKeyEvent(coordinates);
        if (existing != null && existing.hash(algorithm).equals(event.hash(algorithm))
        && (!(event instanceof DelegatedRotationEvent) || isCurrent(event))) {
            return Optional.of(kerl.getKeyState(coordinates));
        }

        var current = kerl.getKeyState(event.getIdentifier());
        if (current == null) {
            return Optional.empty();
        }
        if (event instanceof InceptionEvent) {
            throw new InvalidKeyEventException("Identifier already has an inception event: " + coordinates);
        }
        if (current.getCoordinates().equals(event.getPrevious())) {
            return Optional.empty();
        }
        var previous = kerl.getKeyState(event.getPrevious());
        if (previous == null) {
            // process() reports the missing event
            return Optional.empty();
        }
        if (event instanceof RotationEvent && previous.getCoordinates().equals(event.getPrevious())
        && previous.getLastEstablishmentEvent().equals(current.getLastEstablishmentEvent())) {
            log.info("Rotation: {} supersedes the interactions up to: {}", coordinates, current.getCoordinates());
            return Optional.empty();
        }
        if (event instanceof DelegatedRotationEvent rotation && previous.getCoordinates().equals(event.getPrevious())
        && previous.getDigest().equals(event.getPriorEventDigest()) && givesWay(current, previous, rotation,
                                                                                Optional::empty)) {
            log.info("Rotation: {} supersedes the log up to: {}", coordinates, current.getCoordinates());
            return Optional.empty();
        }
        throw new InvalidKeyEventException(
        String.format("Event %s does not extend the current state %s", coordinates, current.getCoordinates()));
    }

    /**
     * Whether what the log has after an event gives way to a rotation of a delegated identifier. A rotation without a seal
     * is no event of the delegate. It can have had one: a rotation of the delegator takes out the interactions of whoever
     * had its key, and the seals in them. So the log goes back to before the first such rotation, however many follow.
     * <p>
     * Of two rotations that are both sealed the one that was sealed later counts, unless the other one had been followed
     * by then: a rotation that the delegator has seen followed cannot be replaced, or else whoever has an old key could
     * do so. That is the rule of KERI, but by the order of the seals. KERI goes by what a log has when the later one
     * arrives, and logs that are told in different orders would stay different.
     *
     * @param previous the state that the rotation, or the interactions that come with it, go on from
     * @param follower where the rotation that follows the new one is sealed, if there is one
     */
    private boolean givesWay(KeyState current, KeyState previous, DelegatedRotationEvent rotation,
                             Supplier<Optional<Delegations.Place>> follower) {
        var stored = kerl.getKeyState(previous.getIdentifier(), previous.getSequenceNumber());
        if (stored == null || !stored.getDigest().equals(previous.getDigest())) {
            return false; // superseded itself
        }
        var delegator = current.getDelegatingIdentifier().orElse(null);
        if (delegator == null) {
            return false;
        }
        var later = new ArrayDeque<KeyEvent>();
        for (var at = current.getLastEstablishmentEvent();
             at.getSequenceNumber().compareTo(previous.getSequenceNumber()) > 0; ) {
            var establishment = kerl.getKeyEvent(at);
            var before = establishment == null ? null : kerl.getKeyState(establishment.getPrevious());
            if (before == null) {
                return false;
            }
            later.addFirst(establishment);
            at = before.getLastEstablishmentEvent();
        }
        if (later.isEmpty()) {
            return false;
        }
        var sealed = delegations.seal(kerl, delegator, rotation)
                                .orElseThrow(() -> new MissingSealException(rotation, delegator));
        var first = delegations.seal(kerl, delegator, later.removeFirst());
        if (first.isEmpty()) {
            return true;
        }
        if (sealed.compareTo(first.get()) > 0) {
            var next = later.isEmpty() ? Optional.<Delegations.Place>empty()
                                       : delegations.seal(kerl, delegator, later.getFirst());
            return next.isEmpty() || next.get().compareTo(sealed) > 0;
        }
        return follower.get().filter(place -> place.compareTo(first.get()) < 0).isPresent();
    }

    /**
     * @return the first of the events that are looked at together, see {@link #recovery}: the interactions of one
     * identifier up to its rotation, or else the first event
     */
    public static List<KeyEvent> run(List<KeyEvent> events) {
        var length = 0;
        while (length < events.size() && events.get(length) instanceof InteractionEvent
        && events.get(length).getIdentifier().equals(events.getFirst().getIdentifier())) {
            length++;
        }
        if (length == 0 || length < events.size() && events.get(length) instanceof RotationEvent
        && events.get(length).getIdentifier().equals(events.getFirst().getIdentifier())) {
            length++;
        }
        return events.subList(0, length);
    }

    /**
     * Decide whether events go in the place of what the log has after the last establishment event. The controller, or
     * whoever has its current key, can sign conflicting interactions, and a log that has the wrong one refuses all that
     * follows the other. Only the controller has the pre-committed next key, so the interactions that its rotation follows
     * are those that count, whoever signed them. So they are taken together, or not at all.
     *
     * @param run  events that {@link #run} has put together
     * @param rest what comes after them. The next rotation can decide which of two rotations of a delegate counts
     * @return those events, each verified, with the state after it. Empty if they are to be appended one by one, as they do
     * not go on from an event since the last establishment event of this log or do not conflict with it, or no rotation
     * follows them
     * @throws InvalidKeyEventException if one of the events is not valid
     */
    public List<Recovered> recovery(List<KeyEvent> run, List<KeyEvent> rest) throws InvalidKeyEventException {
        if (!(run.getLast() instanceof RotationEvent rotation)
        || run.size() < 2 && !(rotation instanceof DelegatedRotationEvent)) {
            return Collections.emptyList();
        }
        var first = run.getFirst();
        var current = kerl.getKeyState(first.getIdentifier());
        var interactions = run.subList(0, run.size() - 1);
        // they may go on from interactions that this log has
        var state = kerl.getKeyState(first.getPrevious());
        var replaces = current != null && state != null && rotation instanceof DelegatedRotationEvent delegated
                       && !state.getLastEstablishmentEvent().equals(current.getLastEstablishmentEvent())
                       && !isCurrent(rotation) && state.getDigest().equals(first.getPriorEventDigest())
                       && givesWay(current, state, delegated, () -> follower(state, run, rest));
        if (!replaces && interactions.stream().noneMatch(interaction -> {
            var stored = kerl.getKeyEvent(interaction.getCoordinates());
            return stored != null && !same(stored, interaction);
        })) {
            return Collections.emptyList();
        }
        if (current == null || state == null || !replaces && !state.getLastEstablishmentEvent()
                                                      .equals(current.getLastEstablishmentEvent())) {
            return Collections.emptyList();
        }
        // Before the interactions are verified, as there can be many of them and anyone can send rotations without a seal
        if (rotation instanceof DelegatedRotationEvent) {
            var delegator = state.getDelegatingIdentifier().orElse(null);
            if (delegator == null || delegations.seal(kerl, delegator, rotation).isEmpty()) {
                throw new MissingSealException(rotation, delegator);
            }
        }
        var recovered = verified(state, run);
        log.info("Rotation: {} supersedes the interactions up to: {}, and brings: {} of its own",
                 rotation.getCoordinates(), current.getCoordinates(), interactions.size());
        return recovered;
    }

    /** @return where the rotation that follows the one at the end of the run is sealed, if it comes with it and is valid */
    private Optional<Delegations.Place> follower(KeyState state, List<KeyEvent> run, List<KeyEvent> rest) {
        var next = rest.isEmpty() ? Collections.<KeyEvent>emptyList() : run(rest);
        if (next.isEmpty() || !(next.getLast() instanceof DelegatedRotationEvent follower)) {
            return Optional.empty();
        }
        try {
            verified(verified(state, run).getLast().state(), next);
        } catch (KeyEventProcessingException e) {
            log.debug("Not followed by: {}", follower.getCoordinates(), e);
            return Optional.empty();
        }
        return state.getDelegatingIdentifier().flatMap(delegator -> delegations.seal(kerl, delegator, follower));
    }

    /** @return the events, each with the state after it, if each is valid and follows the one before */
    private List<Recovered> verified(KeyState state, List<KeyEvent> events) {
        var verified = new ArrayList<Recovered>();
        for (var event : events) {
            // The signature does not cover the coordinates of the previous event, and the log is read by following them
            if (!state.getDigest().equals(event.getPriorEventDigest())
            || !state.getCoordinates().equals(event.getPrevious())) {
                throw new InvalidKeyEventException(
                "Event %s does not follow: %s".formatted(event.getCoordinates(), state.getCoordinates()));
            }
            state = process(state, event);
            verified.add(new Recovered(event, state));
        }
        return verified;
    }

    /** Whether the event is in the log and nothing has taken its place. A log can keep what was superseded */
    private boolean isCurrent(KeyEvent event) {
        var state = kerl.getKeyState(event.getIdentifier(), event.getSequenceNumber());
        return state != null && state.getDigest().equals(event.hash(kerl.getDigestAlgorithm()));
    }

    private boolean same(KeyEvent a, KeyEvent b) {
        return a.hash(kerl.getDigestAlgorithm()).equals(b.hash(kerl.getDigestAlgorithm()));
    }

    public KeyState process(KeyEvent event) throws KeyEventProcessingException {
        KeyState previousState = null;

        if (!(event instanceof InceptionEvent)) {
            previousState = kerl.getKeyState(event.getPrevious());
            if (previousState == null) {
                throw new MissingEventException(event, event.getPrevious());
            }
        }

        return process(previousState, event);
    }

    public KeyState process(KeyState previousState, KeyEvent event) throws KeyEventProcessingException {
        if (!(event instanceof InceptionEvent) && previousState != null && !event.getIdentifier()
                                                                                 .equals(previousState.getIdentifier())) {
            throw new InvalidKeyEventException(
            String.format("Event %s is chained to another identifier: %s", event.getCoordinates(),
                          previousState.getCoordinates()));
        }
        // Conflicting events can share coordinates, so the coordinates do not show which of them an event follows. A log
        // that holds the wrong one of two interactions takes the rotation with the interactions before it, see recovery.
        if (!(event instanceof InceptionEvent) && previousState != null && !previousState.getDigest()
                                                                                         .equals(
                                                                                         event.getPriorEventDigest())) {
            throw new InvalidKeyEventException(
            String.format("Event %s does not follow the stored event at %s", event.getCoordinates(),
                          previousState.getCoordinates()));
        }

        authenticateEvent(previousState, event);

        // Validate sequence number continuity
        validateSequenceNumber(previousState, event);

        validateKeyEventData(previousState, event, kerl);
        if (event instanceof DelegatedEstablishmentEvent) {
            var delegator = event instanceof DelegatedInceptionEvent inception ? inception.getDelegatingPrefix()
                                                                              : previousState.getDelegatingIdentifier()
                                                                                             .orElse(null);
            if (delegator == null || delegations.seal(kerl, delegator, event).isEmpty()) {
                throw new MissingSealException(event, delegator);
            }
        }

        KeyState newState = keyStateProcessor.apply(previousState, event);

        return newState;
    }

    /**
     * Authenticate that the event signature is valid for the given key state.
     * For inception events, verifies against the keys in the event itself.
     * For other events, verifies against the previous/current state keys.
     *
     * The signature is verified against the event specification (the signed data),
     * not the complete event which includes the signature itself.
     *
     * @param state the key state to verify against (null for inception)
     * @param event the event to authenticate
     * @throws InvalidKeyEventException if signature is missing or invalid
     */
    private void authenticateEvent(KeyState state, KeyEvent event) throws InvalidKeyEventException {
        JohnHancock signature;
        try {
            signature = event.getAuthentication();
        } catch (RuntimeException e) {
            log.error("Event signature cannot be read for {}", event.getCoordinates(), e);
            throw new InvalidKeyEventException("Event signature cannot be read for " + event.getCoordinates());
        }
        if (signature == null) {
            log.error("Event missing signature authentication for {}", event.getCoordinates());
            throw new InvalidKeyEventException("Event missing signature authentication for " + event.getCoordinates());
        }

        // Get the signed data (the specification, not the complete event with signature)
        var signedData = event.getSignedBytes();

        // For inception events, verify against the keys in the event itself
        // For other events, verify against the previous/current state
        var keys = (event instanceof EstablishmentEvent ee) ? ee.getKeys() : state.getKeys();
        var threshold = (event instanceof EstablishmentEvent ee) ? ee.getSigningThreshold() : state.getSigningThreshold();

        if (signature.signatureCount() > keys.size()) {
            // a signature that belongs to no key would never be checked, and copies of the event would differ in it
            throw new InvalidKeyEventException("More signatures than keys for " + event.getCoordinates());
        }

        var verifier = new DefaultVerifier(keys);
        boolean verified;
        try {
            verified = verifier.verify(threshold, signature, signedData);
        } catch (RuntimeException e) {
            // the event names the algorithm of its signature, which need not fit the keys
            log.error("Event signature cannot be verified for {}", event.getCoordinates(), e);
            verified = false;
        }

        if (!verified) {
            log.error("Event signature verification failed for {}", event.getCoordinates());
            throw new InvalidKeyEventException("Event signature verification failed for " + event.getCoordinates());
        }

        log.trace("Event signature verified for {}", event.getCoordinates());
    }

    /**
     * Validate that the event sequence number is exactly one more than the previous state.
     * Inception events are skipped as they are validated separately.
     *
     * @param previousState the previous key state (null for inception)
     * @param event the event to validate
     * @throws InvalidKeyEventException if sequence number is invalid
     */
    private void validateSequenceNumber(KeyState previousState, KeyEvent event) throws InvalidKeyEventException {
        if (event instanceof InceptionEvent) {
            // Inception events are validated in validateKeyEventData - must be 0
            return;
        }

        if (previousState == null) {
            throw new InvalidKeyEventException("Non-inception event requires previous state for sequence validation");
        }

        var expected = previousState.getSequenceNumber().add(ULong.valueOf(1));
        if (!event.getSequenceNumber().equals(expected)) {
            log.error("Invalid sequence number for {}: expected {}, got {}",
                     event.getCoordinates(), expected, event.getSequenceNumber());
            throw new InvalidKeyEventException(
                String.format("Invalid sequence number for %s: expected %s, got %s",
                             event.getCoordinates(), expected, event.getSequenceNumber())
            );
        }

        log.trace("Sequence number validated for {}: {}", event.getCoordinates(), event.getSequenceNumber());
    }

    private Attachment verify(KeyState state, KeyEvent event, Attachment attachments) {
        if (state.getWitnessThreshold() > 0 && !state.getWitnesses().isEmpty()) {
            var validEndorsements = verifyEndorsements(state, event, attachments.endorsements());
            return new Attachment() {
                @Override
                public Map<Integer, JohnHancock> endorsements() {
                    return validEndorsements;
                }

                @Override
                public List<Seal> seals() {
                    return attachments.seals();
                }
            };
        }
        return attachments;
    }

    /** An event that goes in the place of what the log has, and the state after it */
    public record Recovered(KeyEvent event, KeyState state) {
    }
}
