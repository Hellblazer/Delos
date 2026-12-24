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
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.InceptionEvent;
import com.hellblazer.delos.stereotomy.event.InteractionEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.RotationEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;

/**
 * @author hal.hildebrand
 */
public class KeyEventProcessor implements Validator, KeyEventVerifier {
    private static final Logger log = LoggerFactory.getLogger(KeyEventProcessor.class);

    private final KERL kerl;
    private final BiFunction<KeyState, KeyEvent, KeyState> keyStateProcessor;

    public KeyEventProcessor(KERL kerl) {
        this(kerl, new KeyStateProcessor(kerl));
    }

    public KeyEventProcessor(KERL kerl, BiFunction<KeyState, KeyEvent, KeyState> keyStateProcessor) {
        this.kerl = kerl;
        this.keyStateProcessor = keyStateProcessor;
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
     * them. An interaction supersedes nothing, and a rotation never supersedes a rotation.
     *
     * @param event the event to append
     * @return the stored key state if this very event is already in the log, or empty if the event is new and may be
     * processed
     * @throws InvalidKeyEventException if the event conflicts with the log
     */
    public Optional<KeyState> admit(KeyEvent event) throws InvalidKeyEventException {
        var coordinates = event.getCoordinates();
        var algorithm = kerl.getDigestAlgorithm();
        // Coordinates carry the digest of the prior event, so conflicting successors can share them
        var existing = kerl.getKeyEvent(coordinates);
        if (existing != null && existing.hash(algorithm).equals(event.hash(algorithm))) {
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
        throw new InvalidKeyEventException(
        String.format("Event %s does not extend the current state %s", coordinates, current.getCoordinates()));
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
        // Conflicting events can share coordinates, so the coordinates do not show which of them an interaction follows.
        // Rotations are exempt: a replica that holds the wrong one of two interactions must still accept a rotation that
        // directly follows them, which retires the key. Where another interaction came between, that is refused here, and
        // the replica cannot take the rotation either.
        if (event instanceof InteractionEvent && previousState != null && !previousState.getDigest()
                                                                                        .equals(
                                                                                        event.getPriorEventDigest())) {
            throw new InvalidKeyEventException(
            String.format("Event %s does not follow the stored event at %s", event.getCoordinates(),
                          previousState.getCoordinates()));
        }

        // Authenticate event signature before processing
        // NOTE: Inception events are authenticated through identifier validation, not signature authentication
        if (!(event instanceof InceptionEvent)) {
            authenticateEvent(previousState, event);
        }

        // Validate sequence number continuity
        validateSequenceNumber(previousState, event);

        validateKeyEventData(previousState, event, kerl);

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
        var signature = event.getAuthentication();
        if (signature == null) {
            log.error("Event missing signature authentication for {}", event.getCoordinates());
            throw new InvalidKeyEventException("Event missing signature authentication for " + event.getCoordinates());
        }

        // Get the signed data (the specification, not the complete event with signature)
        var signedData = getSignedData(event);

        // For inception events, verify against the keys in the event itself
        // For other events, verify against the previous/current state
        var keys = (event instanceof EstablishmentEvent ee) ? ee.getKeys() : state.getKeys();
        var threshold = (event instanceof EstablishmentEvent ee) ? ee.getSigningThreshold() : state.getSigningThreshold();

        var verifier = new DefaultVerifier(keys);
        var verified = verifier.verify(threshold, signature, signedData);

        if (!verified) {
            log.error("Event signature verification failed for {}", event.getCoordinates());
            throw new InvalidKeyEventException("Event signature verification failed for " + event.getCoordinates());
        }

        log.trace("Event signature verified for {}", event.getCoordinates());
    }

    /**
     * Get the signed data from an event. The event signature is over the specification,
     * not the complete event which includes the signature itself.
     *
     * @param event the event
     * @return the bytes that were signed
     */
    private byte[] getSignedData(KeyEvent event) {
        if (event instanceof InceptionEvent ie) {
            return ie.getInceptionStatement();
        } else if (event instanceof com.hellblazer.delos.stereotomy.event.protobuf.RotationEventImpl re) {
            return re.toRotationEvent_().getSpecification().toByteArray();
        } else if (event instanceof com.hellblazer.delos.stereotomy.event.protobuf.InteractionEventImpl ie) {
            return ie.toInteractionEvent_().getSpecification().toByteArray();
        } else {
            // Fallback for unknown event types - this should not happen
            log.warn("Unknown event type for signature verification: {}", event.getClass());
            return event.getBytes();
        }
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
}
