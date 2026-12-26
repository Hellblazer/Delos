/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy.processing;

import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.event.InteractionEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.RotationEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.Seal.EventSeal;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import org.joou.ULong;

import java.util.Collections;
import java.util.Optional;

/**
 * Finds the seal with which a delegator confirms the inception or rotation of a delegate. Anybody can name a delegator,
 * so only the seal shows that it has agreed.
 *
 * @author hal.hildebrand
 */
@FunctionalInterface
public interface Delegations {
    /** Looks in the log that the event is appended to, which has the delegator's events as well */
    Delegations SAME_LOG = (kerl, delegator, event) -> {
        var digest = event.hash(kerl.getDigestAlgorithm());
        var state = kerl.getKeyState(delegator);
        while (state != null) {
            var sealing = kerl.getKeyEvent(state.getCoordinates());
            if (sealing == null) {
                break;
            }
            var seals = switch (sealing) {
                case InteractionEvent interaction -> interaction.getSeals();
                case RotationEvent rotation -> rotation.getSeals();
                default -> Collections.<Seal>emptyList();
            };
            for (int i = 0; i < seals.size(); i++) {
                if (seals.get(i) instanceof EventSeal seal && event.getIdentifier().equals(seal.getPrefix())
                && digest.equals(seal.getDigest()) && event.getSequenceNumber().longValue() == seal.getSequenceNumber()) {
                    return Optional.of(new Place(sealing.getSequenceNumber(), i));
                }
            }
            state = EventCoordinates.NONE.equals(sealing.getPrevious()) ? null : kerl.getKeyState(sealing.getPrevious());
        }
        return Optional.empty();
    };

    /**
     * For a log that need not have the events of the delegator. It takes any delegated event, and no rotation gives way to
     * another. Whoever reads from it has to look for the seals.
     */
    Delegations NOT_CHECKED = (_, _, _) -> Optional.of(new Place(ULong.valueOf(0), 0));

    /** @return where the log of the delegator has the seal of the event, or empty if it has none */
    Optional<Place> seal(KERL kerl, Identifier delegator, KeyEvent event);

    /** The event of the delegator that has the seal, and which of its seals it is */
    record Place(ULong sequenceNumber, int index) implements Comparable<Place> {
        @Override
        public int compareTo(Place other) {
            var order = sequenceNumber.compareTo(other.sequenceNumber);
            return order != 0 ? order : Integer.compare(index, other.index);
        }
    }
}
