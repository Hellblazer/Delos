/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.gorgoneion.client;

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.gorgoneion.Gorgoneion;
import com.hellblazer.delos.gorgoneion.Parameters;
import com.hellblazer.delos.gorgoneion.client.client.comm.Admissions;
import com.hellblazer.delos.gorgoneion.client.client.comm.AdmissionsClient;
import com.hellblazer.delos.gorgoneion.comm.admissions.AdmissionsServer;
import com.hellblazer.delos.gorgoneion.comm.admissions.AdmissionsService;
import com.hellblazer.delos.gorgoneion.proto.SignedAttestation;
import com.hellblazer.delos.gorgoneion.proto.SignedNonce;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.services.proto.ProtoEventObserver;
import com.hellblazer.delos.test.proto.ByteMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.mockito.Mockito.mock;

/**
 * The Gorgoneion example of docs/API_REFERENCE.md. The text between "// example:x" and "// end:x" is the document's block "x";
 * ApiReferenceSyncTest in the model module fails when the two differ
 */
public class ApiReferenceExamplesTest {

    private static Any attestationFor(SignedNonce nonce) {
        return Any.getDefaultInstance();
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    public void gorgoneion() throws Exception {
        final var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, new SecureRandom());
        final var prefix = UUID.randomUUID().toString();
        var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var builder = DynamicContext.<Member>newBuilder();
        builder.setCardinality(1);
        DynamicContext<Member> context = (DynamicContext<Member>) builder.<Context<Member>>build();
        context.activate(member);
        var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(2));
        router.start();
        var observer = mock(ProtoEventObserver.class);
        var provisioning = Any.pack(ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("ok")).build());
        Predicate<SignedAttestation> attestationVerifier = a -> true;

        var joiner = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var clientRouter = new LocalServer(prefix, joiner).router(ServerConnectionCache.newBuilder().setTarget(2));
        var comms = clientRouter.create(joiner, context.getId(), mock(AdmissionsService.class), ":admissions",
                                        r -> new AdmissionsServer(clientRouter.getClientIdentityProvider(), r, null),
                                        AdmissionsClient.getCreate(null), Admissions.getLocalLoopback(joiner));
        clientRouter.start();
        try {
            var admissions = comms.connect(member);

            // example:gorgoneion
            // Admitting node
            var gorgoneion = Gorgoneion.builder()
                                       .verifier(attestationVerifier)   // checks the platform's attestation
                                       .provisioner((credentials, validations) -> provisioning)
                                       .parameters(Parameters.newBuilder().setKerl(kerl).build())
                                       .member(member)
                                       .context(context)
                                       .observer(observer)
                                       .router(router)
                                       .build();
            // end:gorgoneion

            // example:gorgoneion
            // Joining node. admissions is its Admissions connection to a Gorgoneion member
            var client = new GorgoneionClient(joiner, nonce -> attestationFor(nonce), Clock.systemUTC(), admissions);
            switch (client.apply(Duration.ofSeconds(60))) {
                case BootstrapResult.Success success -> System.out.println("Admitted: " + success.establishment());
                case BootstrapResult.PartialSuccess partial ->
                    client.retryRegistration(partial.credentials(), Duration.ofSeconds(60));
                case BootstrapResult.Failure failure -> System.out.println("Not admitted: " + failure.cause());
            }
            // end:gorgoneion
        } finally {
            clientRouter.close(Duration.ZERO);
            router.close(Duration.ZERO);
        }
    }
}
