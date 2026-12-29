/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.gorgoneion;

import com.google.protobuf.Any;
import com.google.protobuf.UnknownFieldSet;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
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

    /** The applicant refuses a nonce with anything else in it, and one member could keep it out that way */
    @Test
    public void whatAnEndorserAddsIsLeftOut() throws Exception {
        try (var harness = new GorgoneionHarness(4, 10)) {
            var others = new ArrayList<Gorgoneion>();
            var added = new AtomicInteger();
            try {
                for (var member : harness.members.subList(1, 4)) {
                    others.add(new Gorgoneion(_ -> true, (_, _) -> Any.getDefaultInstance(), harness.parameters,
                                              addingTo(member, added), harness.context, harness.observer,
                                              harness.router(member), null));
                }
                var client = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
                var nonce = harness.admissionsFor(client).apply(client.kerl(), TIMEOUT);
                assertTrue(added.get() > 0, "setup: nothing was added");
                assertTrue(nonce.getSignaturesCount() >= harness.context.quorum());
                for (var signature : nonce.getSignaturesList()) {
                    assertEquals(0, signature.getUnknownFields().asMap().size());
                    assertEquals(0, signature.getSignature().getUnknownFields().asMap().size());
                }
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

    /** The member, with a field that nobody knows in each of its signatures */
    private static ControlledIdentifierMember addingTo(ControlledIdentifierMember member, AtomicInteger added) {
        var unknown = UnknownFieldSet.newBuilder()
                                     .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
                                     .build();
        return new ControlledIdentifierMember(member.getIdentifier()) {
            @Override
            public JohnHancock sign(InputStream message) {
                var signature = Mockito.spy(super.sign(message));
                Mockito.doAnswer(called -> {
                    added.incrementAndGet();
                    return ((Sig) called.callRealMethod()).toBuilder().setUnknownFields(unknown).build();
                }).when(signature).toSig();
                return signature;
            }
        };
    }

    /** The member, with the keys of another */
    private static ControlledIdentifierMember signingAs(ControlledIdentifierMember other,
                                                        ControlledIdentifierMember member) {
        var identifier = Mockito.spy(member.getIdentifier());
        Mockito.doAnswer(_ -> other.getIdentifier().getSigner()).when(identifier).getSigner();
        return new ControlledIdentifierMember(identifier);
    }
}
