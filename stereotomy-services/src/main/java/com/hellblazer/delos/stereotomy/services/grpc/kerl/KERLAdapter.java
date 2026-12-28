/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy.services.grpc.kerl;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.Attachment;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.proto.*;
import com.hellblazer.delos.stereotomy.event.protobuf.KeyStateImpl;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLService;
import org.joou.ULong;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * @author hal.hildebrand
 */
public class KERLAdapter implements KERL.AppendKERL {

    private final DigestAlgorithm  algorithm;
    private final ProtoKERLService kerl;

    public KERLAdapter(ProtoKERLService kerl, DigestAlgorithm algorithm) {
        this.kerl = kerl;
        this.algorithm = algorithm;
    }

    /**
     * @return the key state, or null if the service answered that it has none
     */
    private static KeyState stateOf(KeyState_ state) {
        return state == null || state.equals(KeyState_.getDefaultInstance()) ? null : new KeyStateImpl(state);
    }

    @Override
    public KeyState append(KeyEvent event) {
        List<KeyState_> appended = kerl.append(Collections.singletonList(event.toKeyEvent_()));
        if (appended == null || appended.isEmpty()) {
            return null;
        }
        return stateOf(appended.getFirst());
    }

    @Override
    public Void append(List<AttachmentEvent> events) {
        kerl.appendAttachments(events.stream().map(e -> e.toEvent_()).toList());
        return null;
    }

    /**
     * @return the state after each event, where null stands for one that was not appended
     */
    @Override
    public List<KeyState> append(List<KeyEvent> events, List<AttachmentEvent> attachments) {
        var l = kerl.append(events.stream().map(d -> d.toKeyEvent_()).toList(),
                            attachments.stream().map(ae -> ae.toEvent_()).toList());
        return l == null ? Collections.emptyList()
                         : l.stream().map(KERLAdapter::stateOf).toList();
    }

    @Override
    public Void appendValidations(EventCoordinates coordinates, Map<EventCoordinates, JohnHancock> validations) {
        kerl.appendValidations(Validations.newBuilder()
                                          .setCoordinates(coordinates.toEventCoords())
                                          .addAllValidations(validations.entrySet()
                                                                        .stream()
                                                                        .map(e -> Validation_.newBuilder()
                                                                                             .setValidator(
                                                                                             e.getKey().toEventCoords())
                                                                                             .setSignature(
                                                                                             e.getValue().toSig())
                                                                                             .build())
                                                                        .toList())
                                          .build());
        return null;
    }

    @Override
    public Attachment getAttachment(EventCoordinates coordinates) {
        com.hellblazer.delos.stereotomy.event.proto.Attachment attachment = kerl.getAttachment(
        coordinates.toEventCoords());
        // a client gives null for an empty answer
        return Attachment.of(attachment == null ? com.hellblazer.delos.stereotomy.event.proto.Attachment.getDefaultInstance()
                                                : attachment);
    }

    @Override
    public DigestAlgorithm getDigestAlgorithm() {
        return algorithm;
    }

    @Override
    public KeyEvent getKeyEvent(EventCoordinates coordinates) {
        KeyEvent_ event = kerl.getKeyEvent(coordinates.toEventCoords());
        return event == null ? null : ProtobufEventFactory.from(event);
    }

    @Override
    public KeyState getKeyState(EventCoordinates coordinates) {
        return stateOf(kerl.getKeyState(coordinates.toEventCoords()));
    }

    @Override
    public KeyState getKeyState(Identifier identifier) {
        return stateOf(kerl.getKeyState(identifier.toIdent()));
    }

    @Override
    public KeyState getKeyState(Identifier identifier, ULong sequenceNumber) {
        return stateOf(kerl.getKeyState(identifier.toIdent(), sequenceNumber));
    }

    @Override
    public KeyStateWithAttachments getKeyStateWithAttachments(EventCoordinates coordinates) {
        KeyStateWithAttachments_ ksa = kerl.getKeyStateWithAttachments(coordinates.toEventCoords());
        return ksa == null || stateOf(ksa.getState()) == null ? null : KeyStateWithAttachments.from(ksa);
    }

    @Override
    public Map<EventCoordinates, JohnHancock> getValidations(EventCoordinates coordinates) {
        Validations v = kerl.getValidations(coordinates.toEventCoords());
        if (v == null) {
            return Collections.emptyMap();
        }
        return v.getValidationsList()
                .stream()
                .collect(Collectors.toMap(val -> EventCoordinates.from(val.getValidator()),
                                          val -> JohnHancock.from(val.getSignature())));
    }

    @Override
    public List<EventWithAttachments> kerl(Identifier identifier) {
        var k = kerl.getKERL(identifier.toIdent());
        return k == null ? Collections.emptyList()
                         : k.getEventsList().stream().map(kwa -> ProtobufEventFactory.from(kwa)).toList();
    }
}
