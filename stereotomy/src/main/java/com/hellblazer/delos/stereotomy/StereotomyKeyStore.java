/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.InteractionEvent;
import com.hellblazer.delos.stereotomy.event.RotationEvent;
import com.hellblazer.delos.stereotomy.identifier.Identifier;

import java.security.KeyPair;
import java.util.List;
import java.util.Optional;

/**
 * The interface for a keystore that tracks KeyPairs by keyCoordinates, and knows about current and next keypairs
 * associated with those coordinates
 *
 * @author hal.hildebrand
 */
public interface StereotomyKeyStore {

    Optional<KeyPair> getKey(String alias);

    Optional<KeyPair> getKey(KeyCoordinates keyCoordinates);

    Optional<KeyPair> getNextKey(KeyCoordinates keyCoordinates);

    /**
     * @return the interactions that were made with the current key of the identifier, the first one first
     */
    List<InteractionEvent> getInteractions(Identifier identifier);

    /**
     * @return the rotation of the identifier that was not confirmed, if there is one
     */
    Optional<UnconfirmedRotation> getUnconfirmed(Identifier identifier);

    void removeKey(KeyCoordinates keyCoordinates);

    void removeKey(String alias);

    void removeNextKey(KeyCoordinates keyCoordinates);

    void removeInteractions(Identifier identifier, List<InteractionEvent> interactions);

    void removeUnconfirmed(Identifier identifier);

    /**
     * Keep an interaction that was made with the current key, after those kept before. The log can not tell which they
     * are: whoever gets hold of the key can write others there. So a store that does not have all of them, because it is
     * an older copy or was not saved after the last one, has the controller take its own for those of someone else, and
     * its next rotation removes them from the log.
     */
    void storeInteraction(InteractionEvent interaction);

    void storeKey(String alias, KeyPair keyPair);

    void storeKey(KeyCoordinates keyCoordinates, KeyPair keyPair);

    void storeNextKey(KeyCoordinates keyCoordinates, KeyPair keyPair);

    /**
     * Keep a rotation until the log has accepted or refused it, as long as the keys are kept. Once this returns, a
     * process that starts with these keys has to find it: replicas that hold the rotation refuse any other.
     */
    void storeUnconfirmed(UnconfirmedRotation rotation);

    /**
     * A rotation that may have reached some replicas of the log
     *
     * @param rotation    the event
     * @param attachments what is appended with it
     */
    record UnconfirmedRotation(RotationEvent rotation, List<AttachmentEvent> attachments) {
    }

}
