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
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.proto.*;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EventValidation;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Join notes and accusations are admitted only when the member they speak for signed them, the note carries a usable
 * ring mask, and the accusation belongs to the current view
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
    private       StereotomyImpl                   stereotomy;
    private final AtomicInteger                    checks  = new AtomicInteger();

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
        stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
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
        view = new View(context, node, "0", EventValidation.NONE, counting(Verifiers.from(kerl)), comms,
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

    /** These come again with each gossip, as they are not held */
    @Test
    public void anAccusationThatChangesNothingCostsNoSignatureCheck() {
        for (var member : members.subList(1, CARDINALITY)) {
            context.activate(view.new Participant(new NoteWrapper(note(member, member), DigestAlgorithm.DEFAULT)));
        }
        var held = 0;
        var others = 0;
        for (var member : members.subList(1, CARDINALITY)) {
            var accused = context.getMember(member.getId());
            for (int ring = 0; ring < context.getRingCount(); ring++) {
                var accuser = context.predecessor(ring, accused, m -> !m.isAccused());
                if (accused.isDisabled(ring) || accuser == null || accuser.equals(accused)) {
                    continue;
                }
                for (var other : members.subList(1, CARDINALITY)) {
                    if (other.equals(member) || other.getId().equals(accuser.getId())) {
                        continue;
                    }
                    var before = checks.get();
                    assertFalse(view.add(accusation(context.getMember(other.getId()), accused, ring, other)));
                    assertEquals(before, checks.get(), "not by the predecessor");
                    others++;
                }
                var signer = members.stream().filter(m -> m.getId().equals(accuser.getId())).findFirst().orElseThrow();
                var accusation = accusation(accuser, accused, ring, signer);
                assertTrue(view.add(accusation));
                var before = checks.get();
                assertFalse(view.add(accusation));
                assertEquals(before, checks.get(), "held already");
                accused.clearAccusations();
                held++;
            }
        }
        assertTrue(held > 0 && others > 0, "no accusation was exercised");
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

    @Test
    public void accusationsOfAnotherViewAreNotAccepted() {
        for (var member : members.subList(1, CARDINALITY)) {
            context.activate(view.new Participant(new NoteWrapper(note(member, member), DigestAlgorithm.DEFAULT)));
        }
        var elsewhere = DigestAlgorithm.DEFAULT.digest("another view");
        var checked = 0;
        for (var member : members.subList(1, CARDINALITY)) {
            var accused = context.getMember(member.getId());
            for (int ring = 0; ring < context.getRingCount(); ring++) {
                var accuser = context.predecessor(ring, accused, m -> !m.isAccused());
                if (accused.isDisabled(ring) || accuser == null || accuser.equals(accused)) {
                    continue;
                }
                var signer = members.stream().filter(m -> m.getId().equals(accuser.getId())).findFirst().orElseThrow();

                assertFalse(view.add(accusation(accuser, accused, ring, signer, elsewhere)),
                            "an accusation made in another view");
                assertFalse(accused.isAccusedOn(ring));
                checked++;
            }
        }
        assertTrue(checked > 0, "no accusation was exercised");
    }

    /** A member answers an accusation with a note of a later epoch, which an accusation made before does not outlive */
    @Test
    public void anAnsweredAccusationIsNotAcceptedAgain() {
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
                var old = accusation(accuser, accused, ring, signer);
                accused.setNote(new NoteWrapper(note(member, member, accused.getEpoch() + 1, initialMask()),
                                                DigestAlgorithm.DEFAULT));

                assertFalse(view.add(old));
                assertFalse(accused.isAccusedOn(ring));
                checked++;
            }
        }
        assertTrue(checked > 0, "no accusation was exercised");
    }

    @Test
    public void joinNotesWithAnUnusableMaskAreRefused() throws Exception {
        var started = new CountDownLatch(1);
        view.start(started::countDown, Duration.ofMillis(50), List.of());
        assertTrue(started.await(30, TimeUnit.SECONDS));
        var node = members.getFirst();
        var joiner = members.get(1);
        var allRings = new BitSet();
        allRings.set(0, context.getRingCount());

        var checked = 0;
        for (var mask : List.of(new BitSet(), allRings)) {
            var note = note(joiner, joiner, 0, mask);
            var join = Join.newBuilder().setView(view.currentView().toDigeste()).setNote(note).build();

            assertFalse(view.addJoin(note), "gossiped join with mask: " + mask);

            var refused = assertThrows(StatusRuntimeException.class,
                                       () -> view.new Service().enjoin(join, node.getId()),
                                       "enjoin with mask: " + mask);
            assertEquals(Status.Code.INVALID_ARGUMENT, refused.getStatus().getCode());

            var response = join(join, joiner.getId());
            var failure = assertThrows(ExecutionException.class, () -> response.get(10, TimeUnit.SECONDS),
                                       "join with mask: " + mask);
            var status = assertInstanceOf(StatusRuntimeException.class, failure.getCause()).getStatus();
            assertEquals(Status.Code.INVALID_ARGUMENT, status.getCode());
            assertEquals("Invalid mask", status.getDescription());
            checked++;
        }
        assertEquals(2, checked);

        assertTrue(view.addJoin(note(joiner, joiner)), "a refused join must not be left pending");
    }

    /** The id of a view combines those of its members, which takes ids of one algorithm */
    @Test
    public void aJoinerWithAnIdOfAnotherAlgorithmIsRefused() throws Exception {
        start();
        var spec = IdentifierSpecification.newBuilder().setSelfAddressingDigestAlgorithm(DigestAlgorithm.BLAKE3_256);
        var joiner = new ControlledIdentifierMember(stereotomy.newIdentifier(spec));
        assertNotEquals(DigestAlgorithm.DEFAULT, joiner.getId().getAlgorithm());
        var join = Join.newBuilder().setView(view.currentView().toDigeste()).setNote(note(joiner, joiner)).build();

        assertFalse(view.addJoin(join.getNote()));
        var refused = assertThrows(StatusRuntimeException.class,
                                   () -> view.new Service().enjoin(join, members.getFirst().getId()));
        assertEquals("Invalid identifier", refused.getStatus().getDescription());
        var failure = assertThrows(ExecutionException.class,
                                   () -> join(join, joiner.getId()).get(10, TimeUnit.SECONDS));
        assertEquals("Invalid identifier",
                     assertInstanceOf(StatusRuntimeException.class, failure.getCause()).getStatus().getDescription());
    }

    @Test
    public void anObservationThatDoesNotNameMembersIsRefused() throws Exception {
        start();
        var good = DigestAlgorithm.DEFAULT.digest("a member").toDigeste();
        var tooLong = good.toBuilder().addHash(1).build();
        var foreign = DigestAlgorithm.BLAKE3_256.digest("a member").toDigeste();
        var unknown = good.toBuilder().setType(99).build();
        for (var bad : List.of(tooLong, foreign, unknown)) {
            assertFalse(view.add(observed(ViewChange.newBuilder().addJoins(good).addJoins(bad))));
            assertFalse(view.add(observed(ViewChange.newBuilder().addLeaves(good).addLeaves(bad))));
        }
        assertTrue(view.add(observed(ViewChange.newBuilder().addJoins(good).addLeaves(good))));
    }

    @Test
    public void aViewChangeThatFailsIsFollowedByAnother() throws Exception {
        start();
        // The id of a view cannot be made with it
        var unknown = DigestAlgorithm.BLAKE3_256.digest("a member").toDigeste();
        view.initiate(observed(ViewChange.newBuilder().addJoins(unknown)));

        view.removeTimer("Scheduled View Change"); // the one from the start
        view.finalizeViewChange();

        assertTrue(view.isViewChangeScheduledOrOngoing(), "no further change of view is scheduled");
        assertNotNull(view.observation(view.getNode().getId()), "the vote is lost, and the member may vote otherwise");
    }

    /** Who passes a note or an accusation on can change its signature, and that is not another one */
    @Test
    public void notesAndAccusationsAreKnownByWhatTheySay() {
        var one = members.get(1);
        var two = members.get(2);
        var note = new NoteWrapper(note(one, one, 1, initialMask()), DigestAlgorithm.DEFAULT);
        var signature = two.sign(ByteString.copyFromUtf8("other")).toSig();
        assertEquals(note.getHash(),
                     new NoteWrapper(note.getWrapped().toBuilder().setSignature(signature).build(),
                                     DigestAlgorithm.DEFAULT).getHash());
        assertNotEquals(note.getHash(),
                        new NoteWrapper(note(one, one, 2, note.getMask()), DigestAlgorithm.DEFAULT).getHash());

        var accuser = view.new Participant(new NoteWrapper(note(two, two), DigestAlgorithm.DEFAULT));
        var accused = view.new Participant(note);
        assertEquals(accusation(accuser, accused, 1, two).getHash(), accusation(accuser, accused, 1, one).getHash());
        assertNotEquals(accusation(accuser, accused, 1, two).getHash(), accusation(accuser, accused, 2, two).getHash());
    }

    /** Counts how often the keys of a member are asked for to check a signature */
    private Verifiers counting(Verifiers verifiers) {
        return (Verifiers) Proxy.newProxyInstance(Verifiers.class.getClassLoader(), new Class<?>[] { Verifiers.class },
                                                  (_, method, args) -> {
                                                      if (method.getName().equals("verifierFor")) {
                                                          checks.incrementAndGet();
                                                      }
                                                      return method.invoke(verifiers, args);
                                                  });
    }

    private SignedViewChange observed(ViewChange.Builder change) {
        var node = members.getFirst();
        var observation = change.setObserver(node.getId().toDigeste())
                                .setCurrent(view.currentView().toDigeste())
                                .setLink(view.viewManagement.link().toDigeste())
                                .setAttempt(0)
                                .setRun(view.run())
                                .addObservers(new Observing(node.getId(), null, view.run()).toProto())
                                .build();
        return SignedViewChange.newBuilder()
                               .setChange(observation)
                               .setSignature(node.sign(observation.toByteString()).toSig())
                               .build();
    }

    private void start() throws InterruptedException {
        var started = new CountDownLatch(1);
        view.start(started::countDown, Duration.ofMillis(50), List.of());
        assertTrue(started.await(30, TimeUnit.SECONDS));
    }

    private CompletableFuture<JoinResponse> join(Join join, Digest from) {
        var response = new CompletableFuture<JoinResponse>();
        view.new Service().join(join, from, new StreamObserver<>() {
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
        return response;
    }

    private AccusationWrapper accusation(Participant accuser, Participant accused, int ring,
                                         ControlledIdentifierMember signer) {
        return accusation(accuser, accused, ring, signer, view.currentView());
    }

    private AccusationWrapper accusation(Participant accuser, Participant accused, int ring,
                                         ControlledIdentifierMember signer, Digest in) {
        var accusation = Accusation.newBuilder()
                                   .setEpoch(accused.getEpoch())
                                   .setRingNumber(ring)
                                   .setAccuser(accuser.getId().toDigeste())
                                   .setAccused(accused.getId().toDigeste())
                                   .setCurrentView(in.toDigeste())
                                   .setEstablishment(accused.getSignedNote().getNote().getEstablishment())
                                   .build();
        return new AccusationWrapper(SignedAccusation.newBuilder()
                                                     .setAccusation(accusation)
                                                     .setSignature(signer.sign(accusation.toByteString()).toSig())
                                                     .build(), DigestAlgorithm.DEFAULT);
    }

    private BitSet initialMask() {
        return View.Node.createInitialMask(context);
    }

    private SignedNote note(ControlledIdentifierMember subject, ControlledIdentifierMember signer) {
        return note(subject, signer, 0, initialMask());
    }

    private SignedNote note(ControlledIdentifierMember subject, ControlledIdentifierMember signer, long epoch,
                            BitSet mask) {
        var note = Note.newBuilder()
                       .setEpoch(epoch)
                       .setCurrentView(view.currentView().toDigeste())
                       .setIdentifier(subject.getIdentifier().getIdentifier().toIdent())
                       .setMask(ByteString.copyFrom(mask.toByteArray()))
                       .setEndpoint("0")
                       .build();
        return SignedNote.newBuilder().setNote(note).setSignature(signer.sign(note.toByteString()).toSig()).build();
    }
}
