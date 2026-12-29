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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A member that is not accused any more is again the nearest live predecessor of those that follow it on a ring. What
 * those before it have said of them does not count any more, and the rest does.
 *
 * @author hal.hildebrand
 */
public class ClearedAccusationsTest {
    private static final int CARDINALITY = 6;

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
        view.viewManagement.start(new CompletableFuture<>(), true);
        for (var member : members.subList(1, CARDINALITY)) {
            context.activate(view.new Participant(new NoteWrapper(note(member, 0), DigestAlgorithm.DEFAULT)));
        }
    }

    /** Four in a row on a ring: before, back, next and last. The second is accused, and rebuts */
    @Test
    public void onlyWhatThoseBeforeItSaidIsCleared() {
        var checked = 0;
        var epoch = 0;
        for (var row : rows()) {
            // by the one that is back, which is live again, and by one that follows it and is accused itself
            accuse(row.ring, row.before, row.back);
            accuse(row.ring, row.back, row.next);
            accuse(row.ring, row.next, row.last);
            assertTrue(view.addToView(new NoteWrapper(note(signer(row.back), ++epoch), DigestAlgorithm.DEFAULT)));

            assertFalse(row.back.isAccused());
            assertTrue(row.next.isAccusedOn(row.ring), "by its nearest live predecessor: " + row);
            assertTrue(row.last.isAccusedOn(row.ring), "by its nearest predecessor: " + row);
            clear();

            // by one before it: it is live, and between the two
            accuse(row.ring, row.before, row.back);
            accuse(row.ring, row.before, row.next);
            accuse(row.ring, row.before, row.last);
            assertTrue(view.addToView(new NoteWrapper(note(signer(row.back), ++epoch), DigestAlgorithm.DEFAULT)));

            assertFalse(row.next.isAccused(), "by one that is not its nearest live predecessor: " + row);
            assertFalse(row.last.isAccused(), "by one that is not its nearest live predecessor: " + row);
            clear();
            checked++;
        }
        assertTrue(checked > 0, "no row was exercised");
    }

    /** It has had its time. Those that follow it on the ring are accused by the one before it */
    @Test
    public void whoWasGivenUpOnStaysAccused() {
        var row = rows().getFirst();
        accuse(row.ring, row.before, row.next);
        view.gc(row.next);
        assertTrue(view.getShunnedMembers().contains(row.next.getId()));

        accuse(row.ring, row.before, row.back);
        assertTrue(view.addToView(new NoteWrapper(note(signer(row.back), 1), DigestAlgorithm.DEFAULT)));

        assertTrue(row.next.isAccusedOn(row.ring));
        assertTrue(view.add(accusation(row.back, row.last, row.ring)), "refused, though it is the nearest one live");
    }

    /** Such as one shunned for what it did. It is not live, and those that follow it are accused by the one before it */
    @Test
    public void whoWasGivenUpOnWithoutAnAccusationIsPassedOver() {
        for (var row : rows()) {
            giveUpOn(row.back);
            assertTrue(view.add(accusation(row.before, row.next, row.ring)), "by its nearest predecessor live: " + row);
            assertTrue(row.next.isAccusedOn(row.ring));
            clear();
            assertFalse(view.add(accusation(row.before, row.last, row.ring)), "the third is live: " + row);
            takeBackAll();
        }
    }

    /** What those before it have said of members behind the one given up on is void as well */
    @Test
    public void whatIsBehindOneGivenUpOnIsClearedToo() {
        for (var row : rows()) {
            giveUpOn(row.next);
            accuse(row.ring, row.before, row.back);
            accuse(row.ring, row.before, row.last);
            assertTrue(view.addToView(new NoteWrapper(later(row.back), DigestAlgorithm.DEFAULT)));

            assertFalse(row.last.isAccused(), "by one that is not its nearest live predecessor: " + row);
            takeBackAll();
        }
    }

    /** It is live again, though it was not accused */
    @Test
    public void whatWasSaidOverOneThatComesBackIsCleared() {
        for (var row : rows()) {
            for (var asked : List.of(false, true)) { // it asks to be let in again, or its note comes by gossip
                giveUpOn(row.next);
                accuse(row.ring, row.back, row.last);
                if (asked) {
                    view.takeBack(row.next, row.next.getNote());
                } else {
                    assertTrue(view.addToView(new NoteWrapper(later(row.next), DigestAlgorithm.DEFAULT)));
                }

                assertFalse(view.getShunnedMembers().contains(row.next.getId()));
                assertFalse(row.last.isAccused(), "by one that is not its nearest live predecessor: " + row);
            }
            takeBackAll();
        }
    }

    /** It is not taken back by a note, so what was said over it stands */
    @Test
    public void whoWasShunnedForWhatItDidClearsNothing() throws Exception {
        var row = rows().getFirst();
        assertTrue(view.shun(row.next.getId()).get(10, TimeUnit.SECONDS));
        row.next.clearAccusations();
        accuse(row.ring, row.back, row.next);
        accuse(row.ring, row.back, row.last);
        view.addToView(new NoteWrapper(later(row.next), DigestAlgorithm.DEFAULT));

        assertTrue(view.getShunnedMembers().contains(row.next.getId()));
        assertTrue(row.last.isAccusedOn(row.ring), "by its nearest live predecessor: " + row);
    }

    /** Without an accusation held here */
    private void giveUpOn(Participant member) {
        view.gc(member);
        member.clearAccusations();
        assertTrue(view.getShunnedMembers().contains(member.getId()));
    }

    private SignedNote later(Participant member) {
        return note(signer(member), member.getEpoch() + 1);
    }

    private void takeBackAll() {
        clear();
        view.getShunnedMembers()
            .forEach(id -> assertTrue(
            view.addToView(new NoteWrapper(later(context.getMember(id)), DigestAlgorithm.DEFAULT))));
        assertTrue(view.getShunnedMembers().isEmpty());
        clear();
    }

    private void accuse(int ring, Participant accuser, Participant accused) {
        accused.addAccusation(accusation(accuser, accused, ring));
        assertTrue(accused.isAccusedOn(ring));
    }

    private void clear() {
        context.allMembers().forEach(Participant::clearAccusations);
    }

    /** All rows of four without this node, which makes its accusations itself */
    private List<Row> rows() {
        var rows = new ArrayList<Row>();
        context.rings().forEach(ring -> {
            var all = List.copyOf(ring.members());
            for (int i = 0; i < all.size(); i++) {
                var at = i;
                var four = IntStream.range(0, 4).mapToObj(k -> all.get((at + k) % all.size())).toList();
                if (four.stream().anyMatch(m -> m.getId().equals(members.getFirst().getId())) || four.stream()
                                                                                                  .anyMatch(
                                                                                                  m -> m.isDisabled(
                                                                                                  ring.getIndex()))) {
                    continue;
                }
                rows.add(new Row(ring.getIndex(), four.get(0), four.get(1), four.get(2), four.get(3)));
            }
        });
        return rows;
    }

    private ControlledIdentifierMember signer(Participant participant) {
        return members.stream().filter(m -> m.getId().equals(participant.getId())).findFirst().orElseThrow();
    }

    private AccusationWrapper accusation(Participant accuser, Participant accused, int ring) {
        var accusation = Accusation.newBuilder()
                                   .setEpoch(accused.getEpoch())
                                   .setRingNumber(ring)
                                   .setAccuser(accuser.getId().toDigeste())
                                   .setAccused(accused.getId().toDigeste())
                                   .setCurrentView(view.currentView().toDigeste())
                                   .setEstablishment(accused.getSignedNote().getNote().getEstablishment())
                                   .build();
        return new AccusationWrapper(SignedAccusation.newBuilder()
                                                     .setAccusation(accusation)
                                                     .setSignature(signer(accuser).sign(accusation.toByteString()).toSig())
                                                     .build(), DigestAlgorithm.DEFAULT);
    }

    private SignedNote note(ControlledIdentifierMember subject, long epoch) {
        var held = context.getMember(subject.getId());
        var mask = held == null ? View.Node.createInitialMask(context) : held.getNote().getMask(); // the same rings
        var note = Note.newBuilder()
                       .setEpoch(epoch)
                       .setCurrentView(view.currentView().toDigeste())
                       .setIdentifier(subject.getIdentifier().getIdentifier().toIdent())
                       .setMask(ByteString.copyFrom(mask.toByteArray()))
                       .setEndpoint("0")
                       .build();
        return SignedNote.newBuilder().setNote(note).setSignature(subject.sign(note.toByteString()).toSig()).build();
    }

    private record Row(int ring, Participant before, Participant back, Participant next, Participant last) {
    }
}
