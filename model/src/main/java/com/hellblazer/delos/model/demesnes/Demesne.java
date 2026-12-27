/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model.demesnes;

import java.util.List;

import com.hellblazer.delos.stereotomy.event.proto.EventCoords;
import com.hellblazer.delos.stereotomy.event.proto.Ident;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.event.DelegatedInceptionEvent;
import com.hellblazer.delos.stereotomy.event.DelegatedRotationEvent;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification.Builder;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;

/**
 * Domain Isolate interface
 *
 * @author hal.hildebrand
 */
public interface Demesne {

    boolean active();

    void commit(EventCoords coordinates);

    SelfAddressingIdentifier getId();

    /** The first identity of the demesne. One that has kept an identity refuses this, see {@link #resume()} */
    DelegatedInceptionEvent inception(Ident identifier, Builder<SelfAddressingIdentifier> specification);

    /**
     * Take up the identity that an earlier run has left in the directory of the demesne. It is started without inception
     * and commit then.
     *
     * @return false if there is none: it has no directory, or this is its first run
     * @throws IllegalStateException if there is one, and it cannot be used
     */
    boolean resume();

    DelegatedRotationEvent rotate(RotationSpecification.Builder specification);

    void start();

    void stop();

    void viewChange(Digest viewId, List<EventCoordinates> joining, List<Digest> leaving);

}
