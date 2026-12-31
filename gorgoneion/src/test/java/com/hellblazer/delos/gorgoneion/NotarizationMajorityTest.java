/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.gorgoneion;

import com.google.protobuf.Any;
import com.google.protobuf.Timestamp;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.gorgoneion.comm.endorsement.*;
import com.hellblazer.delos.gorgoneion.proto.Credentials;
import com.hellblazer.delos.gorgoneion.proto.MemberSignature;
import com.hellblazer.delos.gorgoneion.proto.Nonce;
import com.hellblazer.delos.gorgoneion.proto.Notarization;
import com.hellblazer.delos.gorgoneion.proto.SignedNonce;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.Unanswered;
import com.hellblazer.delos.stereotomy.event.InceptionEvent;
import com.hellblazer.delos.stereotomy.event.proto.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.proto.KeyEvent_;
import com.hellblazer.delos.stereotomy.event.proto.Validation_;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.services.proto.ProtoEventObserver;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * A notarization is accepted only when a majority of distinct members validated it
 *
 * @author hal.hildebrand
 */
public class NotarizationMajorityTest {
    private static final int CARDINALITY = 5;

    private final List<ControlledIdentifierMember> members   = new ArrayList<>();
    private final List<ControlledIdentifierMember> strangers = new ArrayList<>();
    private final AtomicInteger                    published = new AtomicInteger();
    private final Set<Identifier>                  unread    = ConcurrentHashMap.newKeySet();
    private       ControlledIdentifierMember       client;
    private       Endorsement                      endorsement;
    private       Gorgoneion                       gorgoneion;
    private       int                              majority;
    private       Router                           memberRouter;
    private       Router                           serverRouter;

    @AfterEach
    public void after() {
        gorgoneion.close();
        memberRouter.close(Duration.ofSeconds(1));
        serverRouter.close(Duration.ofSeconds(1));
    }

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        DynamicContext<Member> context = DynamicContext.newBuilder().setCardinality(CARDINALITY).build();
        for (int i = 0; i < CARDINALITY; i++) {
            members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
            context.activate(members.getLast());
            strangers.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
        }
        majority = context.majority();
        assertTrue(majority > 1, "a majority of one proves nothing");
        client = new ControlledIdentifierMember(stereotomy.newIdentifier());

        var prefix = UUID.randomUUID().toString();
        var server = members.getFirst();
        var asking = members.get(1); // only members are answered
        serverRouter = new LocalServer(prefix, server).router(ServerConnectionCache.newBuilder());
        memberRouter = new LocalServer(prefix, asking).router(ServerConnectionCache.newBuilder());
        var observer = new ProtoEventObserver() {
            @Override
            public void publish(KERL_ kerl, List<Validations> validations) {
                published.incrementAndGet();
            }

            @Override
            public void publishAttachments(List<AttachmentEvent> attachments) {
            }

            @Override
            public void publishEvents(List<KeyEvent_> events, List<Validations> validations) {
            }
        };
        gorgoneion = new Gorgoneion(t -> true, (c, v) -> Any.getDefaultInstance(),
                                    Parameters.newBuilder().setKerl(readable(kerl)).build(), server, context, observer,
                                    serverRouter, null);
        EndorsementService none = null;
        var comms = memberRouter.create(asking, context.getId(), none, ":endorsement",
                                        r -> new EndorsementServer(memberRouter.getClientIdentityProvider(), r, null),
                                        EndorsementClient.getCreate(null),
                                        Endorsement.getLocalLoopback(asking, none));
        serverRouter.start();
        memberRouter.start();
        endorsement = comms.connect(server);
    }

    @Test
    public void majorityOfMembersIsAccepted() {
        enroll(members.subList(0, majority));
        assertEquals(1, published.get());
    }

    /** That is no refusal: the member that asks can try again */
    @Test
    public void aLogThatCannotBeReadIsNoRefusal() {
        var validators = members.subList(0, majority);
        unread.add(members.getFirst().getIdentifier().getIdentifier());
        var failure = assertThrows(StatusRuntimeException.class, () -> enroll(validators));
        assertEquals(Status.Code.UNAVAILABLE, failure.getStatus().getCode());
        assertEquals(0, published.get());

        // it could not complete the majority, however often it is there
        failure = assertThrows(StatusRuntimeException.class,
                               () -> enroll(Collections.nCopies(majority, members.getFirst())));
        assertEquals(Status.Code.UNAUTHENTICATED, failure.getStatus().getCode());

        enroll(members.subList(1, majority + 1)); // the others are enough
        assertEquals(1, published.get());
        unread.clear();
        enroll(validators);
        assertEquals(2, published.get());
    }

    @Test
    public void repeatedValidatorCountsOnce() {
        refused(Collections.nCopies(majority, members.getLast()));
    }

    @Test
    public void strangersDoNotCount() {
        refused(strangers.subList(0, majority));
    }

    /** The member that asks for it may lie, and anyone can have the key log of another */
    @Test
    public void aMemberVouchesOnlyForOneThatHasAsked() {
        var nonce = nonce(client, members);
        var timeout = Duration.ofSeconds(10);
        var signer = client.getIdentifier().getSigner();
        var other = strangers.getFirst();
        var asked = GorgoneionHarness.credentials(nonce, client.kerl(), signer);
        for (int i = 0; i < 2; i++) { // it can be asked again
            assertTrue(endorsement.validate(asked, timeout).hasSignature());
        }

        for (var forged : List.of(Credentials.newBuilder().setAttestation(asked.getAttestation()).build(),
                                  GorgoneionHarness.credentials(nonce, client.kerl(), other.getIdentifier().getSigner()),
                                  GorgoneionHarness.credentials(nonce(client, members.subList(0, majority - 1)),
                                                                client.kerl(), signer),
                                  GorgoneionHarness.credentials(nonce(other, members), client.kerl(), signer))) {
            assertThrows(StatusRuntimeException.class, () -> endorsement.validate(forged, timeout));
        }
    }

    /** The members are asked one after the other, so the last is asked later than the first by up to the timeout */
    @Test
    public void aMemberVouchesForOneThatAskedInTime() {
        var limits = Parameters.newBuilder().build();
        var signer = client.getIdentifier().getSigner();
        var longest = limits.maxDuration().plus(limits.registrationTimeout());
        var slow = Instant.now().minus(longest).plusSeconds(15);
        var stale = Instant.now().minus(longest).minusSeconds(5);
        assertTrue(slow.plus(limits.maxDuration()).isBefore(Instant.now()));

        var timeout = Duration.ofSeconds(10);
        var asked = GorgoneionHarness.credentials(nonce(client, members, slow), client.kerl(), signer, slow);
        assertTrue(endorsement.validate(asked, timeout).hasSignature());
        var late = GorgoneionHarness.credentials(nonce(client, members, stale), client.kerl(), signer);
        assertThrows(StatusRuntimeException.class, () -> endorsement.validate(late, timeout));
    }

    /** An attestation is made for the nonce, so not before it, and not later than now */
    @Test
    public void aMemberDoesNotVouchForAnAttestationOfAnotherTime() {
        var signer = client.getIdentifier().getSigner();
        var timeout = Duration.ofSeconds(10);
        var now = Instant.now();
        var nonce = nonce(client, members, now);
        for (var made : List.of(now.minusSeconds(60), now.plusSeconds(60))) {
            var asked = GorgoneionHarness.credentials(nonce, client.kerl(), signer, made);
            assertThrows(StatusRuntimeException.class, () -> endorsement.validate(asked, timeout), "made: " + made);
        }
        var asked = GorgoneionHarness.credentials(nonce, client.kerl(), signer, now);
        assertTrue(endorsement.validate(asked, timeout).hasSignature());
    }

    private SignedNonce nonce(ControlledIdentifierMember applicant, List<ControlledIdentifierMember> endorsers) {
        return nonce(applicant, endorsers, Instant.now());
    }

    private SignedNonce nonce(ControlledIdentifierMember applicant, List<ControlledIdentifierMember> endorsers,
                              Instant now) {
        var nonce = Nonce.newBuilder()
                         .setMember(applicant.getIdentifier().getIdentifier().toIdent())
                         .setIssuer(members.getFirst().getId().toDigeste())
                         .setNoise(DigestAlgorithm.DEFAULT.random().toDigeste())
                         .setTimestamp(Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano()))
                         .build();
        var signed = SignedNonce.newBuilder().setNonce(nonce);
        endorsers.forEach(m -> signed.addSignatures(MemberSignature.newBuilder()
                                                                   .setId(m.getId().toDigeste())
                                                                   .setSignature(m.sign(nonce.toByteString()).toSig())));
        return signed.build();
    }

    /** The log, which gives no answer for those that are unread */
    private KERL readable(KERL kerl) {
        class NoAnswer extends RuntimeException implements Unanswered {
        }
        var view = mock(KERL.class, delegatesTo(kerl));
        doAnswer(invocation -> {
            Identifier identifier = invocation.getArgument(0);
            if (unread.contains(identifier)) {
                throw new NoAnswer();
            }
            return kerl.getKeyState(identifier);
        }).when(view).getKeyState(any(Identifier.class));
        return view;
    }

    private void enroll(List<ControlledIdentifierMember> validators) {
        var kerl = client.kerl();
        var event = (InceptionEvent) ProtobufEventFactory.from(kerl.getEvents(0)).event();
        var validations = Validations.newBuilder();
        for (var validator : validators) {
            validations.addValidations(Validation_.newBuilder()
                                                  .setValidator(
                                                  validator.getIdentifier().getCoordinates().toEventCoords())
                                                  .setSignature(validator.sign(event.getSignedBytes()).toSig()));
        }
        endorsement.enroll(Notarization.newBuilder().setKerl(kerl).setValidations(validations).build(),
                           Duration.ofSeconds(10));
    }

    private void refused(List<ControlledIdentifierMember> validators) {
        assertThrows(StatusRuntimeException.class, () -> enroll(validators));
        assertEquals(0, published.get());
    }
}
