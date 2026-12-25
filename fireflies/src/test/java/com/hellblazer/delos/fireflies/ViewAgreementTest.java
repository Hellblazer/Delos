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
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The members of a view install the same next view. The views here are formed by hand, and the test carries what they
 * send, so that it decides who has seen what.
 */
public class ViewAgreementTest {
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

    private ControlledIdentifierMember member() {
        return new ControlledIdentifierMember(stereotomy.newIdentifier());
    }

    private Join joinOf(ControlledIdentifierMember joiner, View view) {
        return Join.newBuilder()
                   .setView(view.currentView().toDigeste())
                   .setNote(note(joiner, view.currentView(), view))
                   .build();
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

    private List<View> formed(int members, double pByz) {
        var views = new ArrayList<View>();
        for (int i = 0; i < members; i++) {
            var member = member();
            DynamicContext<Participant> context = DynamicContext.<Participant>newBuilder().setBias(3).setpByz(pByz).setCardinality(4).build();
            var comms = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder(), executor);
            views.add(new View(context, member, "0", EventValidation.NONE, Verifiers.from(kerl), comms,
                               Parameters.newBuilder().build(), ALGO, null));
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
