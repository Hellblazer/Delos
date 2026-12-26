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
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.Comparator;
import java.util.function.BiPredicate;

/**
 * Which of two signatures by the same witness or validator a log keeps. Anybody can bring one, so for an event that is
 * in the log, a signature gives way only to one that verifies. Of two that verify, all logs keep the same one, whatever
 * order they came in: the one with more signatures in it, as anybody can leave out some of those beyond the threshold.
 * Signatures may also come before their event. They cannot be verified then, and the last one is kept until the event is
 * there.
 * <p>
 * They are kept without their sequence number. Nothing signs it, and the event and the signer's coordinates say which
 * keys they are by.
 *
 * @author hal.hildebrand
 */
public final class ReceivedSignatures {
    private static final Logger log = LoggerFactory.getLogger(ReceivedSignatures.class);

    private static final Comparator<JohnHancock> ORDER = Comparator.comparingLong(ReceivedSignatures::parts)
                                                                   .thenComparing(
                                                                   s -> unnumbered(s).toSig().toByteArray(),
                                                                   Arrays::compareUnsigned);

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
     * the validator's key state from elsewhere has to do that first, and offer only what {@link #replaces replaces} it
     */
    public static JohnHancock validation(KEL log, EventCoordinates coordinates, EventCoordinates validator,
                                         JohnHancock stored, JohnHancock offered) {
        if (stored != null && log.getKeyState(validator) == null) {
            return unnumbered(offered);
        }
        return choose(log, coordinates, stored, offered, (event, signature) -> {
            var state = log.getKeyState(validator);
            return state != null && validates(state, event, signature);
        });
    }

    /**
     * @param validator the key state of the validator at the coordinates that the validation names
     * @return whether the offered validation of the event by the validator takes the place of the stored one
     */
    public static boolean replaces(KeyState validator, KeyEvent event, JohnHancock stored, JohnHancock offered) {
        return replaces((e, s) -> validates(validator, e, s), event, stored, offered);
    }

    private static boolean validates(KeyState validator, KeyEvent event, JohnHancock signature) {
        return !validator.getKeys().isEmpty() && new DefaultVerifier(validator.getKeys()).verify(
        validator.getSigningThreshold(), signature, event.getSignedBytes());
    }

    private static JohnHancock choose(KEL kel, EventCoordinates coordinates, JohnHancock stored, JohnHancock offered,
                                      BiPredicate<KeyEvent, JohnHancock> verifies) {
        if (stored == null || stored.equals(offered)) {
            return unnumbered(offered);
        }
        var event = kel.getKeyEvent(coordinates);
        return unnumbered(event == null || replaces(verifies, event, stored, offered) ? offered : stored);
    }

    private static boolean replaces(BiPredicate<KeyEvent, JohnHancock> verifies, KeyEvent event, JohnHancock stored,
                                    JohnHancock offered) {
        return verifies(verifies, event, offered) && (ORDER.compare(offered, stored) > 0 || !verifies(verifies, event,
                                                                                                      stored));
    }

    private static JohnHancock unnumbered(JohnHancock signature) {
        return new JohnHancock(signature.getAlgorithm(), signature.getBytes(), ULong.MIN);
    }

    private static long parts(JohnHancock signature) {
        return Arrays.stream(signature.getBytes()).filter(part -> part.length > 0).count();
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
