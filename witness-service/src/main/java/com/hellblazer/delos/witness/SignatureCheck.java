/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.witness;

import com.hellblazer.delos.cryptography.bls.BLSSignature;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.identifier.Identifier;

import java.util.List;

/**
 * Says whose BLS signatures count for an event, and whether one is right
 *
 * @author hal.hildebrand
 */
public interface SignatureCheck {
    /** The witnesses of the event in the present view, by their seats. Asked while other signatures wait */
    List<Identifier> committee(EventCoordinates event);

    /** Whether this is the member's signature of {@link WitnessContext#signedBy(EventCoordinates)} */
    boolean verify(EventCoordinates event, Identifier member, BLSSignature signature);
}
