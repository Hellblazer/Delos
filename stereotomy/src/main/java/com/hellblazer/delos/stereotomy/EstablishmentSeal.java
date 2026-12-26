/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.event.KeyEvent;

/**
 * Names the event that established the keys a statement is signed with. By the hash, as the coordinates of an event hold
 * the digest of the one before, which conflicting events share.
 *
 * @param sequenceNumber - of the event
 * @param digest         - of the event
 */
public record EstablishmentSeal(long sequenceNumber, Digest digest) {

    public static EstablishmentSeal of(KeyEvent event, DigestAlgorithm algorithm) {
        return new EstablishmentSeal(event.getSequenceNumber().longValue(), event.hash(algorithm));
    }
}
