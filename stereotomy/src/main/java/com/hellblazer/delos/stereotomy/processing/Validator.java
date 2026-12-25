/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy.processing;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.SigningThreshold;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KEL;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.event.*;
import com.hellblazer.delos.stereotomy.event.InceptionEvent.ConfigurationTrait;
import com.hellblazer.delos.stereotomy.identifier.BasicIdentifier;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.SelfSigningIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.KeyConfigurationDigester;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

import static java.util.Collections.disjoint;

/**
 * @author hal.hildebrand
 */
public interface Validator {
    Logger log = LoggerFactory.getLogger(Validator.class);

    static <T> boolean distinct(Collection<T> items) {
        if (items instanceof Set) {
            return true;
        }

        var set = new HashSet<T>();
        for (var i : items) {
            if (!set.add(i)) {
                return false;
            }
        }

        return true;
    }

    default boolean validate(Identifier identifier, JohnHancock signature, InputStream message, KEL kel) {
        KeyState currentState = kel.getKeyState(identifier);
        if (currentState == null) {
            log.debug("Identifier: {} not found in KeyState", identifier);
            return false;
        }
        for (KeyEvent lee = kel.getKeyEvent(currentState.getLastEstablishmentEvent()); lee != null;
        lee = kel.getKeyEvent(lee.getPrevious())) {
            var lastEstablishment = (EstablishmentEvent) lee;
            lastEstablishment.getKeys();

            if (new DefaultVerifier(lastEstablishment.getKeys()).verify(lastEstablishment.getSigningThreshold(),
                                                                        signature, message)) {
                return true;
            }
        }
        log.debug("Unable to traverse establistment event chain for: {}", identifier);
        return false;
    }

    private static String ilkOf(KeyEvent event) {
        return switch (event) {
            case DelegatedInceptionEvent _ -> KeyEvent.DELEGATED_INCEPTION_TYPE;
            case InceptionEvent _ -> KeyEvent.INCEPTION_TYPE;
            case DelegatedRotationEvent _ -> KeyEvent.DELEGATED_ROTATION_TYPE;
            case RotationEvent _ -> KeyEvent.ROTATION_TYPE;
            case InteractionEvent _ -> KeyEvent.INTERACTION_TYPE;
            default -> null;
        };
    }

    default void validateKeyEventData(KeyState state, KeyEvent event, KEL kel) {
        // the coordinates name the type, so an event of one type must not take the place of one of another
        validate(event.getIlk().equals(ilkOf(event)), "an event must be of the type it names (named: %s)",
                 event.getIlk());
        if (event instanceof EstablishmentEvent ee) {
            validateKeyConfiguration(ee);

            validate(ee.getIdentifier().isTransferable() || ee.getNextKeysDigest().isEmpty(),
                     "non-transferable prefix must not have a next key configuration");

            if (event instanceof InceptionEvent icp) {
                validate(icp.getSequenceNumber().equals(ULong.valueOf(0)),
                         "inception events must have a sequence number of 0");
                // no signature covers it, and a log follows it to the events before this one
                validate(EventCoordinates.NONE.equals(icp.getPrevious()), "inception events have no previous event");
                validateIdentifier(icp);
                validateInceptionWitnesses(icp);
            } else if (event instanceof RotationEvent rot) {
                validate(!(state.isDelegated()) || rot instanceof DelegatedRotationEvent,
                         "delegated identifiers must use delegated rotation event type");

                validate(rot.getSequenceNumber().compareTo(ULong.valueOf(0)) > 0,
                         "non-inception event must have a sequence number greater than 0 (s: %s)",
                         rot.getSequenceNumber());

                validate(event.getIdentifier().isTransferable(),
                         "only transferable identifiers can have rotation events");

                KeyEvent lookup;
                lookup = kel.getKeyEvent(state.getLastEstablishmentEvent());
                if (lookup == null) {
                    throw new InvalidKeyEventException("previous establishment event does not exist");
                }
                EstablishmentEvent lastEstablishmentEvent = (EstablishmentEvent) lookup;
                validate(lastEstablishmentEvent.getNextKeysDigest().isPresent(),
                         "previous establishment event must have a next key configuration for rotation");

                var nextKeyConfigurationDigest = lastEstablishmentEvent.getNextKeysDigest().get();
                validate(
                KeyConfigurationDigester.matches(rot.getSigningThreshold(), rot.getKeys(), nextKeyConfigurationDigest),
                "digest of signing threshold and keys must match digest in previous establishment event");

                validateRotationWitnesses(rot, state);
            }

            if (event instanceof DelegatedInceptionEvent dee) {
                validate(dee.getDelegatingPrefix() != null,
                         "delegated establishment event must contain referenced delegating identifier");
                validate(!(dee.getIdentifier() instanceof BasicIdentifier),
                         "a delegated identifier must be derived from the inception statement that names its delegator");
            }
        } else if (event instanceof InteractionEvent ixn) {
            validate(ixn.getSequenceNumber().compareTo(ULong.valueOf(0)) > 0,
                     "non-inception event must have a sequence number greater than 0 (s: %s)", ixn.getSequenceNumber());

            validate(!state.configurationTraits().contains(ConfigurationTrait.ESTABLISHMENT_EVENTS_ONLY),
                     "interaction events only permitted when identifier is not configured for establishment events only");
        }
    }

    private void validate(boolean valid, String message, Object... formatValues) {
        if (!valid) {
            throw new InvalidKeyEventException(String.format(message, formatValues));
        }
    }

    private void validateIdentifier(InceptionEvent event) {
        if (event.getIdentifier() instanceof BasicIdentifier bi) {
            validate(event.getKeys().size() == 1, "basic identifiers can only have a single key");

            validate(bi.getPublicKey().equals(event.getKeys().getFirst()), "basic identifier key must match event key");

        } else if (event.getIdentifier() instanceof SelfAddressingIdentifier sap) {
            // everything has the same digest with it
            validate(sap.getDigest().getAlgorithm() != DigestAlgorithm.NONE,
                     "self-addressing identifiers must have a digest algorithm");
            var digest = sap.getDigest().getAlgorithm().digest(event.getInceptionStatement());

            validate(sap.getDigest().equals(digest),
                     "self-addressing identifier digests must match digest of inception statement");

        } else if (event.getIdentifier() instanceof SelfSigningIdentifier ssp) {
            validate(event.getKeys().size() == 1, "self-signing identifiers can only have a single key");

            var ops = SignatureAlgorithm.lookup(event.getKeys().getFirst());
            new DefaultVerifier(event.getKeys()).verify(event.getSigningThreshold(), ssp.getSignature(),
                                                        event.getInceptionStatement());
            validate(ops.verify(event.getKeys().getFirst(), ssp.getSignature(), event.getInceptionStatement()),
                     "self-signing prefix signature must verify against inception statement");

        } else {
            throw new IllegalArgumentException("Unknown prefix type: " + event.getIdentifier().getClass());
        }
    }

    private void validateInceptionWitnesses(InceptionEvent icp) {
        if (icp.getWitnesses().isEmpty()) {
            validate(icp.getWitnessThreshold() == 0, "witness threshold must be 0 if no witnesses are provided");
        } else {
            validate(distinct(icp.getWitnesses()), "witness set must not have duplicates");

            validate(icp.getWitnessThreshold() > 0,
                     "witness threshold must be greater than 0 if witnesses are provided (given: threshold: %s, witnesses: %s",
                     icp.getWitnessThreshold(), icp.getWitnesses().size());

            validate(icp.getWitnessThreshold() <= icp.getWitnesses().size(),
                     "witness threshold must be less than or equal to the number of witnesses (given: threshold: %s, witnesses: %s",
                     icp.getWitnessThreshold(), icp.getWitnesses().size());
        }
    }

    private void validateKeyConfiguration(EstablishmentEvent ee) {
        validate(!ee.getKeys().isEmpty(), "establishment events must have at least one key");
        validate(distinct(ee.getKeys()), "establishment events must not repeat a key");

        if (ee.getSigningThreshold() instanceof SigningThreshold.Unweighted) {
            validate(((SigningThreshold.Unweighted) ee.getSigningThreshold()).getThreshold() > 0,
                     "unweighted signing threshold must be greater than 0");
            validate(ee.getKeys().size() >= ((SigningThreshold.Unweighted) ee.getSigningThreshold()).getThreshold(),
                     "unweighted signing threshold must be less than or equals to the number of keys");
        } else if (ee.getSigningThreshold() instanceof SigningThreshold.Weighted weightedThreshold) {
            var countOfWeights = SigningThreshold.countWeights(weightedThreshold.getWeights());
            validate(ee.getKeys().size() == countOfWeights,
                     "weighted signing threshold must specify a weight for each key");
            validate(SigningThreshold.satisfiable(weightedThreshold),
                     "weighted signing threshold must have positive weights with denominators of at most "
                     + SigningThreshold.MAX_DENOMINATOR + ", and each group of them must sum to at least 1");
        }
    }

    private void validateRotationWitnesses(RotationEvent rot, KeyState state) {
        validate(distinct(rot.getWitnessesRemovedList()), "removed witnesses must not have duplicates");

        validate(distinct(rot.getWitnessesAddedList()), "added witnesses must not have duplicates");

        validate(state.getWitnesses().containsAll(rot.getWitnessesRemovedList()),
                 "removed witnesses must be present witness list");

        validate(disjoint(rot.getWitnessesAddedList(), rot.getWitnessesRemovedList()),
                 "added and removed witnesses must be mutually exclusive");

        validate(disjoint(rot.getWitnessesAddedList(), state.getWitnesses()),
                 "added witnesses must not already be present in witness list");

        var newWitnesses = new ArrayList<>(state.getWitnesses());
        newWitnesses.removeAll(rot.getWitnessesRemovedList());
        newWitnesses.addAll(rot.getWitnessesAddedList());

        validate(rot.getWitnessThreshold() >= 0, "witness threshold must not be negative");

        if (newWitnesses.isEmpty()) {
            validate(rot.getWitnessThreshold() == 0, "witness threshold must be 0 if no witnesses are specified");
        } else {
            validate(rot.getWitnessThreshold() <= newWitnesses.size(),
                     "witness threshold must be less than or equal to the number of witnesses "
                     + "(threshold: %s, witnesses: %s)", rot.getWitnessThreshold(), newWitnesses.size());
        }
    }
}
