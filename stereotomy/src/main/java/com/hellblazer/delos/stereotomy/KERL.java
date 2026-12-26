/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.Attachment;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.KeyStateWithEndorsementsAndValidations;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachments;
import com.hellblazer.delos.stereotomy.identifier.Identifier;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The Key Event Receipt Log
 *
 * @author hal.hildebrand
 */
public interface KERL extends KEL {

    default KeyStateWithEndorsementsAndValidations getKeyStateWithEndorsementsAndValidations(
    EventCoordinates coordinates) {
        var ks = getKeyStateWithAttachments(coordinates);
        if (ks == null) {
            return null;
        }
        return KeyStateWithEndorsementsAndValidations.create(ks.state(), ks.attachments().endorsements(),
                                                             getValidations(coordinates));
    }

    Map<EventCoordinates, JohnHancock> getValidations(EventCoordinates coordinates);

    default List<EventWithAttachments> kerl(Identifier identifier) {
        // TODO use a real DB query instead of this really expensive iterative lookup
        var ks = getKeyState(identifier);
        if (ks == null) {
            return Collections.emptyList();
        }
        var ke = getKeyEvent(ks.getCoordinates());
        return kerl(ke);
    }

    private List<EventWithAttachments> kerl(KeyEvent event) {
        var result = new ArrayList<EventWithAttachments>();
        for (var e = event; e != null; ) {
            result.add(new EventWithAttachments(e, getAttachment(e.getCoordinates())));
            var previous = e.getPrevious() == null ? null : getKeyEvent(e.getPrevious());
            if (previous != null && previous.getSequenceNumber().compareTo(e.getSequenceNumber()) >= 0) {
                throw new IllegalStateException(
                "%s cannot follow: %s".formatted(e.getCoordinates(), previous.getCoordinates()));
            }
            e = previous;
        }
        Collections.reverse(result);
        return result;
    }

    interface AppendKERL extends KERL, AppendKEL {
        Void append(List<AttachmentEvent> events);

        Void appendValidations(EventCoordinates coordinates, Map<EventCoordinates, JohnHancock> validations);

    }

    record EventWithAttachments(KeyEvent event, Attachment attachments) {

        public KeyEventWithAttachments toKeyEvente() {
            var builder = KeyEventWithAttachments.newBuilder();
            event.setEventOf(builder);
            if (attachments != null) {
                builder.setAttachment(attachments.toAttachemente());
            }
            return builder.build();
        }
    }
}
