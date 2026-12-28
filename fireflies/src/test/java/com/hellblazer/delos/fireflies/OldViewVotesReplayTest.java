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
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.HexBloom;
import com.hellblazer.delos.fireflies.View.Node;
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
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A view is named by its members, so it has the same name again after a join and a leave. The votes that were cast when
 * it had that name the first time do not count again. The views are formed by hand, as in ViewAgreementTest.
 *
 * @author hal.hildebrand
 */
public class OldViewVotesReplayTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;

    private final List<View>      all    = new ArrayList<>();
    private final String          prefix = UUID.randomUUID().toString();
    private       ExecutorService executor;
    private       MemKERL         kerl;
    private       StereotomyImpl  stereotomy;

    @AfterEach
    public void after() {
        all.forEach(View::stop);
        executor.shutdown();
    }

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        kerl = new MemKERL(ALGO);
        stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        executor = Executors.newVirtualThreadPerTaskExecutor();
    }

    @Test
    public void oldVotesDoNotCountOnceTheViewIdReturns() {
        var views = formed(8);
        final var first = onlyView(views, 8);
        final var observers = observers(views);
        final var victim = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        final var old = new ArrayList<SignedViewChange>();
        // The second time the votes are of a view that was already reached by a join and a leave
        for (int i = 0; i < 2; i++) {
            old.addAll(joinAndLeave(views, first, victim));
            assertEquals(ids(observers), ids(observers(views)));

            // One member sends another the votes it saved, in the third message of a gossip exchange
            var replayer = victim.getContext().predecessor(0, victim.getNode(), _ -> true).getId();
            victim.new Service().update(State.newBuilder()
                                             .setView(victim.currentView().toDigeste())
                                             .setRing(0)
                                             .setUpdate(Update.newBuilder().addAllObservations(old))
                                             .build(), replayer);
            assertTrue(victim.isObservationsEmpty(), "old votes are taken");
        }

        // Only the round timers run
        for (int i = 0; i < 300; i++) {
            views.forEach(View::tick);
        }
        assertEquals(first, onlyView(views, 8));
        views.forEach(v -> assertNull(v.observation(v.getNode().getId()), "somebody voted"));
    }

    /** @return the votes for the join, which were cast in the view that is there again after the leave */
    private List<SignedViewChange> joinAndLeave(List<View> views, Digest first, View victim) {
        final var observers = observers(views);
        // The join, voted for by the observers
        var joiner = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var joinNote = note(joiner, victim.currentView(), victim);
        views.forEach(v -> assertTrue(v.addJoin(joinNote)));
        final var oldVotes = observers.stream().map(this::vote).toList();
        views.forEach(v -> oldVotes.forEach(v::add));
        // Gossip hands out the votes while they are held, so finding none later means something
        views.forEach(v -> assertEquals(oldVotes.size(), gossipedVotes(v).size()));
        finish(views);
        final var joined = onlyView(views, 9);
        assertNotEquals(first, joined);
        views.forEach(v -> assertTrue(v.isObservationsEmpty()));
        assertFalse(victim.add(oldVotes.getFirst()), "taken while the view has another id");

        // The leave. The joiner is shunned by all, and the observers vote it out
        views.forEach(v -> assertTrue(v.shun(joiner.getId()).join()));
        final var observersThen = observers(views);
        final var leaveVotes = observersThen.stream().map(this::vote).toList();
        leaveVotes.forEach(v -> assertEquals(List.of(joiner.getId().toDigeste()), v.getChange().getLeavesList()));
        views.forEach(v -> leaveVotes.forEach(v::add));
        finish(views);
        final var again = onlyView(views, 8);
        assertEquals(first, again, "the id of the view does not come back");
        assertEquals(1, views.stream().map(v -> v.viewManagement.currentView()).distinct().count());

        // No member holds an old vote, none has voted in this view, and gossip hands out none
        for (var v : views) {
            assertTrue(v.isObservationsEmpty());
            assertEquals(List.of(), gossipedVotes(v), "an old vote is still gossiped");
            assertNull(v.getContext().getMember(joiner.getId()));
            assertFalse(v.getShunnedMembers().contains(joiner.getId()));
        }
        return oldVotes;
    }

    /** All members may have been stopped, and then the first one forms a view with the id that it had before */
    @Test
    public void aGroupThatStartsAgainHasAnotherLink() {
        var view = formed(1).getFirst();
        var links = new HashSet<Digest>();
        var ids = new HashSet<Digest>();
        for (int i = 0; i < 2; i++) {
            view.viewManagement.start(new CompletableFuture<>(), true);
            view.bootstrap(view.getNode().getNote(), Duration.ofDays(1));
            links.add(view.viewManagement.currentView());
            ids.add(view.viewManagement.viewId());
        }
        assertEquals(1, ids.size());
        assertEquals(2, links.size());
    }

    /** @return the votes the member hands to its predecessor on the first ring, who says that it has none */
    private List<SignedViewChange> gossipedVotes(View view) {
        var id = view.getContext().predecessor(0, view.getNode(), _ -> true).getId();
        var asks = all.stream().filter(v -> v.getNode().getId().equals(id)).findFirst().orElseThrow();
        var none = new BloomFilter.DigestBloomFilter(1, 10, 0.1).toBff();
        var reply = view.new Service().rumors(SayWhat.newBuilder()
                                                     .setView(view.currentView().toDigeste())
                                                     .setNote(asks.getNode().getNote().getWrapped())
                                                     .setRing(0)
                                                     .setGossip(Digests.newBuilder()
                                                                       .setNoteBff(none)
                                                                       .setAccusationBff(none)
                                                                       .setObservationBff(none)
                                                                       .setJoinBiff(none))
                                                     .build(), id);
        assertEquals(SignedNote.getDefaultInstance(), reply.getRedirect());
        return reply.getObservations().getUpdatesList();
    }

    /** The vote of the member, which it makes now if it has not */
    private SignedViewChange vote(View view) {
        for (int i = 0; i < 300 && view.observation(view.getNode().getId()) == null; i++) {
            view.tick();
        }
        if (view.observation(view.getNode().getId()) == null) {
            view.viewManagement.initiateViewChange();
        }
        var vote = view.observation(view.getNode().getId());
        assertNotNull(vote);
        return vote;
    }

    /** The observers confirm the votes, and all hear of it */
    private static void finish(List<View> views) {
        views.forEach(View::finalizeViewChange);
        var said = views.stream()
                        .flatMap(v -> v.votes.toPassOn().stream())
                        .sorted(Comparator.comparingInt(s -> s.level))
                        .map(ViewVotes.Said::signed)
                        .distinct()
                        .toList();
        views.forEach(v -> said.forEach(v::add));
        views.forEach(View::finalizeViewChange);
    }

    private static Digest onlyView(List<View> views, int size) {
        assertEquals(1, views.stream().map(View::currentView).distinct().count(), "the members have different views");
        views.forEach(v -> assertEquals(size, v.getContext().size()));
        return views.getFirst().viewManagement.viewId();
    }

    private static List<View> observers(List<View> views) {
        var ids = views.getFirst().viewManagement.observers();
        return views.stream().filter(v -> ids.contains(v.getNode().getId())).toList();
    }

    private static List<Digest> ids(List<View> views) {
        return views.stream().map(v -> v.getNode().getId()).toList();
    }

    private static SignedNote note(ControlledIdentifierMember member, Digest in, View view) {
        var note = Note.newBuilder()
                       .setEpoch(1)
                       .setEndpoint("0")
                       .setIdentifier(member.getIdentifier().getIdentifier().toIdent())
                       .setMask(ByteString.copyFrom(Node.createInitialMask(view.getContext()).toByteArray()))
                       .setCurrentView(in.toDigeste())
                       .build();
        return SignedNote.newBuilder().setNote(note).setSignature(member.sign(note.toByteString()).toSig()).build();
    }

    private List<View> formed(int members) {
        var views = new ArrayList<View>();
        for (int i = 0; i < members; i++) {
            var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
            DynamicContext<Participant> context = DynamicContext.<Participant>newBuilder()
                                                                .setBias(3)
                                                                .setpByz(0.1)
                                                                .setCardinality(4)
                                                                .build();
            var comms = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder(), executor);
            views.add(new View(context, member, "0", EventValidation.NONE, Verifiers.from(kerl), comms,
                               Parameters.newBuilder().setQuietTime(Duration.ZERO).build(), ALGO, null));
        }
        all.addAll(views);
        for (var view : views) {
            view.viewManagement.start(CompletableFuture.completedFuture(null), false);
            view.started.set(true);
            view.getContext().rebalance(members);
            view.getContext().activate(view.getNode());
        }
        for (var view : views) {
            for (var other : views) {
                if (other != view) {
                    view.getContext().activate(view.new Participant(other.getNode().getNote()));
                }
            }
            view.viewManagement.setDiadem(
            HexBloom.construct(members, view.getContext().allMembers().map(Participant::getId), view.bootstrapView(),
                               2));
            view.introduced();
        }
        for (var view : views) {
            var listed = views.stream()
                              .filter(v -> view.viewManagement.isObserver(v.getNode().getId()))
                              .map(v -> new Observing(v.getNode().getId(), view.lastEstablishment(v.getNode().getId()), v.run()))
                              .sorted(Comparator.comparing(Observing::id))
                              .toList();
            var origin = DigestAlgorithm.DEFAULT.getOrigin();
            view.viewManagement.chained = new Binding.Chained(origin, 0, origin, listed);
        }
        views.forEach(View::reset);
        for (var view : views) {
            for (var other : views) {
                if (other != view) {
                    view.addToView(other.getNode().getNote());
                }
            }
        }
        return views;
    }
}
