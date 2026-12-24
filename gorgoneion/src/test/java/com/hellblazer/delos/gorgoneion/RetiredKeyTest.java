/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.gorgoneion;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.gorgoneion.comm.endorsement.Endorsement;
import com.hellblazer.delos.gorgoneion.comm.endorsement.EndorsementClient;
import com.hellblazer.delos.gorgoneion.comm.endorsement.EndorsementServer;
import com.hellblazer.delos.gorgoneion.comm.endorsement.EndorsementService;
import com.hellblazer.delos.gorgoneion.proto.MemberSignature;
import com.hellblazer.delos.gorgoneion.proto.Notarization;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.proto.Validation_;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;

/**
 * Signatures made with keys that have since been rotated out are not accepted
 */
public class RetiredKeyTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @Test
    public void notarizationRequiresCurrentValidatorKeys() throws Exception {
        try (var harness = new GorgoneionHarness(4, 1)) {
            var client = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
            var clientKerl = client.kerl();

            // Each validator signs, then rotates; the validation names the event at which those keys held
            var validations = Validations.newBuilder();
            for (var validator : harness.members) {
                var coordinates = validator.getIdentifier().getCoordinates();
                var retired = validator.getIdentifier().getSigner();
                validator.getIdentifier().rotate();
                validations.addValidations(validation(coordinates, retired, clientKerl));
            }
            var stale = Notarization.newBuilder().setKerl(clientKerl).setValidations(validations).build();
            var link = endorsementLink(harness);

            assertThrows(StatusRuntimeException.class, () -> link.enroll(stale, TIMEOUT));
            Mockito.verify(harness.observer, never()).publish(Mockito.any(), Mockito.anyList());

            var current = Validations.newBuilder();
            for (var validator : harness.members) {
                current.addValidations(validation(validator.getIdentifier().getCoordinates(),
                                                  validator.getIdentifier().getSigner(), clientKerl));
            }
            link.enroll(Notarization.newBuilder().setKerl(clientKerl).setValidations(current).build(), TIMEOUT);
            Mockito.verify(harness.observer).publish(Mockito.any(), Mockito.anyList());
        }
    }

    @Test
    public void nonceEndorsementRequiresCurrentMemberKeys() throws Exception {
        try (var harness = new GorgoneionHarness(4, 2)) {
            var member = harness.members.get(1);
            var validator = new CredentialValidator(harness.context, harness.parameters,
                                                    harness.members.getFirst().getId());
            var data = ByteString.copyFromUtf8("a nonce");
            var retired = member.getIdentifier().getSigner();
            member.getIdentifier().rotate();

            var stale = retired.sign(data);
            assertEquals(0, validator.countValidSignatures(List.of(signature(member, stale.toSig())),
                                                           Set.of(member.getId()), data));
            assertFalse(validator.verifySignature(member.getId(), stale, data));

            var current = member.sign(data);
            assertEquals(1, validator.countValidSignatures(List.of(signature(member, current.toSig())),
                                                           Set.of(member.getId()), data));
            assertTrue(validator.verifySignature(member.getId(), current, data));
        }
    }

    @Test
    public void applicationWithASupersededKerlIsRefused() throws Exception {
        try (var harness = new GorgoneionHarness(1, 3)) {
            var client = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
            var superseded = client.kerl();
            var admissions = harness.admissionsFor(client);
            assertNotNull(admissions.apply(superseded, TIMEOUT));

            client.getIdentifier().rotate();

            assertThrows(StatusRuntimeException.class, () -> admissions.apply(superseded, TIMEOUT));
            assertNotNull(admissions.apply(client.kerl(), TIMEOUT));
        }
    }

    @Test
    public void attestationSignedWithRetiredKeysIsRefused() throws Exception {
        try (var harness = new GorgoneionHarness(1, 4)) {
            var client = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
            var superseded = client.kerl();
            var retired = client.getIdentifier().getSigner();
            var admissions = harness.admissionsFor(client);
            var nonce = admissions.apply(superseded, TIMEOUT);

            client.getIdentifier().rotate();

            var stale = GorgoneionHarness.credentials(nonce, superseded, retired);
            assertThrows(StatusRuntimeException.class, () -> admissions.register(stale, TIMEOUT));

            var current = GorgoneionHarness.credentials(nonce, client.kerl(), client.getIdentifier().getSigner());
            assertNotNull(admissions.register(current, TIMEOUT));
        }
    }

    private Endorsement endorsementLink(GorgoneionHarness harness) {
        var caller = harness.members.get(1);
        var router = harness.router(caller);
        EndorsementService unused = mock(EndorsementService.class);
        var communications = router.create(caller, harness.context.getId(), unused, ":endorsement",
                                           r -> new EndorsementServer(router.getClientIdentityProvider(), r, null),
                                           EndorsementClient.getCreate(null),
                                           Endorsement.getLocalLoopback(caller, unused));
        return communications.connect(harness.members.getFirst());
    }

    private MemberSignature signature(ControlledIdentifierMember member, Sig sig) {
        return MemberSignature.newBuilder().setId(member.getId().toDigeste()).setSignature(sig).build();
    }

    private Validation_ validation(EventCoordinates coordinates, Signer signer, KERL_ kerl) {
        var latest = ProtobufEventFactory.from(kerl.getEvents(kerl.getEventsCount() - 1)).event();
        return Validation_.newBuilder()
                          .setValidator(coordinates.toEventCoords())
                          .setSignature(signer.sign(latest.toKeyEvent_().toByteString()).toSig())
                          .build();
    }
}
