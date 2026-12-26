/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.gorgoneion;

import com.google.protobuf.Any;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.ArrayList;
import java.util.function.UnaryOperator;

import static com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory.digestOf;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * What the members say of an applicant counts only if their signatures verify
 */
public class FaultyEndorserTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    /** The members are asked in any order, so the faulty one is among the first for some of the clients */
    @Test
    public void signaturesThatDoNotVerifyDoNotStopAnEnrolment() throws Exception {
        try (var harness = new GorgoneionHarness(4, 7)) {
            var others = new ArrayList<Gorgoneion>();
            try {
                for (var member : harness.members.subList(1, 4)) {
                    var faulty = member == harness.members.getLast();
                    others.add(new Gorgoneion(_ -> true, (_, _) -> Any.getDefaultInstance(), harness.parameters,
                                              faulty ? signingAs(harness.members.get(1), member) : member,
                                              harness.context, harness.observer, harness.router(member), null));
                }
                var enrolled = 0;
                for (int i = 0; i < 40 && enrolled < 10; i++) {
                    var client = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
                    var asked = harness.context.bftSubset(digestOf(client.getIdentifier().getIdentifier().toIdent(),
                                                                   harness.parameters.digestAlgorithm()));
                    if (asked.size() < 4) {
                        continue; // needs every one of them
                    }
                    var admissions = harness.admissionsFor(client);
                    var nonce = admissions.apply(client.kerl(), TIMEOUT);
                    var establishment = admissions.register(
                    GorgoneionHarness.credentials(nonce, client.kerl(), client), TIMEOUT);
                    assertEquals(harness.context.quorum(), establishment.getValidations().getValidationsCount());
                    enrolled++;
                }
                assertEquals(10, enrolled, "setup: too few clients that have a member to spare");
            } finally {
                others.forEach(Gorgoneion::close);
            }
        }
    }

    @Test
    public void aMemberAloneEnrolsTheApplicant() throws Exception {
        try (var harness = new GorgoneionHarness(1, 8)) {
            var client = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
            var admissions = harness.admissionsFor(client);
            var nonce = admissions.apply(client.kerl(), TIMEOUT);
            assertNotNull(admissions.register(GorgoneionHarness.credentials(nonce, client.kerl(), client), TIMEOUT));
            verify(harness.observer).publish(any(), anyList());
        }
    }

    @Test
    public void aMemberAloneVerifiesTheAttestation() throws Exception {
        try (var harness = new GorgoneionHarness(1, 9, UnaryOperator.identity(), _ -> false)) {
            var client = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
            var admissions = harness.admissionsFor(client);
            var nonce = admissions.apply(client.kerl(), TIMEOUT);
            var refused = assertThrows(StatusRuntimeException.class, () -> admissions.register(
            GorgoneionHarness.credentials(nonce, client.kerl(), client), TIMEOUT));
            assertEquals(Status.Code.UNAUTHENTICATED, refused.getStatus().getCode());
            verify(harness.observer, never()).publish(any(), anyList());
        }
    }

    /** The member, with the keys of another */
    private static ControlledIdentifierMember signingAs(ControlledIdentifierMember other,
                                                        ControlledIdentifierMember member) {
        var identifier = Mockito.spy(member.getIdentifier());
        Mockito.doAnswer(_ -> other.getIdentifier().getSigner()).when(identifier).getSigner();
        return new ControlledIdentifierMember(identifier);
    }
}
