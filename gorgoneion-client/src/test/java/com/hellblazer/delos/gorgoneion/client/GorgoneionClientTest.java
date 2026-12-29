/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.gorgoneion.client;

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.gorgoneion.Gorgoneion;
import com.hellblazer.delos.gorgoneion.Parameters;
import com.hellblazer.delos.gorgoneion.client.client.comm.Admissions;
import com.hellblazer.delos.gorgoneion.client.client.comm.AdmissionsClient;
import com.hellblazer.delos.gorgoneion.comm.admissions.AdmissionsServer;
import com.hellblazer.delos.gorgoneion.comm.admissions.AdmissionsService;
import com.hellblazer.delos.gorgoneion.proto.MemberSignature;
import com.hellblazer.delos.gorgoneion.proto.Nonce;
import com.hellblazer.delos.gorgoneion.proto.SignedNonce;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.services.proto.ProtoEventObserver;
import com.hellblazer.delos.test.proto.ByteMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * @author hal.hildebrand
 */
public class GorgoneionClientTest {

    private Router gorgonRouter;
    private Router clientRouter;

    @Test
    public void clientSmoke() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        final var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        final var prefix = UUID.randomUUID().toString();
        var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var b = DynamicContext.newBuilder();
        final var testMessage = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("hello world")).build();
        b.setCardinality(1);
        var context = b.build();
        context.activate(member);

        // Gorgoneion service comms
        gorgonRouter = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(2));
        gorgonRouter.start();

        // The kerl observer to publish admitted client KERLs to
        var observer = mock(ProtoEventObserver.class);
        final var parameters = Parameters.newBuilder().setKerl(kerl).build();
        @SuppressWarnings("unused")
        var gorgon = new Gorgoneion(t -> true, (c, v) -> Any.pack(testMessage), parameters, member, context,
                                    observer, gorgonRouter, null);

        // The registering client
        var client = new ControlledIdentifierMember(stereotomy.newIdentifier());

        // Registering client comms
        clientRouter = new LocalServer(prefix, client).router(ServerConnectionCache.newBuilder().setTarget(2));
        var admissions = mock(AdmissionsService.class);
        var clientComminications = clientRouter.create(client, context.getId(), admissions, ":admissions",
                                                       r -> new AdmissionsServer(
                                                       clientRouter.getClientIdentityProvider(), r, null),
                                                       AdmissionsClient.getCreate(null),
                                                       Admissions.getLocalLoopback(client));
        clientRouter.start();

        // Admin client link
        var admin = clientComminications.connect(member);

        assertNotNull(admin);
        Function<SignedNonce, Any> attested = _ -> Any.getDefaultInstance();

        var gorgoneionClient = new GorgoneionClient(client, attested, parameters.clock(), admin);

        var result = gorgoneionClient.apply(Duration.ofSeconds(60));

        gorgonRouter.close(Duration.ofSeconds(0));
        clientRouter.close(Duration.ofSeconds(0));

        assertInstanceOf(BootstrapResult.Success.class, result);
        var success = (BootstrapResult.Success) result;
        assertNotNull(success.establishment());
        assertNotEquals(Validations.getDefaultInstance(), success.establishment());
        assertEquals(1, success.establishment().getValidations().getValidationsCount());
        assertEquals(testMessage.getContents(),
                     success.establishment().getProvisioning().unpack(ByteMessage.class).getContents());

        // Verify client KERL published

        // Because this is a minimal test, the notarization is not published
        //        verify(observer, times(3)).publish(client.kerl().get(), Collections.singletonList(invitation));
    }

    @AfterEach
    public void closeRouters() {
        if (gorgonRouter != null) {
            gorgonRouter.close(Duration.ofSeconds(0));
        }
        if (clientRouter != null) {
            clientRouter.close(Duration.ofSeconds(0));
        }
    }

    @Test
    public void testNullApplyReturnsFailure() {
        var entropy = new SecureRandom();
        entropy.setSeed(new byte[] { 7, 7, 7 });
        final var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        var client = new ControlledIdentifierMember(stereotomy.newIdentifier());

        // Mock Admissions to return null from apply()
        var admissions = mock(Admissions.class);
        Mockito.when(admissions.apply(Mockito.any(), Mockito.any())).thenReturn(null);

        Function<SignedNonce, Any> attester = _ -> Any.getDefaultInstance();
        final var parameters = Parameters.newBuilder().setKerl(kerl).build();

        var gorgoneionClient = new GorgoneionClient(client, attester, parameters.clock(), admissions);

        // Should return Failure with IllegalStateException
        var result = gorgoneionClient.apply(Duration.ofSeconds(1));

        assertInstanceOf(BootstrapResult.Failure.class, result);
        var failure = (BootstrapResult.Failure) result;
        assertInstanceOf(IllegalStateException.class, failure.cause());
        assertTrue(failure.cause().getMessage().contains("apply"),
                   "Exception message should mention apply operation");
        assertTrue(failure.cause().getMessage().contains("null") || failure.cause().getMessage().contains("nonce"),
                   "Exception message should mention null or nonce");
    }

    @Test
    public void testCredentialsFailureReturnsFailure() {
        var entropy = new SecureRandom();
        entropy.setSeed(new byte[] { 8, 8, 8 });
        final var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        var client = new ControlledIdentifierMember(stereotomy.newIdentifier());

        // Mock Admissions to return a nonce for this client
        var admissions = mock(Admissions.class);
        var mockNonce = nonceFor(client);
        Mockito.when(admissions.apply(Mockito.any(), Mockito.any())).thenReturn(mockNonce);

        // Mock attester to throw exception (simulates credentials() failure)
        var attesterException = new RuntimeException("Attester unavailable");
        Function<SignedNonce, Any> attester = _ -> {
            throw attesterException;
        };
        final var parameters = Parameters.newBuilder().setKerl(kerl).build();

        var gorgoneionClient = new GorgoneionClient(client, attester, parameters.clock(), admissions);

        // Should return Failure when credentials() throws
        var result = gorgoneionClient.apply(Duration.ofSeconds(1));

        assertInstanceOf(BootstrapResult.Failure.class, result);
        var failure = (BootstrapResult.Failure) result;
        assertEquals(attesterException, failure.cause(),
                     "Failure should contain the original attester exception");
    }

    /** What is signed for a nonce has to be of no use for anything else */
    @Test
    public void onlyANonceForThisMemberIsSigned() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 9, 9, 9 });
        final var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        var client = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var other = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var clock = Parameters.newBuilder().setKerl(kerl).build().clock();
        var some = DigestAlgorithm.DEFAULT.digest("some").toDigeste();

        var header = Header.newBuilder()
                           .setHeight(7)
                           .setLastCheckpoint(1)
                           .setLastReconfig(2)
                           .setLastCheckpointHash(some)
                           .setLastReconfigHash(some)
                           .setPrevious(some)
                           .setBodyHash(some)
                           .build();
        var block = SignedNonce.parseFrom(header.toByteString());
        assertEquals(header.toByteString(), block.toByteString(), "whoever signs one signs the other");

        var own = nonceFor(client);
        var unknown = UnknownFieldSet.newBuilder()
                                     .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
                                     .build();
        var refused = List.of(block, SignedNonce.getDefaultInstance(), nonceFor(other),
                              own.toBuilder().setUnknownFields(unknown).build(),
                              own.toBuilder()
                                 .setNonce(own.getNonce().toBuilder().setUnknownFields(unknown))
                                 .build(),
                              own.toBuilder()
                                 .addSignatures(MemberSignature.newBuilder().setUnknownFields(unknown))
                                 .build());
        for (var nonce : refused) {
            var admissions = mock(Admissions.class);
            Mockito.when(admissions.apply(Mockito.any(), Mockito.any())).thenReturn(nonce);
            var attested = new AtomicInteger();
            var result = new GorgoneionClient(client, _ -> {
                attested.incrementAndGet();
                return Any.getDefaultInstance();
            }, clock, admissions).apply(Duration.ofSeconds(1));
            assertInstanceOf(BootstrapResult.Failure.class, result, () -> "signed: " + nonce);
            assertEquals(0, attested.get(), () -> "attested: " + nonce);
            Mockito.verify(admissions, Mockito.never()).register(Mockito.any(), Mockito.any());
        }
    }

    static SignedNonce nonceFor(ControlledIdentifierMember member) {
        var some = DigestAlgorithm.DEFAULT.digest("some").toDigeste();
        return SignedNonce.newBuilder()
                          .setNonce(Nonce.newBuilder()
                                         .setMember(member.getIdentifier().getIdentifier().toIdent())
                                         .setIssuer(some)
                                         .setNoise(some))
                          .build();
    }

    @Test
    public void multiSmoke() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        final var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        final var prefix = UUID.randomUUID().toString();
        final var members = IntStream.range(0, 10)
                                     .mapToObj(i -> new ControlledIdentifierMember(stereotomy.newIdentifier()))
                                     .toList();

        var countdown = new CountDownLatch(3);
        // The kerl observer to publish admitted client KERLs to
        var observer = mock(ProtoEventObserver.class);
        doAnswer((Answer<Void>) invocation -> {
            countdown.countDown();
            return null;
        }).when(observer).publish(Mockito.any(), Mockito.anyList());

        var b = DynamicContext.newBuilder();
        b.setCardinality(members.size());
        var context = b.build();
        for (ControlledIdentifierMember member : members) {
            context.activate(member);
        }
        final var testMessage = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("hello world")).build();
        final var parameters = Parameters.newBuilder().setKerl(kerl).build();
        final var gorgoneions = members.stream()
                                       .map(m -> {
                                           final var router = new LocalServer(prefix, m).router(
                                           ServerConnectionCache.newBuilder().setTarget(2));
                                           router.start();
                                           return router;
                                       })
                                       .map(r -> new Gorgoneion(t -> true,
                                                                (c, v) -> Any.pack(testMessage), parameters,
                                                                (ControlledIdentifierMember) r.getFrom(), context,
                                                                observer, r, null))
                                       .toList();

        // The registering client
        var client = new ControlledIdentifierMember(stereotomy.newIdentifier());

        // Registering client comms
        var clientRouter = new LocalServer(prefix, client).router(ServerConnectionCache.newBuilder().setTarget(2));
        AdmissionsService admissions = mock(AdmissionsService.class);
        var clientComminications = clientRouter.create(client, context.getId(), admissions, ":admissions",
                                                       r -> new AdmissionsServer(
                                                       clientRouter.getClientIdentityProvider(), r, null),
                                                       AdmissionsClient.getCreate(null),
                                                       Admissions.getLocalLoopback(client));
        clientRouter.start();

        // Admin client link
        var admin = clientComminications.connect(members.getFirst());

        assertNotNull(admin);
        Function<SignedNonce, Any> attester = sn -> Any.getDefaultInstance();

        var gorgoneionClient = new GorgoneionClient(client, attester, parameters.clock(), admin);
        var result = gorgoneionClient.apply(Duration.ofSeconds(2_000));
        assertInstanceOf(BootstrapResult.Success.class, result);
        var success = (BootstrapResult.Success) result;
        assertNotNull(success.establishment());
        assertNotEquals(Validations.getDefaultInstance(), success.establishment());
        assertTrue(success.establishment().getValidations().getValidationsCount() >= context.majority());
        assertEquals(testMessage.getContents(),
                     success.establishment().getProvisioning().unpack(ByteMessage.class).getContents());
        assertTrue(countdown.await(1, TimeUnit.SECONDS));
    }
}
