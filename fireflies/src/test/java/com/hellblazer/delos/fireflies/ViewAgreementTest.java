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
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.HexBloom;
import com.hellblazer.delos.fireflies.View.Node;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.proto.*;
import com.hellblazer.delos.membership.RoundScheduler;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EstablishmentSeal;
import com.hellblazer.delos.stereotomy.EventValidation;
import com.hellblazer.delos.stereotomy.FirstSight;
import com.hellblazer.delos.stereotomy.KnownKeys;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The members of a view install the same next view. The views here are formed by hand, and the test carries what they
 * send, so that it decides who has seen what.
 */
public class ViewAgreementTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;

    private final List<View>      all    = new ArrayList<>();
    private final List<SignedNote> joining = new ArrayList<>();
    private final String          prefix = UUID.randomUUID().toString();
    private final Map<Digest, ControlledIdentifierMember> members = new HashMap<>();
    /** The logs that each view keeps, if they do not share one */
    private final Map<View, KnownKeys> known  = new HashMap<>();
    /** The tests count rounds */
    private Duration rebuttalTime = Duration.ZERO;
    private       boolean         apart;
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

    /** The other members take a join from gossip only with a note for the view, so the observers must not take another */
    @Test
    public void aJoinWithTheNoteOfAnotherViewIsRefused() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var joiner = member();
        var join = Join.newBuilder()
                       .setView(views.getFirst().currentView().toDigeste())
                       .setNote(note(joiner, ALGO.digest("another view"), views.getFirst()))
                       .build();

        var asked = new Joining();
        observers.getFirst().viewManagement.join(join, joiner.getId(), asked, 0);
        assertEquals(Status.Code.OUT_OF_RANGE, Status.fromThrowable(asked.failure).getCode());
        var refused = assertThrows(StatusRuntimeException.class, () -> observers.get(1).viewManagement.enjoin(join,
                                                                                                              observers.getFirst()
                                                                                                                       .getNode()
                                                                                                                       .getId()));
        assertEquals(Status.Code.OUT_OF_RANGE, refused.getStatus().getCode());
        assertEquals(0, observers.getFirst().viewManagement.joins().size());
        assertEquals(0, observers.get(1).viewManagement.joins().size());
    }

    /** A join that came after the vote is not kept for the next view, where only some would have it. It is told to retry */
    @Test
    public void aJoinThatCameTooLateIsRefusedWithTheView() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var inTime = joinOf(member(), views.getFirst());
        views.forEach(v -> assertTrue(v.addJoin(inTime.getNote())));
        views.forEach(this::vote);
        var late = member();
        var asked = new Joining();
        observers.getFirst().viewManagement.join(joinOf(late, views.getFirst()), late.getId(), asked, 0);
        assertNull(asked.failure);

        deliver(observers, views);
        views.forEach(View::finalizeViewChange);

        assertEquals(9, onlyView(views));
        views.forEach(v -> assertEquals(Set.of(), v.viewManagement.joins(), "a join of the view before is left"));
        assertEquals(Status.Code.OUT_OF_RANGE, Status.fromThrowable(asked.failure).getCode());
    }

    /** The votes can come before the note of the joiner, which then follows by gossip */
    @Test
    public void aMemberWithoutTheNoteOfAJoinerInstallsTheSameView() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var late = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        var joiner = member();
        var join = joinOf(joiner, views.getFirst());
        views.stream().filter(v -> v != late).forEach(v -> assertTrue(v.addJoin(join.getNote())));
        views.stream().filter(v -> v != late).forEach(this::vote);
        deliver(observers, views);
        views.forEach(View::finalizeViewChange);

        assertEquals(9, onlyView(views));
        var observing = views.getFirst().viewManagement.observers();
        views.forEach(v -> assertEquals(observing, v.viewManagement.observers()));
        var member = late.getContext().getMember(joiner.getId());
        assertNull(member.getNote());
        assertTrue(late.getContext().isActive(member));
        assertEquals(joiner.getIdentifier().getIdentifier(), member.getIdentifier());
        var signed = ByteString.copyFromUtf8("signed by the joiner");
        assertTrue(member.verify(joiner.sign(signed), signed));

        // It cannot be reached from here, which says nothing of it
        for (int ring = 0; ring < late.getContext().getRingCount(); ring++) {
            late.accuse(member, ring, new IllegalStateException("no endpoint"));
        }
        assertFalse(member.isAccused());
        assertFalse(late.awaitsRebuttal(member));

        var note = new NoteWrapper(note(joiner, late.currentView(), late), ALGO);
        assertTrue(late.addToView(note));
        assertSame(note, member.getNote());
        assertEquals("0", member.endpoint());
        assertEquals(9, onlyView(views));
    }

    /** Those that have installed the view do not gossip with it any more, so the join may never come */
    @Test
    public void aMemberThatHasOnlyTheVotesInstallsTheView() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var observer = observers.getFirst();
        var other = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        var join = joinOf(member(), views.getFirst());
        var informed = views.stream().filter(v -> v != other && v != observer).toList();
        informed.forEach(v -> assertTrue(v.addJoin(join.getNote())));
        informed.forEach(this::vote);
        deliver(observers.subList(1, observers.size()), views);
        informed.forEach(View::finalizeViewChange);
        assertEquals(9, onlyView(informed));

        for (var v : List.of(other, observer)) {
            assertEquals(8, v.getContext().size());
            v.viewManagement.maybeViewChange();
            assertNull(voteOf(v), "a vote for no change");
            for (int i = 0; i < 300 && v.getContext().size() == 8; i++) {
                v.tick();
            }
        }
        assertEquals(9, onlyView(views));
    }

    /** One member has three equal votes and installs. The others have two of them and another, and wait for the third */
    @Test
    public void aMemberWaitsForAVoteThatMayDecide() {
        var views = formed(8, 0.1);
        var o = observers(views);
        assertEquals(4, o.size());
        split(views, o);

        observe(o.get(2), o.get(0), o.get(1));
        observe(o.get(0), o.get(1), o.get(3));
        observe(o.get(1), o.get(0), o.get(3));
        observe(o.get(3), o.get(0), o.get(1));
        var third = vote(o.get(2));
        o.forEach(View::finalizeViewChange);
        assertEquals(9, o.get(2).getContext().size());
        for (var v : List.of(o.get(0), o.get(1), o.get(3))) {
            assertEquals(8, v.getContext().size());
            assertTrue(v.hasOngoingViewChange(), "gave the votes up");
            assertTrue(v.add(third));
            v.finalizeViewChange();
        }
        assertEquals(9, onlyView(o));
    }

    /** One installs on three votes, and the others never get the third. They vote again, for the view it may have installed */
    @Test
    public void theNextVoteIsForTheViewThatAnotherMayHaveInstalled() {
        var views = formed(8, 0.1);
        var o = observers(views);
        split(views, o);
        observe(o.get(2), o.get(0), o.get(1));
        observe(o.get(0), o.get(1), o.get(3));
        observe(o.get(1), o.get(0), o.get(3));
        observe(o.get(3), o.get(0), o.get(1));
        var third = vote(o.get(2));
        o.get(2).finalizeViewChange();
        assertEquals(9, o.get(2).getContext().size());

        var rest = List.of(o.get(0), o.get(1), o.get(3));
        var more = joinOf(member(), o.getFirst()).getNote();
        rest.forEach(v -> assertTrue(v.addJoin(more)));
        var votes = rest.stream().map(this::voteAgain).toList();
        votes.forEach(v -> assertEquals(third.getChange().getJoinsList(), v.getChange().getJoinsList()));

        // The third vote of the first attempt still counts, and so do three of the second
        assertTrue(o.getFirst().add(third));
        o.getFirst().finalizeViewChange();
        assertEquals(9, o.getFirst().getContext().size());
        for (var v : List.of(o.get(1), o.get(3))) {
            votes.forEach(v::add);
            v.finalizeViewChange();
        }
        assertEquals(9, onlyView(o));
    }

    /** One installs with the vote of an observer that then dies. The others shun that one before its vote has reached them */
    @Test
    public void theVoteOfAnObserverThatIsShunnedSinceStillCounts() {
        var views = formed(8, 0.1);
        var o = observers(views);
        split(views, o);
        var dead = o.get(2);
        var last = vote(dead);
        var others = List.of(vote(o.get(0)), vote(o.get(3)));
        observe(o.get(0), o.get(1), dead);
        o.get(0).finalizeViewChange();
        assertEquals(9, o.get(0).getContext().size());

        var rest = views.stream().filter(v -> v != dead && v != o.get(0)).toList();
        rest.forEach(v -> assertTrue(v.shun(dead.getNode().getId()).join()));
        rest.forEach(v -> assertEquals(o, observers(List.of(v), views), "another observer in its place"));
        var two = o.get(1);
        others.forEach(v -> assertTrue(two.add(v)));
        assertEquals(last.getChange().getJoinsList(), voteAgain(two).getChange().getJoinsList());
        assertTrue(two.add(last));
        two.finalizeViewChange();
        assertEquals(o.get(0).currentView(), two.currentView());
    }

    /** With two of four gone the others could not vote for any view */
    @Test
    public void observersAreReplacedWhenTooManyAreLost() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var view = views.stream().filter(v -> !o.contains(v)).findFirst().orElseThrow();
        assertTrue(view.shun(o.get(0).getNode().getId()).join());
        assertEquals(o, observers(List.of(view), views));
        assertTrue(view.shun(o.get(1).getNode().getId()).join());
        var now = observers(List.of(view), views);
        assertEquals(4, now.size());
        assertFalse(now.contains(o.get(0)));
        assertFalse(now.contains(o.get(1)));
    }

    /** They would refuse the votes of each other for good otherwise */
    @Test
    public void theObserversDoNotDependOnTheOrderInWhichMembersAreShunned() {
        for (int a = 0; a < 8; a++) {
            for (int b = a + 1; b < 8; b++) {
                for (int c = b + 1; c < 8; c++) {
                    var views = formed(8, 0.1);
                    var dead = List.of(views.get(a), views.get(b), views.get(c));
                    var alive = views.stream().filter(v -> !dead.contains(v)).toList();
                    for (int i = 0; i < alive.size(); i++) {
                        for (int j = 0; j < 3; j++) {
                            var next = dead.get(i < 3 ? (i + j) % 3 : (i + 3 - j) % 3);
                            assertTrue(alive.get(i).shun(next.getNode().getId()).join());
                        }
                    }
                    var expected = observers(List.of(alive.getFirst()), views);
                    alive.forEach(v -> assertEquals(expected, observers(List.of(v), views)));
                }
            }
        }
    }

    /** Two observers have shunned a member that the other two have not. Each would vote for what it knows for ever */
    @Test
    public void observersThatHaveShunnedDifferentMembersAgree() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var shunned = views.stream().filter(v -> !o.contains(v)).findFirst().orElseThrow();
        assertTrue(o.get(0).shun(shunned.getNode().getId()).join());
        assertTrue(o.get(1).shun(shunned.getNode().getId()).join());
        var join = joinOf(member(), views.getFirst()).getNote();
        o.forEach(v -> assertTrue(v.addJoin(join)));
        var votes = o.stream().map(this::vote).toList();
        assertEquals(2, votes.stream().map(v -> v.getChange().getLeavesCount()).distinct().count());
        o.forEach(v -> votes.forEach(v::add));

        var again = o.stream().map(this::voteAgain).toList();
        o.forEach(v -> again.forEach(v::add));
        o.forEach(View::finalizeViewChange);
        assertEquals(9, onlyView(o), "one joins, and the one that only two have shunned stays");
        o.forEach(v -> assertTrue(v.getContext().isMember(new NoteWrapper(join, ALGO).getId())));
    }

    /** No change is made with fewer votes than one view takes, or a faulty observer could help another to it */
    @Test
    public void aChangeThatTooFewVoteForIsNotTakenOver() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var notes = o.stream().map(v -> joinOf(member(), views.getFirst()).getNote()).toList();
        for (int i = 0; i < o.size(); i++) {
            assertTrue(o.get(i).addJoin(notes.get(i / 2)));
        }
        var votes = o.stream().map(this::vote).toList();
        o.forEach(v -> votes.forEach(v::add));
        for (int i = 0; i < o.size(); i++) {
            assertEquals(votes.get(i).getChange().getJoinsList(), voteAgain(o.get(i)).getChange().getJoinsList());
        }
    }

    /** No ballot can win with the vote that is missing, but three know of the first joiner when it is counted */
    @Test
    public void aMemberWaitsForAVoteBeforeItVotesAgain() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var one = joinOf(member(), views.getFirst()).getNote();
        var two = joinOf(member(), views.getFirst()).getNote();
        var three = joinOf(member(), views.getFirst()).getNote();
        assertTrue(o.get(0).addJoin(one));
        assertTrue(o.get(1).addJoin(one));
        assertTrue(o.get(1).addJoin(two));
        assertTrue(o.get(2).addJoin(three));
        assertTrue(o.get(3).addJoin(one));
        var view = o.get(0);
        var before = vote(view);
        observe(view, o.get(1), o.get(2));

        view.finalizeViewChange();
        view.finalizeViewChange();
        assertEquals(before.getChange().getAttempt(), view.viewManagement.votedIn(), "gave its vote up at once");
        observe(view, o.get(3));
        assertEquals(List.of(new NoteWrapper(one, ALGO).getId().toDigeste()),
                     voteAgain(view).getChange().getJoinsList());
    }

    /** Two votes of the first attempt and one of the second, all for the same view, are no majority of either */
    @Test
    public void votesOfTwoAttemptsAreNotCountedTogether() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var one = joinOf(member(), views.getFirst()).getNote();
        var two = joinOf(member(), views.getFirst()).getNote();
        o.subList(0, 2).forEach(v -> assertTrue(v.addJoin(one)));
        o.subList(2, 4).forEach(v -> assertTrue(v.addJoin(two)));
        o.forEach(this::vote);
        var other = views.stream().filter(v -> !o.contains(v)).findFirst().orElseThrow();
        observe(other, o.get(0), o.get(1), o.get(3));

        var third = o.get(2);
        var first = vote(third);
        observe(third, o.get(0), o.get(1), o.get(3));
        third.finalizeViewChange();
        var again = signed(third, first.getChange()
                                       .toBuilder()
                                       .clearJoins()
                                       .addAllJoins(vote(o.getFirst()).getChange().getJoinsList())
                                       .setAttempt(1)
                                       .build());
        assertTrue(other.add(again));
        other.finalizeViewChange();
        assertEquals(8, other.getContext().size());
    }

    /** Else one faulty observer could vote ahead of all others, in any number of attempts */
    @Test
    public void aVoteIsTakenOnlyAfterAMajorityOfTheAttemptBefore() {
        var views = formed(8, 0.1);
        var o = observers(views);
        split(views, o);
        var view = o.getFirst();
        var vote = vote(o.get(1)).getChange();
        var next = signed(o.get(1), vote.toBuilder().setAttempt(1).build());
        assertFalse(view.add(signed(o.get(1), vote.toBuilder().setAttempt(-1).build())));
        assertFalse(view.add(signed(o.get(1), vote.toBuilder().setAttempt(Integer.MAX_VALUE).build())));
        assertFalse(view.add(next));
        observe(view, o.get(1), o.get(3));
        assertTrue(view.add(next));
        assertFalse(view.add(signed(o.get(1), vote.toBuilder().setAttempt(3).build())));

        var other = vote(o.get(3)).getChange().toBuilder().setObserver(vote.getObserver()).build();
        assertFalse(view.add(signed(o.get(1), other)), "a second vote in one attempt");
    }

    /** The votes, and the join, may come long after the first of them */
    @Test
    public void aMemberThatGetsTheVotesOneByOneInstallsTheView() {
        for (var withJoin : List.of(true, false)) {
            var views = formed(8, 0.1);
            var observers = observers(views);
            var other = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
            var join = joinOf(member(), views.getFirst()).getNote();
            var informed = views.stream().filter(v -> v != other).toList();
            informed.forEach(v -> assertTrue(v.addJoin(join)));
            var votes = observers.stream().map(this::vote).toList();
            other.scheduleViewChange();
            for (var vote : votes) {
                other.add(vote); // the last one is too late
                for (int i = 0; i < 300; i++) {
                    other.tick();
                }
                if (withJoin) {
                    other.addJoin(join);
                }
            }
            assertEquals(9, other.getContext().size(), "with the join: " + withJoin);
        }
    }

    /** It may be of a note that the member has replaced, and then nobody else has it, nor does the member answer it */
    @Test
    public void anAccusationOfAMemberWithoutANoteIsNotTaken() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var late = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        var joiner = member();
        var join = joinOf(joiner, views.getFirst()).getNote();
        views.stream().filter(v -> v != late).forEach(v -> assertTrue(v.addJoin(join)));
        views.stream().filter(v -> v != late).forEach(this::vote);
        deliver(observers, views);
        views.forEach(View::finalizeViewChange);
        assertEquals(9, onlyView(views));

        var accused = late.getContext().getMember(joiner.getId());
        assertNull(accused.getNote());
        assertTrue(late.exchange(accused, 0).isDone(), "connects to a member of which it does not know where it is");
        var tried = 0;
        for (int ring = 0; ring < late.getContext().getRingCount(); ring++) {
            var id = late.getContext().predecessor(ring, accused, _ -> true).getId();
            var accuser = views.stream().filter(v -> v.getNode().getId().equals(id)).findFirst().orElseThrow();
            var target = accuser.getContext().getMember(joiner.getId());
            if (accuser == late || target.isDisabled(ring)) {
                continue;
            }
            assertFalse(late.add(accuser.getNode().accuse(target, ring)));
            tried++;
        }
        assertTrue(tried > 0);
        assertFalse(accused.isAccused());
        assertFalse(late.awaitsRebuttal(accused));
    }

    /** An observer that is silent does not keep the others from another vote */
    @Test
    public void aMemberDoesNotWaitForever() {
        var views = formed(8, 0.1);
        var o = observers(views);
        split(views, o);
        observe(o.get(0), o.get(1), o.get(3));
        for (int i = 0; i < View.MAX_UNDECIDED; i++) {
            o.getFirst().finalizeViewChange();
            assertTrue(o.getFirst().hasOngoingViewChange());
        }
        o.getFirst().finalizeViewChange();
        assertFalse(o.getFirst().hasOngoingViewChange());
        assertEquals(8, o.getFirst().getContext().size());
    }

    /** Else all wait for the note of one that never comes, and by then the others may be in the next view */
    @Test
    public void aJoinerIsGivenTheNotesOfThoseThatJoinWithIt() throws Exception {
        var views = formed(12, 0.1);
        var observers = observers(views);
        var joiner = member();
        var other = member();
        var join = joinOf(joiner, views.getFirst());
        var asked = new Joining();
        observers.getFirst().viewManagement.join(join, joiner.getId(), asked, 0);
        var another = joinOf(other, views.getFirst());
        for (var v : views) {
            v.addJoin(join.getNote());
            v.addJoin(another.getNote());
        }
        views.forEach(this::vote);
        deliver(observers, views);
        views.forEach(View::finalizeViewChange);
        assertEquals(14, onlyView(views));
        assertNotNull(asked.gateway);
        var ids = asked.gateway.getInitialSeedSetList()
                               .stream()
                               .map(n -> new NoteWrapper(n, ALGO).getId())
                               .collect(Collectors.toSet());
        assertTrue(ids.contains(other.getId()));
    }

    /** The view grows, and with it the number of rings. Members accuse each other on the new ones too */
    @Test
    public void accusationsAreTakenOnTheRingsOfALargerView() {
        var views = formed(36, 0.2);
        var view = views.getFirst();
        var before = view.getContext().getRingCount();
        var joining = new ArrayList<Digest>();
        for (int i = 0; i < 4; i++) {
            var joiner = member();
            joining.add(joiner.getId());
            var note = joinOf(joiner, view).getNote();
            views.forEach(v -> assertTrue(v.addJoin(note)));
        }
        Collections.sort(joining);
        var ballot = new ViewManagement.Ballot(view.currentView(), List.of(), joining, ALGO);
        views.forEach(v -> v.viewManagement.installCore(ballot));
        exchange(views);
        assertTrue(view.getContext().getRingCount() > before, "no more rings than before");

        var taken = 0;
        for (int ring = before; ring < view.getContext().getRingCount(); ring++) {
            for (var accused : views.subList(1, views.size())) {
                assertFalse(view.getContext().getMember(accused.getNode().getId()).isAccusedOn(ring));
                if (accused.getNode().isDisabled(ring)) {
                    continue;
                }
                var id = view.getContext().predecessor(ring, accused.getNode(), _ -> true).getId();
                var accuser = views.stream().filter(v -> v.getNode().getId().equals(id)).findFirst().orElse(null);
                if (accuser == null || accuser == view) {
                    continue;
                }
                var target = view.getContext().getMember(accused.getNode().getId());
                assertTrue(view.add(accuser.getNode().accuse(target, ring)));
                assertTrue(target.isAccusedOn(ring));
                target.invalidateAccusationOnRing(ring);
                assertFalse(target.isAccusedOn(ring));
                taken++;
            }
        }
        assertTrue(taken > 0);
    }

    /** Its mask is for the rings of the view before */
    @Test
    public void theNoteOfAJoinIsTakenInALargerView() {
        var views = formed(36, 0.2);
        var late = views.getFirst();
        var before = late.getContext().majority();
        var joins = IntStream.range(0, 4).mapToObj(_ -> joinOf(member(), late).getNote()).toList();
        views.stream().filter(v -> v != late).forEach(v -> joins.forEach(j -> assertTrue(v.addJoin(j))));
        var ids = joins.stream().map(j -> new NoteWrapper(j, ALGO).getId()).sorted().toList();
        var ballot = new ViewManagement.Ballot(late.currentView(), List.of(), ids, ALGO);
        views.forEach(v -> v.viewManagement.installCore(ballot));
        exchange(views);
        assertTrue(late.getContext().majority() > before, "the masks are good for both views");
        ids.forEach(id -> assertNull(late.getContext().getMember(id).getNote()));

        assertTrue(updates(views, late, _ -> State.newBuilder().setUpdate(Update.newBuilder().addAllNotes(joins))));
        ids.forEach(id -> assertNotNull(late.getContext().getMember(id).getNote()));
    }

    /** What was signed with keys that are not known here yet does not show that it is forged */
    @Test
    public void aMemberTellsWhichKeysItKnowsOfAnother() throws Exception {
        apart = true;
        var views = formed(4, 0.1);
        var view = views.getFirst();
        var other = views.get(1);
        var member = view.getContext().getMember(other.getNode().getId());
        var message = ByteString.copyFromUtf8("signed");
        assertTrue(member.isMadeWithKnownKeys(other.getNode().sign(message)));
        rotate(other, () -> true);
        var signature = other.getNode().sign(message);
        assertFalse(member.isMadeWithKnownKeys(signature));
        learn(view, other);
        assertTrue(member.isMadeWithKnownKeys(signature));
        assertTrue(member.verify(signature, message));
    }

    /** So that a member that accuses without reason cannot go on with it */
    @Test
    public void anAccusedMemberDisablesTheRingOfItsAccuser() {
        var views = formed(8, 0.1);
        var accused = views.getFirst();
        var rebutted = 0;
        for (int i = 0; i < 100; i++) {
            var ring = i % accused.getContext().getRingCount();
            if (accused.getNode().isDisabled(ring)) {
                continue;
            }
            var id = accused.getContext().predecessor(ring, accused.getNode(), _ -> true).getId();
            var accuser = views.stream().filter(v -> v.getNode().getId().equals(id)).findFirst().orElseThrow();
            accuser.addToView(accused.getNode().getNote());
            var epoch = accused.getNode().getEpoch();
            accused.add(accuser.getNode().accuse(accuser.getContext().getMember(accused.getNode().getId()), ring));
            assertEquals(epoch + 1, accused.getNode().getEpoch());
            assertTrue(accused.getNode().isDisabled(ring));
            assertTrue(View.isValidMask(accused.getNode().getNote().getMask(), accused.getContext()));
            assertFalse(accused.getNode().isAccused());
            rebutted++;
        }
        assertTrue(rebutted > 10);
    }

    /** So that as many faulty watchers as there can be are shut out after one answer to each */
    @Test
    public void theRingsOfEarlierAccusersStayDisabled() {
        var views = formed(20, 0.25);
        var accused = views.getFirst();
        var tolerance = accused.getContext().toleranceLevel();
        assertTrue(tolerance > 1, "only one ring can be disabled");
        for (int i = 0; i < 20; i++) {
            var faulty = IntStream.range(0, accused.getContext().getRingCount()).boxed().collect(Collectors.toList());
            Collections.shuffle(faulty);
            var answers = 0;
            while (true) {
                var ring = faulty.subList(0, tolerance).stream().filter(r -> !accused.getNode().isDisabled(r)).findAny();
                if (ring.isEmpty()) {
                    break;
                }
                accuse(views, accused, ring.get());
                assertTrue(++answers <= tolerance, "accused again on one of: " + faulty.subList(0, tolerance));
            }
            assertTrue(View.isValidMask(accused.getNode().getNote().getMask(), accused.getContext()));
        }
    }

    private void accuse(List<View> views, View accused, int ring) {
        var id = accused.getContext().predecessor(ring, accused.getNode(), _ -> true).getId();
        var accuser = views.stream().filter(v -> v.getNode().getId().equals(id)).findFirst().orElseThrow();
        accuser.addToView(accused.getNode().getNote());
        accused.add(accuser.getNode().accuse(accuser.getContext().getMember(accused.getNode().getId()), ring));
    }

    /** A member whose time was over in the moment it rebut has all of its time for the next accusation */
    @Test
    public void aTimerOfAnAccusationThatWasRebutDoesNotCountForTheNext() {
        var timers = new ArrayList<Runnable>();
        var views = formed(8, 0.1, () -> new RoundScheduler("test", 1) {
            @Override
            public Timer schedule(Runnable action, long delayRounds) {
                timers.add(action);
                return super.schedule(action, delayRounds);
            }
        });
        var view = views.getFirst();
        var accused = views.get(1);
        var member = view.getContext().getMember(accused.getNode().getId());
        accuse(views, view, member);
        assertTrue(view.awaitsRebuttal(member));
        var first = timers.getLast();

        accused.getNode().nextNote();
        assertTrue(view.addToView(accused.getNode().getNote()));
        assertFalse(view.awaitsRebuttal(member));
        accuse(views, view, member);
        assertTrue(view.awaitsRebuttal(member));
        var second = timers.getLast();
        assertNotSame(first, second);

        first.run();
        assertTrue(view.awaitsRebuttal(member), "the time to rebut was cut short");
        assertTrue(view.getContext().isActive(member));

        second.run();
        assertFalse(view.getContext().isActive(member));
    }

    /** The accused does not take it from those that hold it, so they must not wait for an answer */
    @Test
    public void anAccusationEndsWithTheKeysOfTheAccuser() throws Exception {
        apart = true;
        var timers = new ArrayList<Runnable>();
        var views = formed(8, 0.1, () -> new RoundScheduler("test", 1) {
            @Override
            public Timer schedule(Runnable action, long delayRounds) {
                timers.add(action);
                return super.schedule(action, delayRounds);
            }
        });
        var view = views.getFirst();
        var accused = views.get(1);
        var member = view.getContext().getMember(accused.getNode().getId());
        accuse(views, view, member);
        var timer = timers.getLast();
        var before = member.getAccusations().findFirst().orElseThrow();
        var ring = before.getRingNumber();
        var accuser = views.stream()
                           .filter(v -> v.getNode().getId().equals(before.getAccuser()))
                           .findFirst()
                           .orElseThrow();
        var held = accuser.getContext().getMember(accused.getNode().getId());
        accuser.accuse(held, ring, new IllegalStateException("test"));
        assertTrue(held.isAccusedOn(ring));
        var first = held.getAccusation(ring);
        rotate(accuser, () -> held.getAccusation(ring) != first);
        assertTrue(accuser.awaitsRebuttal(held));

        // the accused knows of the rotation first
        learn(accused, accuser);
        var epoch = accused.getNode().getEpoch();
        accused.add(before);
        assertEquals(epoch, accused.getNode().getEpoch());

        // then the view, by the note
        assertFalse(view.add(held.getAccusation(ring)));
        learn(view, accuser);
        assertTrue(view.addToView(accuser.getNode().getNote()));
        assertFalse(member.isAccused());
        assertFalse(view.awaitsRebuttal(member));
        timer.run();
        assertTrue(view.getContext().isActive(member));

        // what the accuser said again counts with both
        assertTrue(view.add(held.getAccusation(ring)));
        assertTrue(view.awaitsRebuttal(member));
        accused.add(held.getAccusation(ring));
        assertEquals(epoch + 1, accused.getNode().getEpoch());
    }

    /** The rotation can be known before there is a note with the new keys */
    @Test
    public void aMemberIsNotShunnedByAnAccusationWithReplacedKeys() throws Exception {
        apart = true;
        var timers = new ArrayList<Runnable>();
        var views = formed(8, 0.1, () -> new RoundScheduler("test", 1) {
            @Override
            public Timer schedule(Runnable action, long delayRounds) {
                timers.add(action);
                return super.schedule(action, delayRounds);
            }
        });
        var view = views.getFirst();
        var member = view.getContext().getMember(views.get(1).getNode().getId());
        accuse(views, view, member);
        var timer = timers.getLast();
        var by = member.getAccusations().findFirst().orElseThrow().getAccuser();
        var accuser = views.stream().filter(v -> v.getNode().getId().equals(by)).findFirst().orElseThrow();
        rotate(accuser, () -> true);
        learn(view, accuser);
        assertTrue(view.awaitsRebuttal(member));

        timer.run();
        assertTrue(view.getContext().isActive(member));
        assertFalse(member.isAccused());
        assertFalse(view.awaitsRebuttal(member));
    }

    /** The epochs start again with new keys, so the epoch does not tell the two notes apart */
    @Test
    public void anAccusationOfANoteWithOtherKeysIsNotTaken() throws Exception {
        apart = true;
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var accused = views.get(1);
        var member = view.getContext().getMember(accused.getNode().getId());
        accuse(views, view, member);
        var before = member.getAccusations().findFirst().orElseThrow();
        rotate(accused, () -> true);
        while (accused.getNode().getEpoch() < before.getEpoch()) {
            accused.getNode().nextNote();
        }
        learn(view, accused);
        assertTrue(view.addToView(accused.getNode().getNote()));
        assertEquals(before.getEpoch(), member.getEpoch());
        if (!member.isDisabled(before.getRingNumber())) {
            assertFalse(view.add(before));
        }
        member.addAccusation(before); // the note came after the accusation was checked
        assertFalse(member.isAccused());
        var accuser = views.stream()
                           .filter(v -> v.getNode().getId().equals(before.getAccuser()))
                           .findFirst()
                           .orElseThrow();
        for (int ring = 0; ring < view.getContext().getRingCount(); ring++) {
            // by the right accuser, but of the note that it still has
            if (!member.isDisabled(ring) && view.getContext()
                                                .predecessor(ring, member, _ -> true)
                                                .equals(accuser.getNode())) {
                assertFalse(view.add(accuser.getNode()
                                            .accuse(accuser.getContext().getMember(member.getId()), ring)));
            }
        }
        assertFalse(member.isAccused());
    }

    /** What was voted with the keys before stays until the observer has said it again, or something else */
    @Test
    public void anObserverVotesAgainWithItsNewKeys() throws Exception {
        apart = true;
        var views = formed(8, 0.1);
        var o = observers(views);
        split(views, o);
        var view = o.getFirst();
        var observer = o.get(1);
        var first = vote(observer);
        var other = signed(observer, vote(o.get(3)).getChange()
                                                   .toBuilder()
                                                   .setObserver(first.getChange().getObserver())
                                                   .build());
        assertNotEquals(first.getChange(), other.getChange());
        assertTrue(view.add(other), "the thief of the key was first here");
        assertFalse(view.add(first));

        rotate(observer, () -> !voteOf(observer).equals(first));
        var again = voteOf(observer);
        assertEquals(first.getChange(), again.getChange());
        assertFalse(view.add(again), "the rotation is not known here");
        learn(view, observer);
        assertTrue(view.addToView(observer.getNode().getNote()));
        assertEquals(other, view.observation(observer.getNode().getId()));
        assertTrue(view.add(again));
        assertEquals(again, view.observation(observer.getNode().getId()));

        assertFalse(view.add(other));
        assertFalse(view.add(first));
        assertFalse(view.add(signed(observer, other.getChange())), "a second vote in one attempt");
        assertEquals(again, view.observation(observer.getNode().getId()));
    }

    /** A member that has replaced its own keys is refused on the connections that it made before */
    @Test
    public void aMemberIsNotAccusedForRefusingReplacedKeys() {
        apart = true;
        var view = formed(8, 0.1).getFirst();
        var ring = accusable(view);
        var successor = view.getContext().successor(ring, view.getNode(), view.getContext()::isActive);
        var link = org.mockito.Mockito.mock(com.hellblazer.delos.fireflies.comm.gossip.Fireflies.class);
        org.mockito.Mockito.when(link.getMember()).thenReturn(successor);
        var refused = new io.grpc.StatusRuntimeException(io.grpc.Status.UNAUTHENTICATED);
        org.mockito.Mockito.when(link.gossip(org.mockito.ArgumentMatchers.any())).thenThrow(refused);

        view.gossip(link, ring, view.currentView());
        view.handleSRE("update", ring, successor, view.currentView(), refused);
        assertFalse(successor.isAccused());

        view.handleSRE("update", ring, successor, view.currentView(),
                       new io.grpc.StatusRuntimeException(io.grpc.Status.PERMISSION_DENIED));
        assertTrue(successor.isAccused());
    }

    /** It is there, and this node is asking for the rest of its log */
    @Test
    public void aMemberThatIsNotProvenYetIsNotAccused() {
        apart = true;
        var view = formed(8, 0.1).getFirst();
        var ring = accusable(view);
        var successor = view.getContext().successor(ring, view.getNode(), view.getContext()::isActive);
        var link = org.mockito.Mockito.mock(com.hellblazer.delos.fireflies.comm.gossip.Fireflies.class);
        org.mockito.Mockito.when(link.getMember()).thenReturn(successor);
        var unproven = io.grpc.Status.UNAVAILABLE.withCause(new javax.net.ssl.SSLHandshakeException("refused").initCause(
        new com.hellblazer.delos.cryptography.ssl.UnprovenException("not proven"))).asRuntimeException();
        org.mockito.Mockito.when(link.gossip(org.mockito.ArgumentMatchers.any())).thenThrow(unproven);

        view.gossip(link, ring, view.currentView());
        view.handleSRE("update", ring, successor, view.currentView(), unproven);
        assertFalse(successor.isAccused());

        view.handleSRE("update", ring, successor, view.currentView(), io.grpc.Status.UNAVAILABLE.asRuntimeException());
        assertTrue(successor.isAccused());
    }

    /** Whoever had the key can have made them */
    @Test
    public void aMemberSignsAgainOnlyWhatItHasSaidItself() throws Exception {
        apart = true;
        var views = formed(8, 0.1);
        var o = observers(views);
        split(views, o);
        var observer = o.get(1);
        var other = vote(o.get(3)).getChange()
                                  .toBuilder()
                                  .setObserver(observer.getNode().getId().toDigeste())
                                  .build();
        observe(observer, o.get(0), o.get(2), o.get(3));
        var own = vote(observer);
        var foreign = signed(observer, other.toBuilder().setAttempt(1).build());
        assertTrue(observer.add(foreign));
        assertEquals(foreign, voteOf(observer));

        var node = observer.getNode();
        var member = observer.getContext().getMember(o.get(0).getNode().getId());
        for (int ring = 0; ring < observer.getContext().getRingCount(); ring++) {
            assertFalse(observer.add(node.accuse(member, ring)));
        }
        assertFalse(member.isAccused());

        var lacking = Gossip.newBuilder()
                            .setObservations(ViewChangeGossip.newBuilder()
                                                             .setBff(new BloomFilter.DigestBloomFilter(1, 10,
                                                                                                       0.01).toBff()))
                            .build();
        rotate(observer, () -> !observer.updatesForDigests(lacking).getObservationsList().contains(own));
        assertEquals(foreign, voteOf(observer), "signed what it has not said");
        assertTrue(observer.updatesForDigests(lacking)
                           .getObservationsList()
                           .stream()
                           .anyMatch(v -> v.getChange().equals(own.getChange()) && !v.equals(own)));
    }

    /** One that calls again waits for the second call. The first may be of a connection that is gone */
    @Test
    public void aJoinerThatAsksAgainIsAnsweredOnItsLastCall() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var joiner = member();
        var join = joinOf(joiner, views.getFirst());
        views.forEach(v -> v.addJoin(join.getNote()));
        var first = new Joining();
        var second = new Joining();
        observers.getFirst().viewManagement.join(join, joiner.getId(), first, 0);
        observers.getFirst().viewManagement.join(join, joiner.getId(), second, 0);
        assertNotNull(first.failure);
        assertNull(second.failure);

        views.forEach(this::vote);
        deliver(observers, views);
        views.forEach(View::finalizeViewChange);

        assertEquals(9, onlyView(views));
        assertNull(first.gateway);
        assertNotNull(second.gateway);
    }

    /** It came in by the votes of others, and both its calls are open */
    @Test
    public void aMemberThatAsksToJoinIsAnswered() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var joiner = member();
        var join = joinOf(joiner, observer);
        var first = new Joining();
        var second = new Joining();
        observer.viewManagement.join(join, joiner.getId(), first, 0);
        observer.getContext().activate(observer.new Participant(new NoteWrapper(join.getNote(), ALGO)));
        observer.viewManagement.setDiadem(HexBloom.construct(9, observer.getContext().allMembers().map(Participant::getId),
                                                             observer.bootstrapView(), 2));
        observer.viewManagement.join(join.toBuilder().setView(observer.currentView().toDigeste()).build(),
                                     joiner.getId(), second, 0);
        assertNotNull(first.gateway);
        assertNotNull(second.gateway);
    }

    /** The join may have begun before the view was stopped */
    @Test
    public void aJoinerIsNotKeptByAViewThatHasStopped() {
        var observer = observers(formed(8, 0.1)).getFirst();
        var joiner = member();
        var join = joinOf(joiner, observer);
        var asked = new Joining();
        observer.started.set(false);
        observer.viewManagement.join(join, joiner.getId(), asked, 0);
        observer.started.set(true);
        assertNotNull(asked.failure);
        assertEquals(Status.Code.UNAVAILABLE, Status.fromThrowable(asked.failure).getCode());
    }

    @Test
    public void aJoinerIsToldThatTheViewStops() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var joiner = member();
        var asked = new Joining();
        observer.viewManagement.join(joinOf(joiner, observer), joiner.getId(), asked, 0);
        assertNull(asked.failure);
        observer.stop();
        assertEquals(Status.Code.UNAVAILABLE, Status.fromThrowable(asked.failure).getCode());
    }

    /** With fewer rings for each faulty member the observers cannot always agree */
    @Test
    public void aViewNeedsABiasOfThree() {
        var member = member();
        var comms = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder(), executor);
        for (int bias = 1; bias < 5; bias++) {
            DynamicContext<Participant> context = DynamicContext.<Participant>newBuilder()
                                                                .setBias(bias)
                                                                .setCardinality(8)
                                                                .build();
            if (bias < 3) {
                assertThrows(IllegalArgumentException.class, () -> view(context, member, comms));
            } else {
                view(context, member, comms);
            }
        }
    }

    private View view(DynamicContext<Participant> context, ControlledIdentifierMember member, Router comms) {
        return new View(context, member, "0", EventValidation.NONE, Verifiers.from(kerl), comms,
                        Parameters.newBuilder().build(), ALGO, null);
    }

    /** The wait after a join is counted in rounds, of which one of a timer has several */
    @Test
    public void theVoteFollowsAHundredRoundsAfterAJoin() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        observer.addJoin(joinOf(member(), observer).getNote());
        observer.viewManagement.initiateViewChange();
        assertFalse(observer.hasOngoingViewChange());
        for (int i = 0; i < 99; i++) {
            observer.tick();
        }
        assertFalse(observer.hasOngoingViewChange());
        for (int i = 0; i <= 2 * observer.getContext().timeToLive(); i++) {
            observer.tick();
        }
        assertTrue(observer.hasOngoingViewChange());
    }

    /** Each observer knows of another joiner, and no ballot ever wins. All votes are kept, so there are to be few */
    @Test
    public void observersWaitLongerWhenManyAttemptsFail() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        observers.forEach(o -> assertTrue(o.addJoin(joinOf(member(), o).getNote())));
        var waits = new ArrayList<Integer>();
        for (int attempt = 0; attempt < 8; attempt++) {
            deliver(observers, observers);
            var observer = observers.getFirst();
            var before = voteOf(observer);
            observer.finalizeViewChange();
            int ticks = 0;
            for (; voteOf(observer).equals(before) && ticks < 20_000; ticks++) {
                observer.tick();
            }
            waits.add(ticks);
            observers.stream().skip(1).forEach(this::voteAgain);
        }
        assertEquals(8, voteOf(observers.getFirst()).getChange().getAttempt());
        assertTrue(waits.get(0) * 2 > waits.get(2), "the first ones are not to wait longer: " + waits);
        assertTrue(waits.get(7) > waits.get(0) * 8, "the last ones are to wait longer: " + waits);
        assertEquals(observers.getFirst().roundsAfter(6), observers.getFirst().roundsAfter(1_000_000));
    }

    /** The votes that come while a member waits for longer are counted */
    @Test
    public void aMemberThatWaitsForLongerIsNotLate() {
        var observers = holdingBack(6);
        var waits = observers.getFirst();
        observers.stream().skip(1).forEach(o -> joining.forEach(o::addJoin));
        observers.stream().skip(1).map(this::voteAgain).toList().forEach(vote -> assertTrue(waits.add(vote)));
        var ticks = 0;
        for (; waits.getContext().size() == 8 && ticks < 20_000; ticks++) {
            waits.tick();
        }
        assertEquals(8 + observers.size(), waits.getContext().size());
        assertTrue(ticks <= 3 * waits.getContext().timeToLive(), "it took: " + ticks);
    }

    /** A member that waits for longer votes sooner when it hears of something that may help */
    @Test
    public void aMemberThatWaitsForLongerIsHastened() {
        var usual = ticksToVote(_ -> {
        });
        assertTrue(usual > 400, "it waits: " + usual);

        var ahead = ticksToVote(observers -> assertTrue(
        observers.getFirst().add(voteAgain(observers.get(1)))));
        assertTrue(ahead < 50, "the others are ahead: " + ahead);

        var gossip = ticksToVote(observers -> assertTrue(
        observers.getFirst().addJoin(joinOf(member(), observers.getFirst()).getNote())));
        assertTrue(gossip < 200, "a join came by gossip: " + gossip);

        var join = ticksToVote(observers -> {
            var joiner = member();
            observers.getFirst().viewManagement.join(joinOf(joiner, observers.getFirst()), joiner.getId(), new Joining(), 0);
        });
        assertTrue(join < 200, "a member asked to join: " + join);

        var enjoined = ticksToVote(observers -> {
            var joiner = member();
            observers.getFirst().viewManagement.enjoin(joinOf(joiner, observers.getFirst()),
                                                       observers.get(1).getNode().getId());
        });
        assertTrue(enjoined < 200, "another observer told of a join: " + enjoined);

        var shunned = ticksToVote(observers -> {
            var view = observers.getFirst();
            var other = view.getContext()
                            .allMembers()
                            .filter(m -> !view.viewManagement.observers().contains(m.getId()))
                            .findFirst()
                            .orElseThrow();
            assertTrue(view.shun(other.getId()).join());
        });
        assertTrue(shunned < 300, "a member is shunned: " + shunned);
    }

    /** What is heard never makes the wait longer */
    @Test
    public void aMemberIsNotHeldUpByWhatItHears() {
        var view = holdingBack(6).getFirst();
        var deadline = view.timers.get(View.SCHEDULED_VIEW_CHANGE).getDeadline();
        view.hasten(1_000);
        assertEquals(deadline, view.timers.get(View.SCHEDULED_VIEW_CHANGE).getDeadline());
        view.hasten(30);
        var sooner = view.timers.get(View.SCHEDULED_VIEW_CHANGE).getDeadline();
        assertTrue(sooner < deadline);
        view.hasten(1);
        assertTrue(view.timers.get(View.SCHEDULED_VIEW_CHANGE).getDeadline() < sooner);
    }

    /** @return the ticks until the first observer votes again, if this happens after many attempts have failed */
    private int ticksToVote(Consumer<List<View>> happens) {
        var observers = holdingBack(6);
        var waits = observers.getFirst();
        var before = voteOf(waits);
        happens.accept(observers);
        var ticks = 0;
        for (; voteOf(waits).equals(before) && ticks < 20_000; ticks++) {
            waits.tick();
        }
        return ticks;
    }

    /**
     * Each knows of another joiner, so no attempt succeeds
     *
     * @return the observers, the first of which has given up the attempt and waits to vote again
     */
    private List<View> holdingBack(int failed) {
        var observers = observers(formed(8, 0.1));
        joining.clear();
        observers.forEach(o -> {
            var note = joinOf(member(), o).getNote();
            assertTrue(o.addJoin(note));
            joining.add(note);
        });
        for (int attempt = 0; attempt < failed; attempt++) {
            deliver(observers, observers);
            observers.forEach(this::voteAgain);
        }
        deliver(observers, observers);
        var waits = observers.getFirst();
        for (int i = 0; i < 1_000 && waits.viewManagement.votedIn() >= 0; i++) {
            waits.tick(); // until its own timer has counted them
        }
        assertEquals(-1, waits.viewManagement.votedIn());
        return observers;
    }

    /** The vote of the member itself may be the one that decides */
    @Test
    public void theOwnVoteIsCounted() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var note = joinOf(member(), views.getFirst()).getNote();
        observers.forEach(o -> assertTrue(o.addJoin(note)));
        var last = observers.getFirst();
        observe(last, observers.get(1), observers.get(2));
        last.finalizeViewChange();
        assertEquals(8, last.getContext().size());
        vote(last);
        last.finalizeViewChange();
        assertEquals(9, last.getContext().size());
    }

    /** Votes are counted once. Those that win are found again if the view could not be installed */
    @Test
    public void votesAreCountedOnce() {
        var views = formed(8, 0.1);
        var o = observers(views);
        split(views, o);
        observe(o.get(0), o.get(1), o.get(3));
        assertFalse(o.getFirst().uncounted.isEmpty());
        o.getFirst().finalizeViewChange();
        assertTrue(o.getFirst().uncounted.isEmpty());
        assertFalse(o.getFirst().add(vote(o.get(1))));
        assertTrue(o.getFirst().uncounted.isEmpty(), "it had the vote");
        observe(o.get(0), o.get(2));
        o.getFirst().finalizeViewChange();
        assertEquals(9, o.getFirst().getContext().size());
    }

    /** The member takes the votes of an attempt only after those of the one before, so the first ones go first */
    @Test
    public void aMessageCarriesOnlySoManyVotes() {
        var views = formed(8, 0.1);
        views.forEach(v -> v.addJoin(joinOf(member(), v).getNote()));
        var votes = observers(views).stream().map(this::vote).toList();
        var size = votes.stream().mapToInt(SignedViewChange::getSerializedSize).max().orElseThrow();
        for (int fit = 1; fit < votes.size(); fit++) {
            assertEquals(votes.subList(0, fit), View.within(fit * size, votes.stream()));
        }
        assertEquals(votes.subList(0, 1), View.within(1, votes.stream()), "none would ever come");
    }

    private static List<Integer> attempts(List<SignedViewChange> votes) {
        return votes.stream().map(vote -> vote.getChange().getAttempt()).toList();
    }

    @Test
    public void theAnswerToGossipCarriesOnlySoManyVotes() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        for (int attempt = 0; attempt < 3; attempt++) {
            var change = ViewChange.newBuilder()
                                   .setObserver(view.getNode().getId().toDigeste())
                                   .setCurrent(view.currentView().toDigeste())
                                   .setLink(view.viewManagement.link().toDigeste())
                                   .setAttempt(attempt);
            for (int i = 0; i < 15_000; i++) {
                change.addJoins(ALGO.digest("joiner: " + i).toDigeste());
            }
            view.initiate(signed(view, change.build()));
        }
        var size = view.observation(view.getNode().getId()).getSerializedSize();
        assertTrue(size < View.MAX_VOTE_BYTES && 2 * size > View.MAX_VOTE_BYTES, "size: " + size);
        var id = view.getContext().predecessor(0, view.getNode(), _ -> true).getId();
        var asks = views.stream().filter(v -> v.getNode().getId().equals(id)).findFirst().orElseThrow();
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
        assertEquals(List.of(0), attempts(reply.getObservations().getUpdatesList()));
        var lacking = Gossip.newBuilder().setObservations(ViewChangeGossip.newBuilder().setBff(none)).build();
        assertEquals(List.of(0), attempts(view.updatesForDigests(lacking).getObservationsList()));
    }

    @Test
    public void aVoteThatIsCastIsCounted() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        assertTrue(observer.addJoin(joinOf(member(), observer).getNote()));
        vote(observer);
        observer.removeTimer(View.FINALIZE_VIEW_CHANGE);
        observer.viewManagement.initiateViewChange();
        assertTrue(observer.hasOngoingViewChange());
    }

    /** It may have waited for the votes of others when it became an observer */
    @Test
    public void anObserverThatWaitsForVotesGoesOnToVote() {
        var observer = observers(formed(8, 0.1)).getFirst();
        observer.removeTimer(View.SCHEDULED_VIEW_CHANGE);
        observer.finalizeViewChange();
        observer.removeTimer(View.FINALIZE_VIEW_CHANGE);
        assertTrue(observer.isViewChangeScheduledOrOngoing());
    }

    @Test
    public void aJoinerIsNotSentToAMemberThatIsGone() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var seed = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        var gone = observers.getFirst().getNode().getId();
        var joiner = member();
        var registration = Registration.newBuilder()
                                       .setView(seed.viewManagement.bootstrapView.toDigeste())
                                       .setNote(note(joiner, seed.viewManagement.bootstrapView, seed))
                                       .build();
        assertTrue(introduced(seed, registration, joiner).contains(gone));
        seed.getContext().offline(seed.getContext().getMember(gone));
        var introduced = introduced(seed, registration, joiner);
        assertFalse(introduced.isEmpty());
        assertFalse(introduced.contains(gone));
    }

    private static Set<Digest> introduced(View seed, Registration registration, ControlledIdentifierMember joiner) {
        return seed.viewManagement.seed(registration, joiner.getId())
                                  .getIntroductionsList()
                                  .stream()
                                  .map(sn -> new NoteWrapper(sn, ALGO).getId())
                                  .collect(Collectors.toSet());
    }

    /** It joined by the votes, and its note comes with its own gossip */
    @Test
    public void theNoteOfAMemberIsTakenWhenItGossips() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var late = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        var joiner = member();
        var join = joinOf(joiner, views.getFirst()).getNote();
        var before = late.currentView();
        views.stream().filter(v -> v != late).forEach(v -> assertTrue(v.addJoin(join)));
        views.stream().filter(v -> v != late).forEach(this::vote);
        deliver(observers, views);
        views.forEach(View::finalizeViewChange);
        assertNull(late.getContext().getMember(joiner.getId()).getNote());

        // one for the view before, with a later epoch than the next, stands until there is one for this view
        var member = late.getContext().getMember(joiner.getId());
        gossips(joiner, note(joiner, before, late, 7), late);
        assertEquals(before, member.getNote().currentView());

        gossips(joiner, note(joiner, late.currentView(), late), late);
        assertEquals(late.currentView(), member.getNote().currentView());

        // and does not come back
        var state = State.newBuilder()
                         .setUpdate(Update.newBuilder().addNotes(note(joiner, before, late, 9)));
        assertTrue(updates(views, late, _ -> state));
        assertEquals(late.currentView(), member.getNote().currentView());
    }

    /** Then its first note for the view never comes, and those that did not have its join could not accuse it */
    @Test
    public void aJoinerThatDiesAtOnceIsAccusedByAll() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var late = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        var joiner = member();
        var join = joinOf(joiner, views.getFirst()).getNote();
        views.stream().filter(v -> v != late).forEach(v -> assertTrue(v.addJoin(join)));
        views.stream().filter(v -> v != late).forEach(this::vote);
        deliver(observers, views);
        views.forEach(View::finalizeViewChange);
        assertEquals(9, onlyView(views));
        exchange(views);
        var dead = late.getContext().getMember(joiner.getId());
        assertNull(dead.getNote());

        var none = new BloomFilter.DigestBloomFilter(1, 10, 0.1).toBff();
        var lacking = Gossip.newBuilder().setNotes(NoteGossip.newBuilder().setBff(none)).build();
        assertTrue(updates(views, late, from -> State.newBuilder().setUpdate(from.updatesForDigests(lacking))));
        assertNotNull(dead.getNote());
        assertEquals("0", dead.endpoint());

        accuse(views, late, dead);
        assertTrue(late.awaitsRebuttal(dead));
    }

    /** The others still have nothing later of it */
    @Test
    public void theNoteOfAJoinIsPassedOnAfterAnotherViewToo() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var late = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        var joiner = member();
        var join = joinOf(joiner, views.getFirst()).getNote();
        views.stream().filter(v -> v != late).forEach(v -> assertTrue(v.addJoin(join)));
        views.stream().filter(v -> v != late).forEach(this::vote);
        deliver(observers, views);
        views.forEach(View::finalizeViewChange);
        exchange(views);

        var next = joinOf(member(), views.getFirst()).getNote();
        views.forEach(v -> assertTrue(v.addJoin(next)));
        views.forEach(this::vote);
        deliver(observers(views), views);
        views.forEach(View::finalizeViewChange);
        assertEquals(10, onlyView(views));
        exchange(views);
        var dead = late.getContext().getMember(joiner.getId());
        assertNull(dead.getNote());

        var none = new BloomFilter.DigestBloomFilter(1, 10, 0.1).toBff();
        var lacking = Gossip.newBuilder().setNotes(NoteGossip.newBuilder().setBff(none)).build();
        assertTrue(updates(views, late, from -> State.newBuilder().setUpdate(from.updatesForDigests(lacking))));
        assertNotNull(dead.getNote());
        accuse(views, late, dead);
        assertTrue(late.awaitsRebuttal(dead));
    }

    private static void gossips(ControlledIdentifierMember from, SignedNote note, View to) {
        to.new Service().rumors(SayWhat.newBuilder()
                                       .setView(to.currentView().toDigeste())
                                       .setNote(note)
                                       .setRing(0)
                                       .build(), from.getId());
    }

    /** In a small view the rounds are over before the answer of a slow member can be here */
    @Test
    public void anAccusedMemberHasItsTimeWhateverTheRounds() {
        rebuttalTime = Duration.ofMillis(500);
        var views = formed(4, 0.1);
        var view = views.getFirst();
        var slow = view.getContext().getMember(views.getLast().getNode().getId());
        var began = System.nanoTime();
        accuse(views, view, slow);
        assertTrue(view.awaitsRebuttal(slow));

        assertTrue(Utils.waitForCondition(20_000, 1, () -> {
            view.tick();
            return view.getShunnedMembers().contains(slow.getId());
        }), "it never ends");
        assertTrue(System.nanoTime() - began >= rebuttalTime.toNanos(), "its time was cut short");
        assertFalse(view.awaitsRebuttal(slow));
    }

    /** Some members are accused again and again, and answer in time. The others get their next view all the same */
    @Test
    public void theVoteDoesNotWaitForAccusedMembersForEver() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var accused = views.stream().filter(v -> v != observer).limit(2).map(View::getNode).toList();
        assertTrue(observer.addJoin(joinOf(member(), observer).getNote()));
        accused.forEach(m -> accuse(views, observer, observer.getContext().getMember(m.getId())));
        observer.viewManagement.initiateViewChange();
        assertEquals(-1, observer.viewManagement.votedIn(), "it does not wait at all");

        for (int i = 0; i < 3_000 && observer.viewManagement.votedIn() < 0; i++) {
            var next = accused.get(i % 2);
            next.nextNote();
            gossipNote(next, observer);
            accuse(views, observer, observer.getContext().getMember(next.getId()));
            assertTrue(observer.hasPendingRebuttals());
            observer.tick();
        }
        assertEquals(0, observer.viewManagement.votedIn());
        assertEquals(0, voteOf(observer).getChange().getLeavesCount(), "they have answered");
    }

    /** It waits for twice the rounds and twice the time that they have, in every attempt */
    @Test
    public void theVoteWaitsForAccusedMembers() throws Exception {
        rebuttalTime = Duration.ofMillis(400);
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var accused = views.stream().filter(v -> v != observer).findFirst().orElseThrow().getNode();
        assertTrue(observer.addJoin(joinOf(member(), observer).getNote()));
        for (int i = 0; i < 300; i++) {
            observer.tick(); // no other wait is left
        }
        observer.viewManagement.initiateViewChange();
        assertEquals(0, observer.viewManagement.votedIn());

        for (int attempt = 1; attempt < 3; attempt++) {
            observer.viewManagement.voteAgain(null);
            assertEquals(-1, observer.viewManagement.votedIn());
            accuse(views, observer, observer.getContext().getMember(accused.getId()));
            var began = System.nanoTime();
            observer.viewManagement.initiateViewChange();
            var round = observer.currentRound();
            var ticks = attempt == 1 ? 1 : 20; // few rounds in the time, then many, and never all that the accused has
            while (observer.viewManagement.votedIn() < 0) {
                accused.nextNote();
                gossipNote(accused, observer);
                accuse(views, observer, observer.getContext().getMember(accused.getId()));
                for (int i = 0; i < ticks && observer.viewManagement.votedIn() < 0; i++) {
                    observer.tick();
                    observer.viewManagement.initiateViewChange();
                }
                Thread.sleep(attempt == 1 ? 40 : 1);
            }
            var ttl = observer.getContext().timeToLive();
            assertTrue(System.nanoTime() - began >= 2 * rebuttalTime.toNanos(), "the time was cut short");
            assertTrue(observer.currentRound() - round >= 2 * ttl * ttl, "the rounds were cut short");
        }
    }

    /** An answer that comes after the rounds and within the time counts */
    @Test
    public void anAnswerAfterTheRoundsCounts() {
        rebuttalTime = Duration.ofHours(1);
        var views = formed(4, 0.1);
        var view = views.getFirst();
        var slow = views.getLast().getNode();
        var held = view.getContext().getMember(slow.getId());
        accuse(views, view, held);
        for (int i = 0; i < 10_000; i++) {
            view.tick();
        }
        assertTrue(view.awaitsRebuttal(held));

        slow.nextNote();
        gossipNote(slow, view);
        assertFalse(view.awaitsRebuttal(held));
        assertFalse(held.isAccused());
        for (int i = 0; i < 10_000; i++) {
            view.tick();
        }
        assertEquals(Set.of(), view.getShunnedMembers());
        assertFalse(view.hasPendingRebuttals());
    }

    /** As another member passes it on */
    private void gossipNote(View.Node of, View to) {
        var gossip = Gossip.newBuilder()
                           .setNotes(NoteGossip.newBuilder().addUpdates(of.getNote().getWrapped()))
                           .build();
        to.stable(() -> to.processUpdates(gossip, of.getId()));
    }

    /** One of those that have the view for their successor sends it the state */
    private static boolean updates(List<View> views, View to, Function<View, State.Builder> state) {
        for (var from : views) {
            for (int ring = 0; ring < from.getContext().getRingCount(); ring++) {
                var successor = to.getContext().successor(ring, to.getContext().getMember(from.getNode().getId()));
                if (from != to && to.getNode().equals(successor)) {
                    to.new Service().update(
                    state.apply(from).setRing(ring).setView(from.currentView().toDigeste()).build(),
                    from.getNode().getId());
                    return true;
                }
            }
        }
        return false;
    }

    /** All vote for one that joins, but the fourth observer for one more */
    private void split(List<View> views, List<View> observers) {
        var one = joinOf(member(), views.getFirst()).getNote();
        var two = joinOf(member(), views.getFirst()).getNote();
        views.forEach(v -> assertTrue(v.addJoin(one)));
        assertTrue(observers.get(3).addJoin(two));
        observers.forEach(this::vote);
    }

    /** The vote of the member, which it makes now if it has not */
    private SignedViewChange vote(View view) {
        var vote = voteOf(view);
        if (vote == null) {
            for (int i = 0; i < 300; i++) {
                view.tick();
            }
            vote = voteOf(view);
        }
        if (vote == null) {
            view.viewManagement.initiateViewChange();
            vote = voteOf(view);
        }
        return vote;
    }

    /** The vote of the member in the attempt after this one, when it has waited long enough for the votes that are missing */
    private SignedViewChange voteAgain(View view) {
        var before = vote(view);
        for (int i = 0; i < 20_000 && voteOf(view).equals(before); i++) {
            view.tick();
        }
        var next = voteOf(view);
        assertEquals(before.getChange().getAttempt() + 1, next.getChange().getAttempt());
        return next;
    }

    private static SignedViewChange signed(View voter, ViewChange change) {
        return SignedViewChange.newBuilder()
                               .setChange(change)
                               .setSignature(voter.getNode().sign(change.toByteString()).toSig())
                               .build();
    }

    private static SignedViewChange voteOf(View view) {
        return view.observation(view.getNode().getId());
    }

    private void observe(View view, View... voters) {
        for (var voter : voters) {
            assertTrue(view.add(vote(voter)));
        }
    }

    private void deliver(List<View> observers, List<View> views) {
        var votes = observers.stream().map(this::vote).toList();
        views.forEach(v -> votes.forEach(v::add));
    }

    /** @return the number of members of the one view that all have */
    private static int onlyView(List<View> views) {
        assertEquals(1, views.stream().map(View::currentView).distinct().count(), "the members have different views");
        assertEquals(1, views.stream().map(v -> v.getContext().size()).distinct().count());
        return views.getFirst().getContext().size();
    }

    private static List<View> observers(List<View> views) {
        return observers(views, views);
    }

    /** @return those that the first of the views takes for the observers */
    private static List<View> observers(List<View> of, List<View> views) {
        var ids = of.getFirst().viewManagement.observers();
        return views.stream().filter(v -> ids.contains(v.getNode().getId())).toList();
    }

    /** The crown of a view also answers for some that are not in it. Who has joined knows all members */
    @Test
    public void whoeverTheCrownIsWrongAboutIsNoMember() {
        var view = formed(8, 0.1).getFirst();
        var stranger = member().getId();
        view.viewManagement.diadem.set(
        HexBloom.construct(9, Stream.concat(view.getContext().allMembers().map(Participant::getId), Stream.of(stranger)),
                           view.bootstrapView(), 2));
        assertTrue(view.viewManagement.diadem.get().contains(stranger));

        assertFalse(view.viewManagement.contains(stranger));
        view.getContext().allMembers().forEach(m -> assertTrue(view.viewManagement.contains(m.getId())));
    }

    /** The one that redirects may be in another view, and its note then says nothing for this one */
    @Test
    public void aRedirectBringsNoNoteOfAnotherView() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var other = views.get(1).getNode();
        var partner = view.getContext().getMember(views.get(2).getNode().getId());
        var held = view.getContext().getMember(other.getId()).getNote();
        var member = members.get(other.getId());

        var elsewhere = note(member, ALGO.digest("another view"), view, held.getEpoch() + 1);
        assertTrue(view.redirect(partner, Gossip.newBuilder().setRedirect(elsewhere).build(), 0));
        assertEquals(held.getEpoch(), view.getContext().getMember(other.getId()).getEpoch());

        var here = note(member, view.currentView(), view, held.getEpoch() + 1);
        assertTrue(view.redirect(partner, Gossip.newBuilder().setRedirect(here).build(), 0));
        assertEquals(held.getEpoch() + 1, view.getContext().getMember(other.getId()).getEpoch());
    }

    /** One round that fails is not the last one */
    @Test
    public void gossipGoesOnAfterARoundThatFailed() throws Exception {
        var rounds = new AtomicInteger();
        var views = formed(1, 0.1, () -> new RoundScheduler("test", 1) {
            @Override
            public void tick() {
                if (rounds.incrementAndGet() <= 3) {
                    throw new IllegalStateException("for the test");
                }
                super.tick();
            }
        });
        views.getFirst().schedule(Duration.ofMillis(5));
        assertTrue(Utils.waitForCondition(10_000, () -> rounds.get() > 5), "rounds: " + rounds.get());
    }

    private ControlledIdentifierMember member() {
        var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
        members.put(member.getId(), member);
        return member;
    }

    private Join joinOf(ControlledIdentifierMember joiner, View view) {
        known.values().forEach(keys -> keys.learn(joiner.getIdentifier().getIdentifier(), joiner.kerl()));
        return Join.newBuilder()
                   .setView(view.currentView().toDigeste())
                   .setNote(note(joiner, view.currentView(), view))
                   .build();
    }

    private static SignedNote note(ControlledIdentifierMember member, Digest in, View view) {
        return note(member, in, view, 1);
    }

    private static SignedNote note(ControlledIdentifierMember member, Digest in, View view, long epoch) {
        var keys = EstablishmentSeal.of(member.getEvent(), ALGO);
        var note = Note.newBuilder()
                       .setEpoch(epoch)
                       .setEndpoint("0")
                       .setIdentifier(member.getIdentifier().getIdentifier().toIdent())
                       .setMask(ByteString.copyFrom(Node.createInitialMask(view.getContext()).toByteArray()))
                       .setCurrentView(in.toDigeste())
                       .setEstablishment(EstablishedBy.newBuilder().setDigest(keys.digest().toDigeste()))
                       .build();
        return SignedNote.newBuilder().setNote(note).setSignature(member.sign(note.toByteString()).toSig()).build();
    }

    /** Have the view take an accusation of the member, by its predecessor on the first ring it has not disabled */
    private static void accuse(List<View> views, View view, Participant member) {
        var context = view.getContext();
        for (int ring = 0; ring < context.getRingCount(); ring++) {
            var id = context.predecessor(ring, member, _ -> true).getId();
            if (member.isDisabled(ring) || id.equals(view.getNode().getId())) {
                continue;
            }
            var accuser = views.stream().filter(v -> v.getNode().getId().equals(id)).findFirst();
            if (accuser.isPresent() && view.add(accuser.get().getNode().accuse(member, ring))) { // one that joined has no view
                return;
            }
        }
        fail("no accusation taken");
    }

    private List<View> formed(int members, double pByz) {
        return formed(members, pByz, null);
    }

    /** @param timers makes the scheduler of the round timers, or null for the View's own */
    private List<View> formed(int members, double pByz, Supplier<RoundScheduler> timers) {
        var views = new ArrayList<View>();
        for (int i = 0; i < members; i++) {
            var member = member();
            DynamicContext<Participant> context = DynamicContext.<Participant>newBuilder().setBias(3).setpByz(pByz).setCardinality(4).build();
            var comms = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder(), executor);
            var keys = new KnownKeys(new MemKERL(ALGO), (_, _) -> FirstSight.Verdict.REFUSE);
            var verifiers = apart ? keys : Verifiers.from(kerl);
            var parameters = Parameters.newBuilder().setRebuttalTime(rebuttalTime).build();
            views.add(timers == null ? new View(context, member, "0", EventValidation.NONE, verifiers, comms, parameters,
                                                ALGO, null)
                                     : new View(context, member, "0", EventValidation.NONE, verifiers, comms, parameters,
                                                comms, ALGO, null, executor, timers.get()));
            known.put(views.getLast(), keys);
        }
        if (apart) {
            views.forEach(view -> views.forEach(other -> learn(view, other)));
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
        views.forEach(View::reset);
        exchange(views);
        return views;
    }

    /** The view learns the keys that the other has now */
    private void learn(View view, View other) {
        var member = members.get(other.getNode().getId());
        known.get(view).learn(member.getIdentifier().getIdentifier(), member.kerl());
    }

    /** Replace the keys of the view's node, and wait until it has said again what it says */
    private void rotate(View view, BooleanSupplier said) throws Exception {
        var node = view.getNode();
        members.get(node.getId()).getIdentifier().rotate();
        node.followKeys();
        assertTrue(Utils.waitForCondition(10_000, () -> node.getNote().getEstablishment().sequenceNumber() == 1
        && said.getAsBoolean()));
    }

    /** @return a ring that the successor of the view's node has not disabled */
    private static int accusable(View view) {
        var context = view.getContext();
        return java.util.stream.IntStream.range(0, context.getRingCount())
                                         .filter(r -> !context.successor(r, view.getNode(), context::isActive)
                                                              .isDisabled(r))
                                         .findFirst()
                                         .orElseThrow();
    }

    private static void exchange(List<View> views) {
        for (var view : views) {
            for (var other : views) {
                if (other != view) {
                    view.addToView(other.getNode().getNote());
                }
            }
        }
    }

    private static class Joining implements StreamObserver<JoinResponse> {
        private Throwable failure;
        private Gateway   gateway;

        @Override
        public void onCompleted() {
        }

        @Override
        public void onError(Throwable t) {
            failure = t;
        }

        @Override
        public void onNext(JoinResponse response) {
            if (response.hasGateway()) {
                gateway = response.getGateway();
            }
        }
    }
}
