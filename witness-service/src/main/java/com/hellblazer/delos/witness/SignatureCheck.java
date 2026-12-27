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

import java.util.Optional;

/**
 * Says whether the BLS signature of a witness counts for an event
 *
 * @author hal.hildebrand
 */
@FunctionalInterface
public interface SignatureCheck {
    /**
     * @param seat the place of the member in the committee of the event
     * @return why the signature does not count, or empty if it does
     */
    Optional<String> refusal(EventCoordinates event, Identifier member, int seat, BLSSignature signature);
}
