/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.ControlledIdentifier;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.Stereotomy;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.DelegatedInceptionEvent;
import com.hellblazer.delos.stereotomy.event.DelegatedRotationEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The control interface for a node
 *
 * @author hal.hildebrand
 */
public class Thoth {
    private static final Logger                                                   log         = LoggerFactory.getLogger(
    Thoth.class);
    private final        Stereotomy                                               stereotomy;
    private final        Consumer<ControlledIdentifier<SelfAddressingIdentifier>> onInception;
    private volatile     SelfAddressingIdentifier                                 controller;
    private volatile     ControlledIdentifier<SelfAddressingIdentifier>           identifier;
    private volatile     Consumer<EventCoordinates>                               pending;
    private              AtomicBoolean                                            initialized = new AtomicBoolean();

    public Thoth(Stereotomy stereotomy) {
        this(stereotomy, identifier -> {
        });
    }

    public Thoth(Stereotomy stereotomy, Consumer<ControlledIdentifier<SelfAddressingIdentifier>> onInception) {
        this.stereotomy = stereotomy;
        this.onInception = onInception;
    }

    public void commit(EventCoordinates coords) {
        final var commiting = pending;

        if (commiting == null) {
            log.info("No pending commitment for delegation: {}", coords);
            return;
        }

        commiting.accept(coords);
    }

    public SelfAddressingIdentifier identifier() {
        final var current = identifier;
        if (current == null) {
            throw new IllegalStateException("Identifier has not been established");
        }
        return current.getIdentifier();
    }

    public DelegatedInceptionEvent inception(SelfAddressingIdentifier controller,
                                             IdentifierSpecification.Builder<SelfAddressingIdentifier> specification) {
        if (initialized.get()) {
            throw new IllegalStateException("Already initialized for: " + identifier);
        }
        final var inception = stereotomy.newDelegatedIdentifier(controller, specification);
        pending = inception(inception);
        return inception;
    }

    /** @return whether there is an identifier, by a committed inception or as it was resumed */
    public boolean isEstablished() {
        return identifier != null;
    }

    public ControlledIdentifierMember member() {
        final var id = identifier;
        if (id == null) {
            throw new IllegalStateException("Inception has not been commited");
        }
        return new ControlledIdentifierMember(id);
    }

    /**
     * Go on with an identifier that was established before, by a Thoth with the same keys
     *
     * @throws IllegalStateException if this has an identifier already, or the given one is unknown, is not delegated, or
     *                               has other keys than those that are here
     */
    public void resume(SelfAddressingIdentifier established) {
        if (!initialized.compareAndSet(false, true)) {
            throw new IllegalStateException("Already initialized for: " + identifier);
        }
        try {
            final var control = stereotomy.controlOf(established);
            final var delegating = control.getDelegatingIdentifier().orElse(null);
            if (!(delegating instanceof SelfAddressingIdentifier by)) {
                throw new IllegalStateException("Not a delegated identifier: " + established);
            }
            if (control.getSigner() == null) {
                throw new IllegalStateException("The keys are not here of: " + established);
            }
            controller = by;
            identifier = control;
            pending = null;
            log.info("Resumed delegated identifier: {} controller: {}", established, by);
        } catch (RuntimeException e) {
            initialized.set(false);
            throw e;
        }
    }

    public DelegatedRotationEvent rotate(RotationSpecification.Builder specification) {
        if (identifier == null) {
            throw new IllegalStateException("Identifier has not been established");
        }
        if (pending != null) {
            throw new IllegalStateException("Still pending previous commitment");
        }
        final var rot = identifier.delegateRotate(specification);
        pending = rotation(rot);
        return rot;
    }

    private Consumer<EventCoordinates> inception(DelegatedInceptionEvent incp) {
        return coordinates -> {
            if (!initialized.compareAndSet(false, true)) {
                return;
            }
            try {
                var commitment = ProtobufEventFactory.INSTANCE.attachment(incp, new AttachmentImpl(
                Seal.EventSeal.construct(coordinates.getIdentifier(), coordinates.getDigest(),
                                         coordinates.getSequenceNumber().longValue())));
                ControlledIdentifier<SelfAddressingIdentifier> cid = stereotomy.commit(incp, commitment);
                identifier = cid;
                controller = (SelfAddressingIdentifier) identifier.getDelegatingIdentifier().get();
                pending = null;
                if (onInception != null) {
                    log.info("Notifying inception complete for: {} controller: {}", identifier.getIdentifier(), controller);
                    onInception.accept(identifier);
                }
                log.info("Created delegated identifier: {} controller: {}", identifier.getIdentifier(), controller);
            } catch (Exception e) {
                log.error("Failed to complete inception, resetting initialized flag", e);
                initialized.set(false);
                throw e;
            }
        };
    }

    private Consumer<EventCoordinates> rotation(DelegatedRotationEvent rot) {
        return coordinates -> {
            var commitment = ProtobufEventFactory.INSTANCE.attachment(rot, new AttachmentImpl(
            Seal.EventSeal.construct(coordinates.getIdentifier(), coordinates.getDigest(),
                                     coordinates.getSequenceNumber().longValue())));
            Void cid = identifier.commit(rot, commitment);
            pending = null;
            log.info("Rotated delegated identifier: {} controller: {}", identifier.getCoordinates(), controller,
                     identifier.getCoordinates());
        };
    }
}
