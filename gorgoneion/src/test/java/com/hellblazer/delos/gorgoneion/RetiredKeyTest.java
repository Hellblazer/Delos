/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.gorgoneion;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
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
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.proto.KeyState_;
import com.hellblazer.delos.stereotomy.event.proto.Validation_;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.event.protobuf.KeyStateImpl;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.Unanswered;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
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

    /**
     * Whoever has a key that was rotated out can build a chain from it that is valid in itself, and longer than the log
     */
    @Test
    public void aLongerForkOfAKnownKerlIsRefused() throws Exception {
        try (var harness = new GorgoneionHarness(1, 7)) {
            var fork = new MemKERL(DigestAlgorithm.DEFAULT);
            var clients = new ArrayList<ControlledIdentifierMember>();
            for (var log : List.of(harness.kerl, fork)) {
                // the same entropy, and so the same identifier and the same next key
                var entropy = SecureRandom.getInstance("SHA1PRNG");
                entropy.setSeed(new byte[] { 8, 8, 8 });
                clients.add(new ControlledIdentifierMember(
                new StereotomyImpl(new MemKeyStore(), log, entropy).newIdentifier()));
                entropy.nextBytes(new byte[log == fork ? 1 : 7]);
                for (int i = 0; i < (log == fork ? 3 : 2); i++) {
                    clients.getLast().getIdentifier().rotate();
                }
            }
            var known = clients.getFirst();
            var forked = clients.getLast();
            assertEquals(known.getIdentifier().getIdentifier(), forked.getIdentifier().getIdentifier());
            assertEquals(4, forked.kerl().getEventsCount());

            var admissions = harness.admissionsFor(known);
            assertThrows(StatusRuntimeException.class, () -> admissions.apply(forked.kerl(), TIMEOUT));
            assertNotNull(admissions.apply(known.kerl(), TIMEOUT));

            // a log that goes on from what is known is newer, not a fork
            var ahead = new MemKERL(DigestAlgorithm.DEFAULT);
            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 8, 8, 8 });
            var newer = new ControlledIdentifierMember(
            new StereotomyImpl(new MemKeyStore(), ahead, entropy).newIdentifier());
            entropy.nextBytes(new byte[7]);
            for (int i = 0; i < 3; i++) {
                newer.getIdentifier().rotate();
            }
            assertNotNull(admissions.apply(newer.kerl(), TIMEOUT));
        }
    }

    /**
     * A KERL that is a service answers an empty key state, not null, for an identifier it does not know
     */
    @Test
    public void unknownApplicantIsNotTakenForSuperseded() throws Exception {
        UnaryOperator<KERL> service = kerl -> {
            var view = mock(KERL.class, delegatesTo(kerl));
            doAnswer(invocation -> {
                var state = kerl.getKeyState((Identifier) invocation.getArgument(0));
                return state == null ? new KeyStateImpl(KeyState_.getDefaultInstance()) : state;
            }).when(view).getKeyState(any(Identifier.class));
            return view;
        };
        try (var harness = new GorgoneionHarness(1, 5, service)) {
            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 9, 9, 9 });
            // the applicant has a KERL of its own, so the server has never seen it
            var applicant = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
            var client = new ControlledIdentifierMember(applicant.newIdentifier());

            assertNotNull(harness.admissionsFor(client).apply(client.kerl(), TIMEOUT));
        }
    }

    /**
     * The log may hold a rotation that takes the presented keys out, so a log that does not answer is no reason to accept
     */
    @Test
    public void anApplicantIsNotAcceptedWhileTheLogCannotBeRead() throws Exception {
        class NoAnswer extends RuntimeException implements Unanswered {
        }
        var answers = new AtomicBoolean();
        UnaryOperator<KERL> silent = kerl -> {
            var view = mock(KERL.class, delegatesTo(kerl));
            doAnswer(invocation -> {
                if (!answers.get()) {
                    throw new NoAnswer();
                }
                return kerl.getKeyState((Identifier) invocation.getArgument(0));
            }).when(view).getKeyState(any(Identifier.class));
            return view;
        };
        try (var harness = new GorgoneionHarness(1, 10, silent)) {
            var client = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
            var admissions = harness.admissionsFor(client);

            var refused = assertThrows(StatusRuntimeException.class, () -> admissions.apply(client.kerl(), TIMEOUT));
            assertEquals(Status.Code.UNAVAILABLE, refused.getStatus().getCode());

            answers.set(true);
            var nonce = admissions.apply(client.kerl(), TIMEOUT);
            assertNotNull(nonce);

            // the credentials are not used up by an attempt that could not be checked
            var credentials = GorgoneionHarness.credentials(nonce, client.kerl(), client.getIdentifier().getSigner());
            answers.set(false);
            refused = assertThrows(StatusRuntimeException.class, () -> admissions.register(credentials, TIMEOUT));
            assertEquals(Status.Code.UNAVAILABLE, refused.getStatus().getCode());
            answers.set(true);
            assertNotNull(admissions.register(credentials, TIMEOUT));
        }
    }

    /** A faulty member can see to it that its log has no majority. It must not keep out whom the others signed for */
    @Test
    public void aSignerThatCannotBeReadDoesNotHoldBackTheOthers() throws Exception {
        class NoAnswer extends RuntimeException implements Unanswered {
        }
        var silent = new AtomicReference<Identifier>();
        UnaryOperator<KERL> view = kerl -> {
            var mocked = mock(KERL.class, delegatesTo(kerl));
            doAnswer(invocation -> {
                if (invocation.getArgument(0).equals(silent.get())) {
                    throw new NoAnswer();
                }
                return kerl.getKeyState((Identifier) invocation.getArgument(0));
            }).when(mocked).getKeyState(any(Identifier.class));
            return mocked;
        };
        try (var harness = new GorgoneionHarness(4, 12, view)) {
            var validator = new CredentialValidator(harness.context, harness.parameters,
                                                    harness.members.getFirst().getId());
            var majority = validator.getRequiredMajority();
            assertTrue(majority > 1);
            var data = ByteString.copyFromUtf8("a nonce");
            var expected = harness.members.stream().map(m -> m.getId()).collect(Collectors.toSet());
            var signatures = harness.members.stream()
                                            .map(m -> signature(m, m.getIdentifier().getSigner().sign(data).toSig()))
                                            .toList();
            silent.set(harness.members.getFirst().getIdentifier().getIdentifier());

            assertEquals(3, validator.countValidSignatures(signatures, expected, data));
            // the one that is not read could complete the majority
            assertThrows(NoAnswer.class,
                         () -> validator.countValidSignatures(signatures.subList(0, majority), expected, data));
            // it could not, however often it is there
            assertEquals(0, validator.countValidSignatures(Collections.nCopies(majority, signatures.getFirst()), expected,
                                                           data));
        }
    }

    /**
     * The empty key state that a KERL service answers for an unknown identifier has no keys to verify anything with
     */
    @Test
    public void nothingVerifiesAgainstAnUnknownMember() throws Exception {
        UnaryOperator<KERL> knowsNothing = kerl -> {
            var view = mock(KERL.class, delegatesTo(kerl));
            var empty = new KeyStateImpl(KeyState_.getDefaultInstance());
            doReturn(empty).when(view).getKeyState(any(Identifier.class));
            doReturn(empty).when(view).getKeyState(any(EventCoordinates.class));
            return view;
        };
        try (var harness = new GorgoneionHarness(4, 6, knowsNothing)) {
            var member = harness.members.get(1);
            var validator = new CredentialValidator(harness.context, harness.parameters,
                                                    harness.members.getFirst().getId());
            var unrelated = member.getIdentifier().getSigner().sign(ByteString.copyFromUtf8("something else"));
            assertFalse(validator.verifySignature(member.getId(), unrelated, ByteString.copyFromUtf8("a nonce")));

            var client = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
            var clientKerl = client.kerl();
            var validations = Validations.newBuilder();
            for (var each : harness.members) {
                // signed with the applicant's own key, not the validator's
                validations.addValidations(validation(each.getIdentifier().getCoordinates(),
                                                      client.getIdentifier().getSigner(), clientKerl));
            }
            var notarization = Notarization.newBuilder().setKerl(clientKerl).setValidations(validations).build();

            assertThrows(StatusRuntimeException.class, () -> endorsementLink(harness).enroll(notarization, TIMEOUT));
            Mockito.verify(harness.observer, never()).publish(Mockito.any(), Mockito.anyList());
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
                          .setSignature(signer.sign(latest.getSignedBytes()).toSig())
                          .build();
    }
}
