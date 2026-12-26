/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.Attachment;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.proto.KeyStateWithAttachments_;
import com.hellblazer.delos.stereotomy.event.protobuf.KeyStateImpl;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import org.joou.ULong;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The Key Event Log
 *
 * @author hal.hildebrand
 */
public interface KEL {

    /**
     * Answer the Attachment for the coordinates
     */
    Attachment getAttachment(EventCoordinates coordinates);

    /**
     * The digest algorithm used
     */
    DigestAlgorithm getDigestAlgorithm();

    /**
     * Answer the KeyEvent of the coordinates
     */
    KeyEvent getKeyEvent(EventCoordinates coordinates);

    /**
     * Answer the KeyState of the coordinates
     */
    KeyState getKeyState(EventCoordinates coordinates);

    /**
     * Answer the current KeyState of an identifier
     */
    KeyState getKeyState(Identifier identifier);

    KeyState getKeyState(Identifier identifier, ULong sequenceNumber);

    /**
     * Answer the combined KeyState and Attachment for this state
     *
     * @param coordinates
     * @return the KeyStateWithAttachments for these coordinates, or null if there is no such state
     */
    default KeyStateWithAttachments getKeyStateWithAttachments(EventCoordinates coordinates) {
        var state = getKeyState(coordinates);
        if (state == null) {
            return null;
        }
        var attachments = getAttachment(coordinates);
        return new KeyStateWithAttachments(state, attachments == null ? Attachment.EMPTY : attachments);
    }

    /**
     * Answer the Verifier using key state at the supplied key coordinates
     *
     * @return the Verifier, or null if there is no such key
     */
    default Verifier.DefaultVerifier getVerifier(KeyCoordinates coordinates) {
        var state = getKeyState(coordinates.getEstablishmentEvent());
        if (state == null || coordinates.getKeyIndex() < 0 || coordinates.getKeyIndex() >= state.getKeys().size()) {
            return null;
        }
        return new Verifier.DefaultVerifier(state.getKeys().get(coordinates.getKeyIndex()));
    }

    interface AppendKEL extends KEL {
        /**
         * Append the event. The event will be validated before inserted.
         */
        KeyState append(KeyEvent event);

        /**
         * Append the list of events. The events will be validated before inserted.
         */
        default List<KeyState> append(KeyEvent... event) {
            return append(Arrays.asList(event), Collections.emptyList());
        }

        /**
         * Append the list of events and attachments. The events will be validated before inserted.
         * <p>
         * Interactions that conflict with those of this log are refused, but for one case: if they follow the last
         * establishment event that this log has, and a rotation follows them, they come with it in the place of the
         * others.
         */
        List<KeyState> append(List<KeyEvent> events, List<AttachmentEvent> attachments);
    }

    record KeyStateWithAttachments(KeyState state, Attachment attachments) {
        public static KeyStateWithAttachments from(KeyStateWithAttachments_ ksa) {
            return new KeyStateWithAttachments(new KeyStateImpl(ksa.getState()), Attachment.of(ksa.getAttachment()));
        }

        public KeyStateWithAttachments_ toEvente() {
            final var builder = KeyStateWithAttachments_.newBuilder().setState(state.toKeyState_());
            if (attachments != null) {
                builder.setAttachment(attachments.toAttachemente());
            }
            return builder.build();
        }
    }
}
