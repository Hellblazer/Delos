/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.proto.*;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EventValidation;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Join notes and accusations are admitted only when the member they speak for signed them
 *
 * @author hal.hildebrand
 */
public class SignatureAdmissionTest {
    private static final int CARDINALITY = 5;

    private final List<ControlledIdentifierMember> members = new ArrayList<>();
    private       DynamicContext<Participant>      context;
    private       ExecutorService                  executor;
    private       Router                           comms;
    private       Router                           gateway;
    private       View                             view;

    @AfterEach
    public void after() {
        view.stop();
        comms.close(Duration.ofSeconds(1));
        gateway.close(Duration.ofSeconds(1));
        executor.shutdown();
    }

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        for (int i = 0; i < CARDINALITY; i++) {
            members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
        }
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var node = members.getFirst();
        comms = new LocalServer(UUID.randomUUID().toString(), node).router(ServerConnectionCache.newBuilder(),
                                                                           executor);
        gateway = new LocalServer(UUID.randomUUID().toString(), node).router(ServerConnectionCache.newBuilder(),
                                                                             executor);
        comms.start();
        gateway.start();
        context = DynamicContext.<Participant>newBuilder()
                                .setBias(3)
                                .setpByz(0.1)
                                .setCardinality(CARDINALITY)
                                .build();
        view = new View(context, node, "0", EventValidation.NONE, Verifiers.from(kerl), comms,
                        Parameters.newBuilder().build(), gateway, DigestAlgorithm.DEFAULT, null);
    }

    @Test
    public void accusationsAreVerifiedAgainstTheAccuser() {
        for (var member : members.subList(1, CARDINALITY)) {
            context.activate(view.new Participant(new NoteWrapper(note(member, member), DigestAlgorithm.DEFAULT)));
        }
        var checked = 0;
        for (var member : members.subList(1, CARDINALITY)) {
            var accused = context.getMember(member.getId());
            for (int ring = 0; ring < context.getRingCount(); ring++) {
                var accuser = context.predecessor(ring, accused, m -> !m.isAccused());
                if (accused.isDisabled(ring) || accuser == null || accuser.equals(accused)) {
                    continue;
                }
                var signer = members.stream().filter(m -> m.getId().equals(accuser.getId())).findFirst().orElseThrow();
                var impostor = members.stream().filter(m -> !m.getId().equals(accuser.getId())).findFirst().orElseThrow();

                assertFalse(view.add(accusation(accuser, accused, ring, impostor)));
                assertFalse(view.add(accusation(accuser, accused, ring, member)), "signed by the accused");
                assertFalse(accused.isAccusedOn(ring));

                assertTrue(view.add(accusation(accuser, accused, ring, signer)));
                assertTrue(accused.isAccusedOn(ring));
                accused.clearAccusations();
                checked++;
            }
        }
        assertTrue(checked > 0, "no accusation was exercised");
    }

    @Test
    public void joinNotesAreVerified() throws Exception {
        var started = new CountDownLatch(1);
        view.start(started::countDown, Duration.ofMillis(50), List.of());
        assertTrue(started.await(30, TimeUnit.SECONDS));
        var node = members.getFirst();
        var joiner = members.get(1);
        var impostor = members.get(2);

        assertFalse(view.addJoin(note(joiner, impostor)));
        var forged = Join.newBuilder()
                         .setView(view.currentView().toDigeste())
                         .setNote(note(joiner, impostor))
                         .build();
        var refused = assertThrows(StatusRuntimeException.class, () -> view.new Service().enjoin(forged, node.getId()));
        assertEquals(Status.Code.INVALID_ARGUMENT, refused.getStatus().getCode());

        var response = new CompletableFuture<JoinResponse>();
        view.new Service().join(forged, joiner.getId(), new StreamObserver<>() {
            @Override
            public void onCompleted() {
            }

            @Override
            public void onError(Throwable t) {
                response.completeExceptionally(t);
            }

            @Override
            public void onNext(JoinResponse value) {
                response.complete(value);
            }
        }, System.nanoTime());
        var failure = assertThrows(ExecutionException.class, () -> response.get(10, TimeUnit.SECONDS));
        var status = assertInstanceOf(StatusRuntimeException.class, failure.getCause()).getStatus();
        assertEquals(Status.Code.INVALID_ARGUMENT, status.getCode());
        assertEquals("Invalid signature", status.getDescription());

        assertTrue(view.addJoin(note(joiner, joiner)));
    }

    private AccusationWrapper accusation(Participant accuser, Participant accused, int ring,
                                         ControlledIdentifierMember signer) {
        var accusation = Accusation.newBuilder()
                                   .setEpoch(accused.getEpoch())
                                   .setRingNumber(ring)
                                   .setAccuser(accuser.getId().toDigeste())
                                   .setAccused(accused.getId().toDigeste())
                                   .setCurrentView(view.currentView().toDigeste())
                                   .build();
        return new AccusationWrapper(SignedAccusation.newBuilder()
                                                     .setAccusation(accusation)
                                                     .setSignature(signer.sign(accusation.toByteString()).toSig())
                                                     .build(), DigestAlgorithm.DEFAULT);
    }

    private SignedNote note(ControlledIdentifierMember subject, ControlledIdentifierMember signer) {
        var note = Note.newBuilder()
                       .setEpoch(0)
                       .setCurrentView(view.currentView().toDigeste())
                       .setIdentifier(subject.getIdentifier().getIdentifier().toIdent())
                       .setMask(ByteString.copyFrom(View.Node.createInitialMask(context).toByteArray()))
                       .setEndpoint("0")
                       .build();
        return SignedNote.newBuilder().setNote(note).setSignature(signer.sign(note.toByteString()).toSig()).build();
    }
}
