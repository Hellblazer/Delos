/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy.mem;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.caching.CachingKERL;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.Attachment;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.processing.Delegations;
import com.hellblazer.delos.stereotomy.processing.KeyEventProcessor;
import com.hellblazer.delos.stereotomy.processing.ReceivedSignatures;
import org.joou.ULong;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import static com.hellblazer.delos.cryptography.QualifiedBase64.qb64;
import static com.hellblazer.delos.stereotomy.identifier.QualifiedBase64Identifier.qb64;

/**
 * @author hal.hildebrand
 */
public class MemKERL implements KERL.AppendKERL {

    private final DigestAlgorithm                                           digestAlgorithm;
    // Order by <stateOrdering>
    private final Map<String, KeyEvent>                                     events                   = new ConcurrentHashMap<>();
    private final Map<Digest, String>                                       eventsByHash             = new ConcurrentHashMap<>();
    // Order by <stateOrdering>
    private final Map<String, KeyState>                                     keyState                 = new ConcurrentHashMap<>();
    // Order by <identifier>
    private final Map<String, String>                                       keyStateByIdentifier     = new ConcurrentHashMap<>();
    private final Map<String, Digest>                                       locationToHash           = new ConcurrentHashMap<>();
    private final Map<String, String>                                       sequenceNumberToLocation = new ConcurrentHashMap<>();
    private final KeyEventProcessor                                         processor;
    // Order by <receiptOrdering>
    private final Map<String, Attachment>                                   receipts                 = new ConcurrentHashMap<>();
    // Order by <coordinateOrdering>
    private final Map<EventCoordinates, Map<EventCoordinates, JohnHancock>> validations              = new ConcurrentHashMap<>();
    // Per-identifier locks to serialize append operations
    private final Map<String, ReentrantLock>                                identifierLocks          = new ConcurrentHashMap<>();

    /** A log that takes the events of a delegate once it has the seals of the delegator */
    public MemKERL(DigestAlgorithm digestAlgorithm) {
        this(digestAlgorithm, Delegations.SAME_LOG);
    }

    public MemKERL(DigestAlgorithm digestAlgorithm, Delegations delegations) {
        this.digestAlgorithm = digestAlgorithm;
        this.processor = new KeyEventProcessor(this, delegations);
    }

    /**
     * Ordering by
     *
     * <pre>
     * <coords.identifier, coords.sequenceNumber, coords.digest>
     * </pre>
     */
    public static String coordinateOrdering(EventCoordinates coords) {
        return qb64(coords.getIdentifier()) + ':' + coords.getSequenceNumber() + ':' + qb64(coords.getDigest());
    }

    public static String receiptDigestSuffix(EventCoordinates event, EventCoordinates signer) {
        return qb64(event.getDigest()) + ':' + qb64(signer.getDigest());
    }

    public static String locationOrdering(Identifier identifier, ULong sequenceNumber) {
        return qb64(identifier) + ':' + sequenceNumber;
    }

    /**
     * Ordering by
     *
     * <pre>
     * <event.identifier, signer.identifier, event.sequenceNumber, signer.sequenceNumber, event.digest, signer.digest>
     * </pre>
     */
    public static String receiptOrdering(EventCoordinates event, EventCoordinates signer) {
        return receiptPrefix(event, signer) + receiptSequence(event, signer) + receiptDigestSuffix(event, signer);
    }

    public static String receiptPrefix(EventCoordinates event, EventCoordinates signer) {
        return receiptPrefix(event.getIdentifier(), signer.getIdentifier());
    }

    public static String receiptPrefix(Identifier forIdentifier, Identifier forIdentifier2) {
        return qb64(forIdentifier) + ':' + qb64(forIdentifier2) + '.';
    }

    public static String receiptSequence(EventCoordinates event, EventCoordinates signer) {
        return event.getSequenceNumber().toString() + ':' + signer.getSequenceNumber() + '.';
    }

    @Override
    public KeyState append(KeyEvent event) {
        var lock = lockFor(event.getIdentifier());
        lock.lock();
        try {
            var stored = processor.admit(event);
            if (stored.isPresent()) {
                return stored.get();
            }
            final var newState = processor.process(event);
            append(event, newState);
            return newState;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Get or create a lock for the given identifier to serialize append operations.
     */
    private ReentrantLock lockFor(Identifier identifier) {
        return identifierLocks.computeIfAbsent(qb64(identifier), k -> new ReentrantLock());
    }

    @Override
    public Void append(List<AttachmentEvent> events) {
        events.forEach(event -> appendAttachments(event.coordinates(), event.attachments()));
        return null;
    }

    @Override
    public List<KeyState> append(List<KeyEvent> events, List<AttachmentEvent> attachments) {
        var states = new ArrayList<KeyState>();
        while (states.size() < events.size()) {
            var left = events.subList(states.size(), events.size());
            var run = KeyEventProcessor.run(left);
            var lock = lockFor(run.getFirst().getIdentifier());
            lock.lock();
            try {
                var recovered = processor.recovery(run, left.subList(run.size(), left.size()));
                if (recovered.isEmpty()) {
                    run.forEach(event -> states.add(append(event)));
                }
                for (var r : recovered) {
                    append(r.event(), r.state()); // also one that is stored, as it may have been superseded
                    states.add(r.state());
                }
            } finally {
                lock.unlock();
            }
        }
        append(attachments);
        return states;
    }

    @Override
    public Void appendValidations(EventCoordinates coordinates, Map<EventCoordinates, JohnHancock> v) {
        var lock = lockFor(coordinates.getIdentifier());
        lock.lock();
        try {
            var combined = new HashMap<>(getValidations(coordinates));
            v.forEach((validator, signature) -> combined.put(validator, ReceivedSignatures.validation(this, coordinates,
                                                                                                      validator,
                                                                                                      combined.get(
                                                                                                      validator),
                                                                                                      signature)));
            validations.put(coordinates, Collections.unmodifiableMap(combined));
        } finally {
            lock.unlock();
        }
        return null;
    }

    public AppendKERL cached() {
        return new CachingKERL(f -> f.apply(this));
    }

    @Override
    public Attachment getAttachment(EventCoordinates coordinates) {
        return receipts.get(coordinateOrdering(coordinates));
    }

    @Override
    public DigestAlgorithm getDigestAlgorithm() {
        return digestAlgorithm;
    }

    @Override
    public KeyEvent getKeyEvent(EventCoordinates coordinates) {
        return events.get(coordinateOrdering(coordinates));
    }

    @Override
    public KeyState getKeyState(EventCoordinates coordinates) {
        return keyState.get(coordinateOrdering(coordinates));
    }

    @Override
    public KeyState getKeyState(Identifier identifier) {

        String stateHash = keyStateByIdentifier.get(qb64(identifier));

        return stateHash == null ? null : keyState.get(stateHash);
    }

    @Override
    public KeyState getKeyState(Identifier identifier, ULong sequenceNumber) {
        var current = getKeyState(identifier);
        if (current == null || sequenceNumber.compareTo(current.getSequenceNumber()) > 0) {
            // anything stored beyond the current state has been superseded
            return null;
        }
        var location = sequenceNumberToLocation.get(locationOrdering(identifier, sequenceNumber));
        return location == null ? null : keyState.get(location);
    }

    @Override
    public Map<EventCoordinates, JohnHancock> getValidations(EventCoordinates coordinates) {
        return validations.getOrDefault(coordinates, Collections.emptyMap());
    }

    private void append(KeyEvent event, KeyState newState) {
        // Lock is already held by public append(KeyEvent) caller
        String coordinates = coordinateOrdering(event.getCoordinates());
        events.put(coordinates, event);
        var before = locationToHash.get(coordinates);
        if (before != null && !before.equals(newState.getDigest())) {
            // A superseded event with the same ordering; its attachments and validations do not speak for this one
            receipts.remove(coordinates);
            validations.remove(event.getCoordinates());
        }
        eventsByHash.put(newState.getDigest(), coordinates);
        locationToHash.put(coordinates, newState.getDigest());
        sequenceNumberToLocation.put(locationOrdering(event.getIdentifier(), event.getSequenceNumber()), coordinates);
        keyState.put(coordinates, newState);
        keyStateByIdentifier.put(qb64(event.getIdentifier()), coordinates);
    }

    private void appendAttachments(EventCoordinates coordinates, Attachment attachment) {
        var lock = lockFor(coordinates.getIdentifier());
        lock.lock();
        try {
            var key = coordinateOrdering(coordinates);
            receipts.put(key, combine(coordinates, attachment, receipts.getOrDefault(key, Attachment.EMPTY)));
        } finally {
            lock.unlock();
        }
    }

    private Attachment combine(EventCoordinates coordinates, Attachment attachment, Attachment previous) {
        var seals = new LinkedHashSet<>(previous.seals());
        seals.addAll(attachment.seals());
        var endorsements = new HashMap<>(previous.endorsements());
        attachment.endorsements()
                  .forEach((witness, signature) -> endorsements.put(witness,
                                                                    ReceivedSignatures.endorsement(this, coordinates,
                                                                                                   witness,
                                                                                                   endorsements.get(
                                                                                                   witness),
                                                                                                   signature)));
        return new AttachmentImpl(List.copyOf(seals), endorsements);
    }
}
