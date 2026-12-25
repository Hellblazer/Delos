/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy.processing;

import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KEL;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.BiPredicate;

/**
 * Which of two signatures by the same witness or validator a log keeps. Anybody can bring one, so for an event that is
 * in the log, a signature gives way only to one that verifies, and only if it does not verify itself. Signatures may
 * also come before their event. They cannot be verified then, and the last one is kept until the event is there.
 *
 * @author hal.hildebrand
 */
public final class ReceivedSignatures {
    private static final Logger log = LoggerFactory.getLogger(ReceivedSignatures.class);

    private ReceivedSignatures() {
    }

    /**
     * @param stored  the endorsement in the log, or null
     * @param offered the endorsement that was received
     * @return the endorsement of the event by the witness to keep
     */
    public static JohnHancock endorsement(KEL log, EventCoordinates coordinates, int witness, JohnHancock stored,
                                          JohnHancock offered) {
        return choose(log, coordinates, stored, offered, (event, signature) -> {
            var state = log.getKeyState(coordinates);
            if (state == null || witness < 0 || witness >= state.getWitnesses().size()) {
                return false;
            }
            var key = state.getWitnesses().get(witness).getPublicKey();
            return SignatureAlgorithm.lookup(key).verify(key, signature, event.getSignedBytes());
        });
    }

    /**
     * @param stored  the validation in the log, or null
     * @param offered the validation that was received
     * @return the validation of the event by the validator to keep. When the validator is not in this log nothing can
     * tell them apart, and it is the last one: with the first, one that is wrong could never be put right. Who can read
     * the validator's key state from elsewhere has to do that first, and offer only what {@link #verifies}
     */
    public static JohnHancock validation(KEL log, EventCoordinates coordinates, EventCoordinates validator,
                                         JohnHancock stored, JohnHancock offered) {
        if (stored != null && log.getKeyState(validator) == null) {
            return offered;
        }
        return choose(log, coordinates, stored, offered, (event, signature) -> {
            var state = log.getKeyState(validator);
            return state != null && validates(state, event, signature);
        });
    }

    /**
     * @param validator the key state of the validator at the coordinates that the validation names
     * @return whether the signature is a validation of the event by the validator
     */
    public static boolean verifies(KeyState validator, KeyEvent event, JohnHancock signature) {
        return verifies((e, s) -> validates(validator, e, s), event, signature);
    }

    private static boolean validates(KeyState validator, KeyEvent event, JohnHancock signature) {
        return !validator.getKeys().isEmpty() && new DefaultVerifier(validator.getKeys()).verify(
        validator.getSigningThreshold(), signature, event.getSignedBytes());
    }

    private static JohnHancock choose(KEL kel, EventCoordinates coordinates, JohnHancock stored, JohnHancock offered,
                                      BiPredicate<KeyEvent, JohnHancock> verifies) {
        if (stored == null || stored.equals(offered)) {
            return offered;
        }
        var event = kel.getKeyEvent(coordinates);
        if (event == null) {
            return offered;
        }
        return verifies(verifies, event, offered) && !verifies(verifies, event, stored) ? offered : stored;
    }

    private static boolean verifies(BiPredicate<KeyEvent, JohnHancock> verifies, KeyEvent event,
                                    JohnHancock signature) {
        try {
            return verifies.test(event, signature);
        } catch (RuntimeException e) {
            // the signature names its algorithm, which need not fit the key
            log.debug("Signature of: {} cannot be verified", event.getCoordinates(), e);
            return false;
        }
    }
}
