/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import org.slf4j.LoggerFactory;
import ch.qos.logback.core.read.ListAppender;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.Level;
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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
    private final Map<Digest, VoteStore> stores = new HashMap<>();
    /** The tests count rounds */
    private Duration rebuttalTime = Duration.ZERO;
    private Duration quietTime    = Duration.ZERO;
    private final Map<View, Router> routers = new HashMap<>();
    /** Of all views that are formed, or null for none */
    private FireflyMetrics metrics;
    private       boolean         apart;
    private       ExecutorService executor;
    private       MemKERL         kerl;
    private       StereotomyImpl  stereotomy;

    @AfterEach
    public void after() {
        all.forEach(View::stop);
        routers.values().forEach(r -> r.close(Duration.ZERO));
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
        finish(views, views);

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
        finish(views, views);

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
        finish(informed, views);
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

    /** Nobody waits for a timer when the votes that have come decide */
    @Test
    public void votesCountInTheRoundInWhichTheyCome() {
        var views = formed(8, 0.1);
        var o = observers(views);
        assertEquals(4, o.size());
        var join = joinOf(member(), views.getFirst()).getNote();
        views.forEach(v -> assertTrue(v.addJoin(join)));
        o.forEach(this::vote);

        observe(o.get(0), o.get(1));
        o.get(0).tick();
        assertNull(confirmationOf(o.get(0), 0), "confirmed two votes");
        observe(o.get(0), o.get(2));
        assertNull(confirmationOf(o.get(0), 0));
        o.get(0).tick();
        assertNotNull(confirmationOf(o.get(0), 0).ballot());
        assertEquals(8, o.get(0).getContext().size(), "installed by votes alone");

        pass(o, o);
        o.forEach(View::tick);
        o.forEach(v -> assertNotNull(confirmationOf(v, 0).ballot()));
        // Those without a vote too
        pass(o, views);
        views.forEach(v -> assertEquals(8, v.getContext().size()));
        views.forEach(View::tick);
        assertEquals(9, onlyView(views));
    }

    /** The timer for the votes on a view ends with them, or it would look for votes on the next one, that nobody casts */
    @Test
    public void nobodyIsMissedAfterTheVotesHaveCounted() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var join = joinOf(member(), views.getFirst()).getNote();
        views.forEach(v -> assertTrue(v.addJoin(join)));
        views.forEach(this::vote);
        views.forEach(v -> assertTrue(v.hasOngoingViewChange()));
        pass(o, o);
        o.forEach(View::tick);
        pass(o, views);
        views.forEach(View::tick);
        assertEquals(9, onlyView(views));

        for (int i = 0; i < 2 * views.getFirst().viewManagement.mostRoundsToWait() + 100; i++) {
            views.forEach(v -> {
                v.tick();
                assertFalse(v.hasOngoingViewChange(), "counts votes that nobody casts");
            });
        }
        views.forEach(v -> assertEquals(Set.of(), v.getMissingVoters()));
        assertEquals(9, onlyView(views));
    }

    /** The vote that is missing may decide it, and has as long to come as before */
    @Test
    public void votesThatDifferWaitForTheTimer() {
        var views = formed(8, 0.1);
        var o = observers(views);
        split(views, o);
        var view = o.getFirst();
        observe(view, o.get(1), o.get(3));
        for (int i = 0; i < 2 * View.MAX_UNDECIDED; i++) {
            view.tick();
        }
        assertNull(confirmationOf(view, 0), "did not wait");
        observe(view, o.get(2));
        view.tick();
        assertNotNull(confirmationOf(view, 0).ballot());
    }

    /** One member has three equal votes and confirms them. The others have two of them and another, and wait for the third */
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
        assertNotNull(confirmationOf(o.get(2), 0).ballot());
        for (var v : List.of(o.get(0), o.get(1), o.get(3))) {
            assertNull(confirmationOf(v, 0));
            assertTrue(v.hasOngoingViewChange(), "gave the votes up");
            assertTrue(v.add(third));
        }
        finish(o, o);
        assertEquals(9, onlyView(o));
    }

    /** One confirms three votes, and the others never get the third. They vote again, for what it has confirmed */
    @Test
    public void theNextVoteIsForWhatAnotherHasConfirmed() {
        var views = formed(8, 0.1);
        var o = observers(views);
        split(views, o);
        observe(o.get(2), o.get(0), o.get(1));
        observe(o.get(0), o.get(1), o.get(3));
        observe(o.get(1), o.get(0), o.get(3));
        observe(o.get(3), o.get(0), o.get(1));
        var third = vote(o.get(2));
        confirm(o);
        assertNotNull(confirmationOf(o.get(2), 0).ballot());

        var rest = List.of(o.get(0), o.get(1), o.get(3));
        rest.forEach(v -> assertNull(confirmationOf(v, 0).ballot()));
        var more = joinOf(member(), o.getFirst()).getNote();
        rest.forEach(v -> assertTrue(v.addJoin(more)));
        pass(o, o);
        var votes = rest.stream().map(this::voteAgain).toList();
        votes.forEach(v -> assertEquals(third.getChange().getJoinsList(), v.getChange().getJoinsList()));
        pass(o, o);
        finish(o, o);
        assertEquals(9, onlyView(o));
    }

    /**
     * The first two observers vote for one joiner and the third for another. The last one lies: whatever an observer says,
     * it tells that one the same, and so always something else to each. All that is said is passed on
     */
    @Test
    public void anObserverThatVotesTwiceDoesNotSplitTheView() {
        for (var every : List.of(1, 7, 40)) {
            var views = formed(8, 0.1);
            var o = observers(views);
            assertEquals(4, o.size());
            var one = joinOf(member(), views.getFirst()).getNote();
            var two = joinOf(member(), views.getFirst()).getNote();
            assertTrue(o.get(0).addJoin(one));
            assertTrue(o.get(1).addJoin(one));
            assertTrue(o.get(2).addJoin(two));
            var liar = o.get(3);
            var before = liar.currentView();
            var honest = o.subList(0, 3);
            honest.forEach(this::vote);
            var installed = new HashSet<Digest>();
            for (int i = 0; i < 4_000; i++) {
                for (var v : honest) {
                    if (!v.currentView().equals(before)) {
                        continue;
                    }
                    var id = v.getNode().getId();
                    v.votes.toPassOn()
                           .stream()
                           .filter(said -> said.observer.equals(id))
                           .toList()
                           .forEach(said -> v.add(signed(liar, as(liar, said.signed().getChange()))));
                }
                if (i % every == 0) {
                    pass(honest, honest);
                }
                honest.forEach(View::tick);
                honest.stream().map(View::currentView).filter(v -> !v.equals(before)).forEach(installed::add);
            }
            assertEquals(1, installed.size(), "the members have different views, or none: " + installed);
        }
    }

    /** All others have installed the view, and hold nothing more of the vote on it. They hand on what has decided it */
    @Test
    public void aMemberThatIsAViewBehindIsGivenWhatHasInstalledIt() {
        for (var observes : List.of(true, false)) {
            var views = formed(8, 0.1);
            var o = observers(views);
            var late = views.stream().filter(v -> observes == o.contains(v)).findFirst().orElseThrow();
            var before = late.currentView();
            var others = views.stream().filter(v -> v != late).toList();
            var join = joinOf(member(), views.getFirst()).getNote();
            views.forEach(v -> assertTrue(v.addJoin(join)));
            deliver(o.stream().filter(v -> v != late).toList(), others);
            finish(others, others);
            assertEquals(9, onlyView(others));
            assertEquals(before, late.currentView());

            var from = others.getFirst();
            assertTrue(from.isObservationsEmpty());
            var asks = SayWhat.newBuilder()
                              .setView(before.toDigeste())
                              .setNote(late.getNode().getNote().getWrapped())
                              .setGossip(late.commonDigests())
                              .build();
            var stranger = member().getId();
            assertThrows(StatusRuntimeException.class, () -> from.new Service().rumors(asks, stranger));
            var reply = from.new Service().rumors(asks, late.getNode().getId());
            assertTrue(reply.getObservations().getUpdatesCount() >= 6, "three votes and three confirmations");
            reply.getObservations().getUpdatesList().forEach(said -> assertTrue(late.add(said)));
            late.finalizeViewChange();
            assertEquals(from.currentView(), late.currentView());
            assertEquals(9, onlyView(views));
        }
    }

    /** One installs with the vote of an observer that then dies. The others shun that one before its vote has reached them */
    @Test
    public void theVoteOfAnObserverThatIsShunnedSinceStillCounts() {
        var views = formed(8, 0.1);
        var o = observers(views);
        split(views, o);
        deliver(o, o);
        var dead = o.get(2);
        o.forEach(View::finalizeViewChange);
        var said = o.stream().flatMap(v -> v.votes.toPassOn().stream()).map(ViewVotes.Said::signed).distinct().toList();
        said.forEach(o.get(0)::add);
        o.get(0).finalizeViewChange();
        assertEquals(9, o.get(0).getContext().size());

        var rest = views.stream().filter(v -> v != dead && v != o.get(0)).toList();
        rest.forEach(v -> assertTrue(v.shun(dead.getNode().getId()).join()));
        rest.forEach(v -> assertEquals(o, observers(List.of(v), views), "another observer in its place"));
        for (var v : rest) {
            said.forEach(v::add);
            v.finalizeViewChange();
            assertEquals(o.get(0).currentView(), v.currentView());
        }
    }

    /**
     * Two groups lose sight of each other's observers, each of two others, and nobody lies. If each drew observers in
     * place of those it has lost, both could install a view of their own
     */
    @Test
    public void observersThatAreLostToSomeDoNotSplitTheView() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var before = views.getFirst().currentView();
        var others = views.stream().filter(v -> !o.contains(v)).toList();
        var left = List.of(o.get(0), o.get(1), others.get(0), others.get(1));
        var right = List.of(o.get(2), o.get(3), others.get(2), others.get(3));
        for (var side : List.of(List.of(left, right), List.of(right, left))) {
            for (var view : side.getFirst()) {
                side.getLast().forEach(lost -> assertTrue(view.shun(lost.getNode().getId()).join()));
            }
        }
        for (var side : List.of(left, right)) {
            for (int i = 0; i < 2_000; i++) {
                side.forEach(View::tick);
                pass(side, side);
            }
        }
        var installed = views.stream().map(View::currentView).filter(v -> !v.equals(before)).distinct().toList();
        assertTrue(installed.size() <= 1, "the members have different views: " + installed);
    }

    /**
     * Two of four observers were out of reach for a while and are shunned. They are back, and have not missed a view. The
     * change of the view waits for them
     */
    @Test
    public void observersThatComeBackLetTheViewChange() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var back = o.subList(0, 2);
        var rest = views.stream().filter(v -> !back.contains(v)).toList();
        rest.forEach(v -> back.forEach(b -> giveUp(v, b.getNode())));
        assertEquals(o, observers(rest, views), "other observers in their place");
        var join = joinOf(member(), views.getFirst()).getNote();
        views.forEach(v -> assertTrue(v.addJoin(join)));

        views.forEach(View::scheduleViewChange); // as whoever joins a view does
        rest.forEach(v -> back.forEach(b -> reconcile(v, b)));
        var refused = new ArrayList<String>();
        for (int i = 0; i < 3_000; i++) {
            views.forEach(View::tick);
            if (i % 50 != 0) {
                continue;
            }
            for (var from : views) {
                for (var to : views) {
                    if (from == to) {
                        continue;
                    }
                    try {
                        var ring = to.getContext().getRingCount() - 1;
                        var said = SayWhat.newBuilder()
                                          .setView(from.currentView().toDigeste())
                                          .setNote(from.getNode().getNote().getWrapped())
                                          .setRing(ring)
                                          .setGossip(from.commonDigests())
                                          .build();
                        to.new Service().rumors(said, from.getNode().getId());
                        pass(List.of(from), List.of(to));
                    } catch (StatusRuntimeException e) {
                        refused.add(e.getStatus().getDescription());
                    }
                }
            }
        }
        assertEquals(9, onlyView(views), "refused: " + refused.stream().distinct().toList());
    }

    /** Members would replace them at different times, and count different votes */
    @Test
    public void observersAreNotReplacedWhenTooManyAreLost() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var view = views.stream().filter(v -> !o.contains(v)).findFirst().orElseThrow();
        o.forEach(lost -> assertTrue(view.shun(lost.getNode().getId()).join()));
        assertEquals(o, observers(List.of(view), views));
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
        confirm(o);
        pass(o, o);

        o.forEach(this::voteAgain);
        pass(o, o);
        finish(o, o);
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
        confirm(o);
        pass(o, o);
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
        assertNull(confirmationOf(view, 0), "did not wait");
        deliver(o, o);
        confirm(o);
        pass(o, o);
        assertEquals(List.of(new NoteWrapper(one, ALGO).getId().toDigeste()),
                     voteAgain(view).getChange().getJoinsList());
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
            deliver(observers, observers);
            observers.forEach(View::finalizeViewChange);
            var votes = observers.getFirst().votes.toPassOn().stream().map(ViewVotes.Said::signed).toList();
            var said = Stream.concat(votes.stream(), observers.stream()
                                                              .map(o -> confirmationOf(o, 0).signed())
                                                              .filter(c -> !votes.contains(c))).toList();
            assertEquals(8, said.size());
            other.scheduleViewChange();
            for (var vote : said) {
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
        finish(views, views);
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
            assertNull(confirmationOf(o.getFirst(), 0));
        }
        o.getFirst().finalizeViewChange();
        assertNull(confirmationOf(o.getFirst(), 0).ballot());
        assertTrue(o.getFirst().hasOngoingViewChange());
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
        finish(views, views);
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
        var ballot = view.viewManagement.ballot(List.of(), joining);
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
        var ballot = late.viewManagement.ballot(List.of(), ids);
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

    /** One has heard of newer keys than this member, and a liar names those that the present view has replaced */
    @Test
    public void keysThatTheViewHasReplacedAreNotListedAgain() throws Exception {
        apart = true;
        var views = formed(8, 0.1);
        var o = observers(views);
        var one = joinOf(member(), views.getFirst()).getNote();
        var next = o.getFirst().viewManagement.ballot(List.of(), List.of(new NoteWrapper(one, ALGO).getId())).observers()
                    .stream().map(Observing::id).toList();
        var observer = o.stream().filter(v -> next.contains(v.getNode().getId())).findFirst().orElseThrow();
        var id = observer.getNode().getId();
        var before = observer.viewManagement.listed(id).seal();
        o.forEach(v -> v.addJoin(one));
        rotate(observer, () -> true);
        o.forEach(v -> learn(v, observer));
        o.forEach(this::vote);
        for (int i = 0; i < 4 * View.MAX_UNDECIDED; i++) {
            pass(o, o);
            o.forEach(View::finalizeViewChange);
            o.forEach(View::tick);
        }
        assertEquals(9, onlyView(o));
        var now = observer.viewManagement.listed(id).seal();
        assertEquals(1, now.sequenceNumber());

        members.get(id).getIdentifier().rotate();
        var later = EstablishmentSeal.of(members.get(id).getEvent(), ALGO);
        assertEquals(2, later.sequenceNumber());
        var here = o.stream().filter(v -> v != observer).findFirst().orElseThrow();
        var ballot = here.viewManagement.ballot(List.of(), List.of());
        var votes = new ArrayList<ViewVotes.Said>();
        for (var seal : List.of(now, later, before)) {
            votes.add(voteFor(o.get(votes.size()), ballot.observers().stream().map(l -> l.id().equals(id) ? new Observing(id, seal, l.run()) : l).toList()));
        }
        var listed = here.viewManagement.agreed(List.of(), List.of(), votes).observers().stream().filter(l -> l.id().equals(id)).findFirst().orElseThrow();
        assertEquals(1, listed.seal().sequenceNumber(), "keys that the present view has replaced");
    }

    /** All count the same votes, whoever has heard of a rotation */
    @Test
    public void theKeysThatTheViewListsCountUntilTheNextOne() throws Exception {
        apart = true;
        var views = formed(8, 0.1);
        var o = observers(views);
        var one = joinOf(member(), views.getFirst()).getNote();
        o.forEach(v -> v.addJoin(one));
        var view = o.getFirst();
        var observer = o.get(1);
        var first = vote(observer);
        rotate(observer, () -> true);
        learn(view, observer);
        assertTrue(view.addToView(observer.getNode().getNote()));
        assertEquals(first, voteOf(observer));
        assertFalse(view.add(signed(observer, first.getChange())), "keys that the view does not list");
        assertTrue(view.add(first));

        // It goes on with the keys before, and the next view lists the new ones
        o.stream().filter(v -> v != view).forEach(v -> learn(v, observer));
        o.forEach(this::vote);
        for (int i = 0; i < 4 * View.MAX_UNDECIDED; i++) {
            pass(o, o);
            o.forEach(View::finalizeViewChange);
            o.forEach(View::tick);
        }
        assertEquals(9, onlyView(o));
        var listed = view.viewManagement.listed(observer.getNode().getId());
        if (listed != null) {
            assertEquals(1, listed.seal().sequenceNumber());
            assertTrue(observer.viewManagement.mayVote());
        }
    }

    /** Two have confirmed with its vote, and the third one hears of that only once it knows of the new keys */
    @Test
    public void aLiarThatRotatesDoesNotStopTheView() throws Exception {
        apart = true;
        var views = formed(8, 0.1);
        var o = observers(views);
        var honest = o.subList(0, 3);
        var liar = o.get(3);
        var one = joinOf(member(), views.getFirst()).getNote();
        var two = joinOf(member(), views.getFirst()).getNote();
        for (var v : o) {
            assertTrue(v.addJoin(v == o.get(2) ? two : one));
        }
        o.forEach(this::vote);
        var lie = voteOf(liar);
        pass(honest, honest);
        assertTrue(o.get(0).add(lie));
        assertTrue(o.get(1).add(lie));
        rotate(liar, () -> true);
        for (var v : honest) {
            learn(v, liar);
            assertTrue(v.addToView(liar.getNode().getNote()));
        }
        confirm(honest);
        var before = honest.getFirst().currentView();
        for (int i = 0; i < 6_000 && honest.stream().anyMatch(v -> v.currentView().equals(before)); i++) {
            if (i % 7 == 0) {
                pass(honest, honest);
            }
            honest.forEach(View::tick);
        }
        assertEquals(9, onlyView(honest));
    }

    /** It is gone with the memory, and nobody takes a vote with the new one */
    @Test
    public void anObserverThatRotatesAndStartsAgainIsSilentUntilTheNextView() throws Exception {
        apart = true;
        var r = restart();
        rotate(r.before, () -> true);
        var again = restarted(r.before, stores.get(r.before.getNode().getId()));
        assertFalse(again.viewManagement.mayVote());
        // The others can see by its note that it does not count
        assertNotEquals(r.before.run(), again.run());
        assertTrue(Utils.waitForCondition(10_000, () -> again.run().equals(again.getNode().getNote().getRun())));
        assertEquals(again.run(), stores.get(again.getNode().getId()).load().orElseThrow().getRun());
    }

    /** A member that has replaced its own keys is refused on the connections that it made before */
    @Test
    public void aMemberIsNotAccusedForRefusingReplacedKeys() {
        apart = true;
        var view = accuser(formed(8, 0.1));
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

    private static final io.grpc.StatusRuntimeException NO_VIEW = io.grpc.Status.NOT_FOUND.asRuntimeException();

    /** The view, and the successor it calls, which answers what the test says */
    private record Refusing(View view, View itself, Participant successor, int ring, int rounds,
                            com.hellblazer.delos.fireflies.comm.gossip.Fireflies link) {
        private void answer() {
            org.mockito.Mockito.reset(link);
            org.mockito.Mockito.when(link.getMember()).thenReturn(successor);
            org.mockito.Mockito.when(link.gossip(org.mockito.ArgumentMatchers.any()))
                               .thenReturn(com.hellblazer.delos.fireflies.proto.Gossip.getDefaultInstance());
            view.gossip(link, ring, view.currentView());
        }

        private void pass(int rounds) {
            for (int i = 0; i < rounds; i++) {
                view.tick();
            }
        }

        private void say(io.grpc.StatusRuntimeException refusal) {
            org.mockito.Mockito.reset(link);
            org.mockito.Mockito.when(link.getMember()).thenReturn(successor);
            org.mockito.Mockito.when(link.gossip(org.mockito.ArgumentMatchers.any())).thenThrow(refusal);
            view.gossip(link, ring, view.currentView());
        }

        private void sayToUpdate(io.grpc.StatusRuntimeException refusal) {
            view.handleSRE("update", ring, successor, view.currentView(), refusal);
        }
    }

    private Refusing refusing() {
        var views = formed(8, 0.1);
        var view = accuser(views);
        var ring = accusable(view);
        var successor = view.getContext().successor(ring, view.getNode(), view.getContext()::isActive);
        var itself = views.stream().filter(v -> v.getNode().getId().equals(successor.getId())).findFirst().orElseThrow();
        return new Refusing(view, itself, successor, ring, roundsToAnswer(view),
                            org.mockito.Mockito.mock(com.hellblazer.delos.fireflies.comm.gossip.Fireflies.class));
    }

    /** Its view has stopped, and its process still answers. It has as long as a silent member, and no longer */
    @Test
    public void aMemberWithoutAViewIsAccusedOnceItsTimeIsOver() {
        var r = refusing();
        for (int i = 1; i < r.rounds; i++) {
            r.say(NO_VIEW);
            r.view.tick();
        }
        r.say(NO_VIEW);
        assertFalse(r.successor.isAccused(), "too early");
        r.view.tick();
        r.say(NO_VIEW);
        assertTrue(r.successor.isAccused());
        assertFalse(r.view.getShunnedMembers().contains(r.successor.getId()), "it can still rebut");
    }

    /** Views can change more often than that. A stopped member makes no note for the new one, as any other does */
    @Test
    public void theTimeWithoutAViewGoesOnInTheNextView() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var context = view.getContext();
        var before = view.currentView();
        // those next to it before and after
        var rings = java.util.stream.IntStream.range(0, context.getRingCount()).boxed().toList();
        java.util.function.Function<Digest, java.util.Optional<Integer>> ringTo = id -> rings.stream().filter(ring -> {
            var next = context.successor(ring, view.getNode(), context::isActive);
            return next.getId().equals(id) && !next.isDisabled(ring);
        }).findFirst();
        var asked = new HashMap<Digest, Integer>();
        views.stream().skip(1).map(v -> v.getNode().getId()).forEach(id -> ringTo.apply(id).ifPresent(ring -> asked.put(id, ring)));
        asked.forEach((id, ring) -> view.handleSRE("update", ring, context.getMember(id), before, NO_VIEW));

        var join = joinOf(member(), view);
        views.forEach(v -> assertTrue(v.addJoin(join.getNote())));
        views.forEach(this::vote);
        deliver(observers(views), views);
        finish(views, views);
        assertNotEquals(before, view.currentView());

        for (int i = 0; i < roundsToAnswer(view); i++) {
            view.tick();
        }
        var still = asked.keySet().stream().filter(id -> ringTo.apply(id).isPresent()).toList();
        assertFalse(still.isEmpty(), "none is next to it any more");
        still.forEach(id -> {
            assertFalse(context.getMember(id).isAccused());
            view.handleSRE("update", ringTo.apply(id).orElseThrow(), context.getMember(id), view.currentView(), NO_VIEW);
            assertTrue(context.getMember(id).isAccused());
        });
    }

    @Test
    public void anUpdateFindsOutAsWell() {
        var r = refusing();
        r.sayToUpdate(NO_VIEW);
        r.pass(r.rounds - 1);
        r.sayToUpdate(io.grpc.Status.FAILED_PRECONDITION.asRuntimeException());
        r.pass(1);
        r.sayToUpdate(NO_VIEW);
        assertFalse(r.successor.isAccused(), "too early");
        r.pass(r.rounds);
        r.sayToUpdate(NO_VIEW);
        assertTrue(r.successor.isAccused());
    }

    /** The process of a stopped view goes on with its limits and its keys. They do not give it more time */
    @Test
    public void theProcessOfAMemberWithoutAViewDoesNotSpeakForIt() {
        for (var status : List.of(io.grpc.Status.RESOURCE_EXHAUSTED, io.grpc.Status.UNAUTHENTICATED,
                                  io.grpc.Status.CANCELLED)) {
            var r = refusing();
            for (int i = 0; i < r.rounds; i++) {
                r.say(NO_VIEW);
                r.say(status.asRuntimeException());
                r.view.tick();
            }
            assertFalse(r.successor.isAccused(), "too early: " + status.getCode());
            r.say(NO_VIEW);
            assertTrue(r.successor.isAccused(), status.getCode().name());
        }
    }

    /** The rounds of a fast group are over before the member can have bound its services again */
    @Test
    public void aMemberWithoutAViewHasTheTimeToRebutAsWell() throws Exception {
        rebuttalTime = Duration.ofMillis(400);
        var r = refusing();
        r.say(NO_VIEW);
        var began = System.nanoTime();
        r.pass(2 * r.rounds);
        r.say(NO_VIEW);
        assertTrue(!r.successor.isAccused() || System.nanoTime() - began > rebuttalTime.toNanos(), "too early");
        Thread.sleep(500);
        r.say(NO_VIEW);
        assertTrue(r.successor.isAccused());
    }

    /** Whatever else it says, or is heard of it, begins the time anew */
    @Test
    public void theTimeWithoutAViewBeginsAnew() {
        var answers = Map.<String, java.util.function.Consumer<Refusing>>of(
        "gossip", r -> r.answer(), "its own gossip", r -> {
            try { // whether or not it is a predecessor
                r.view.new Service().rumors(SayWhat.newBuilder()
                                                   .setView(r.itself.currentView().toDigeste())
                                                   .setNote(r.itself.getNode().getNote().getWrapped())
                                                   .setRing(r.ring)
                                                   .setGossip(r.itself.commonDigests())
                                                   .build(), r.successor.getId());
            } catch (StatusRuntimeException e) {
                assertEquals(Status.Code.FAILED_PRECONDITION, e.getStatus().getCode());
            }
        }, "not introduced", r -> r.say(io.grpc.Status.FAILED_PRECONDITION.asRuntimeException()),
        "note", r -> {
            do { // or it cannot be accused on the ring any more
                r.itself.getNode().nextNote();
            } while (!r.itself.getNode().getNote().getMask().get(r.ring));
            assertTrue(r.view.addToView(r.itself.getNode().getNote()));
        }, "taken back", r -> assertTrue(r.view.takesBack(r.successor.getNote(), false)));
        answers.forEach((what, answer) -> {
            var r = refusing();
            r.say(NO_VIEW);
            r.pass(r.rounds - 1);
            answer.accept(r);
            r.pass(1);
            r.say(NO_VIEW);
            assertFalse(r.successor.isAccused(), what);
            r.pass(r.rounds);
            r.say(NO_VIEW);
            assertTrue(r.successor.isAccused(), what);
        });
    }

    /** It is there, and this node is asking for the rest of its log */
    @Test
    public void aMemberThatIsNotProvenYetIsNotAccused() {
        apart = true;
        var view = accuser(formed(8, 0.1));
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
        finish(views, views);

        assertEquals(9, onlyView(views));
        assertNull(first.gateway);
        assertNotNull(second.gateway);
    }

    /** It had a place at another one only. The observers of the view that it is in may be as new as it is */
    @Test
    public void whoeverLetAMemberInAnswersItWithoutBeingAnObserverAnyMore() throws Exception {
        rebuttalTime = Duration.ofSeconds(4);
        var views = formed(8, 0.1);
        for (int i = 0; i < 50; i++) {
            var before = observers(views);
            var old = views.getFirst().currentView();
            var joiner = member();
            var join = joinOf(joiner, views.getFirst());
            views.forEach(v -> assertTrue(v.addJoin(join.getNote())));
            views.forEach(this::vote);
            deliver(before, views);
            finish(views, views);
            assertEquals(9 + i, onlyView(views));
            var now = observers(views);
            var replaced = before.stream().filter(v -> !now.contains(v)).findFirst().orElse(null);
            if (replaced == null) {
                continue;
            }
            var id = joiner.getId();
            var answered = ask(replaced, join, id);
            assertNull(answered.failure);
            assertEquals(replaced.viewManagement.chained, Binding.Chained.of(answered.gateway.getTrust()));
            assertNotEquals(old, replaced.currentView());

            assertRefused(ask(replaced, joinOf(joiner, replaced), id), "that is for the observers to say");
            assertRefused(ask(replaced, join.toBuilder().setView(ALGO.digest("another view").toDigeste()).build(), id),
                          "it did not come from there");
            var other = other(views).getNode().getId();
            assertRefused(ask(replaced, joinAs(other, replaced, "again", 0).toBuilder().setView(old.toDigeste()).build(), other),
                          "it was in before");
            ticks(replaced, 1_000);
            assertNotNull(ask(replaced, join, id).gateway, "the rounds alone are not enough");
            Thread.sleep(2_200);
            assertRefused(ask(replaced, join, id), "the others may have voted to leave it out");
            return;
        }
        fail("no observer was replaced");
    }

    /** Joiners ask again soon. If that began the time to come back, one that stalls then would be dropped too soon */
    @Test
    public void aMemberThatWasJustLetInAndAsksAgainIsNotGivenUpOn() throws Exception {
        rebuttalTime = Duration.ofMillis(500);
        var views = formed(8, 0.1);
        var before = observers(views);
        var joiner = member();
        var id = joiner.getId();
        var join = joinOf(joiner, views.getFirst());
        views.forEach(v -> assertTrue(v.addJoin(join.getNote())));
        views.forEach(this::vote);
        deliver(before, views);
        finish(views, views);
        var observer = observers(views).getFirst();

        assertNotNull(ask(observer, join, id).gateway);
        Thread.sleep(600);
        ticks(observer, 1_000);
        assertEquals(Set.of(), observer.getShunnedMembers());

        // Now it asks for the view that it is in, and has to come
        assertNotNull(ask(observer, joinOf(joiner, observer), id).gateway);
        ticks(observer, 1_000);
        assertEquals(Set.of(), observer.getShunnedMembers());
        Thread.sleep(600);
        ticks(observer, 1_000);
        assertEquals(Set.of(id), observer.getShunnedMembers());
    }

    /** That is a reason to doubt that it comes. Its accusations go when it asks, so it has to be given up on again */
    @Test
    public void aMemberThatWasJustLetInAndIsAccusedOrGivenUpOnHasToComeWhenItAsksAgain() {
        for (var givenUpOn : List.of(false, true)) {
            var views = formed(8, 0.1);
            var before = observers(views);
            var joiner = member();
            var id = joiner.getId();
            var join = joinOf(joiner, views.getFirst());
            views.forEach(v -> assertTrue(v.addJoin(join.getNote())));
            views.forEach(this::vote);
            deliver(before, views);
            finish(views, views);
            var observer = observers(views).getFirst();
            var member = observer.getContext().getMember(id);
            if (givenUpOn) {
                observer.stable(() -> observer.gc(member));
                member.clearAccusations(); // its own one, which it has on some rings only
                assertEquals(Set.of(id), observer.getShunnedMembers());
            } else {
                accuse(views, observer, member);
                assertTrue(member.isAccused());
            }

            assertNotNull(ask(observer, join, id).gateway);
            assertFalse(member.isAccused());
            assertEquals(Set.of(), observer.getShunnedMembers());
            assertNotNull(ask(observer, join, id).gateway, "and once more, which does not end its time");
            ticks(observer, 1_000);
            assertEquals(Set.of(id), observer.getShunnedMembers(), "given up on before: " + givenUpOn);
        }
    }

    /** That comes while the member is taken back, after its time to come back was looked at. It is cleared all the same */
    @Test
    public void aMemberThatIsAccusedOrGivenUpOnWhileItIsTakenBackHasToCome() {
        for (var givenUpOn : List.of(false, true)) {
            var views = formed(8, 0.1);
            var before = observers(views);
            var joiner = member();
            var id = joiner.getId();
            var join = joinOf(joiner, views.getFirst());
            views.forEach(v -> assertTrue(v.addJoin(join.getNote())));
            views.forEach(this::vote);
            deliver(before, views);
            finish(views, views);
            var observer = observers(views).getFirst();
            var member = observer.getContext().getMember(id);
            if (givenUpOn) {
                observer.stable(() -> observer.gc(member));
                member.clearAccusations(); // its own one, which it has on some rings only
                assertEquals(Set.of(id), observer.getShunnedMembers());
            } else {
                accuse(views, observer, member);
                assertTrue(member.isAccused());
            }

            observer.stable(() -> observer.takeBack(member, new NoteWrapper(join.getNote(), DigestAlgorithm.DEFAULT)));
            assertFalse(member.isAccused());
            assertEquals(Set.of(), observer.getShunnedMembers());
            ticks(observer, 1_000);
            assertEquals(Set.of(id), observer.getShunnedMembers(), "given up on before: " + givenUpOn);
        }
    }

    /** Only a note that it made after its last call shows that it came, and one from between the calls may still be around */
    @Test
    public void aMemberThatAsksAgainIsNotInByANoteFromBeforeThatCall() {
        var views = formed(8, 0.1);
        var before = observers(views);
        var joiner = member();
        var id = joiner.getId();
        var first = views.getFirst();
        var previous = first.currentView();
        var join = joinOf(joiner, first);
        views.forEach(v -> assertTrue(v.addJoin(join.getNote())));
        views.forEach(this::vote);
        deliver(before, views);
        finish(views, views);
        var observer = observers(views).getFirst();
        accuse(views, observer, observer.getContext().getMember(id));
        assertNotNull(ask(observer, join, id).gateway);

        var again = join.toBuilder().setNote(note(joiner, previous, observer, 5)).build();
        assertNotNull(ask(observer, again, id).gateway);
        assertTrue(observer.addToView(new NoteWrapper(note(joiner, observer.currentView(), observer, 3), ALGO)));
        ticks(observer, 1_000);
        assertEquals(Set.of(id), observer.getShunnedMembers());
    }

    /** It would refuse for ever some of those that it waits for */
    @Test
    public void theFirstMemberNeedsAPlaceForEachThatItWaitsFor() {
        var member = member();
        var comms = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder(), executor);
        for (int places = 1; places < 5; places++) {
            DynamicContext<Participant> context = DynamicContext.<Participant>newBuilder()
                                                                .setBias(3)
                                                                .setpByz(0.1)
                                                                .setCardinality(100)
                                                                .build();
            assertTrue(context.getRingCount() > 5, "it has more rings than in its first view");
            var view = new View(context, member, "0", EventValidation.NONE, Verifiers.from(kerl), comms,
                                Parameters.newBuilder().setMaxPending(places).build(), ALGO, null);
            var joined = new CompletableFuture<Void>();
            try {
                if (places < 3) {
                    assertThrows(IllegalArgumentException.class,
                                 () -> view.start(joined, Duration.ofMillis(5), List.of()));
                    // One that joins a group does not wait for the others
                    var seed = new View.Seed(member().getIdentifier().getIdentifier(), "0");
                    view.start(joined, Duration.ofMillis(5), List.of(seed));
                } else {
                    view.start(joined, Duration.ofMillis(5), List.of());
                }
            } finally {
                view.stop();
            }
        }
    }

    /** Its answer for the present view would count as that of an observer, which knows what it has voted for */
    @Test
    public void whoeverStopsBeingAnObserverWhileACallWaitsRefusesIt() throws Exception {
        var views = formed(8, 0.1);
        for (int i = 0; i < 50; i++) {
            var before = observers(views);
            var others = views.stream().filter(v -> !before.contains(v)).toList();
            var joiner = member();
            var join = joinOf(joiner, views.getFirst());
            views.forEach(v -> assertTrue(v.addJoin(join.getNote())));
            views.forEach(this::vote);
            deliver(before, views);
            before.forEach(View::finalizeViewChange);
            pass(before, views);
            others.forEach(View::finalizeViewChange);
            var next = others.getFirst().viewManagement.observers();
            var replaced = before.stream().filter(v -> !next.contains(v.getNode().getId())).findFirst().orElse(null);
            if (replaced == null) {
                before.forEach(View::finalizeViewChange);
                assertEquals(9 + i, onlyView(views));
                continue;
            }
            var asked = new Joining();
            var late = joinOf(joiner, others.getFirst()); // it has heard of the view that is installed next here
            var call = new Thread(() -> replaced.viewManagement.join(late, joiner.getId(), asked, 0));
            replaced.viewChange(() -> {
                assertTrue(replaced.viewManagement.isObserver());
                call.start();
                assertTrue(Utils.waitForCondition(10_000, 1, () -> call.getState() == Thread.State.WAITING));
                replaced.finalizeViewChange();
            });
            call.join(10_000);
            assertEquals(others.getFirst().currentView(), replaced.currentView());
            assertRefused(asked, "it is no observer of the view that the call names");
            return;
        }
        fail("no observer was replaced");
    }

    private static void assertRefused(Joining asked, String why) {
        assertNull(asked.gateway, why);
        assertEquals(Status.Code.OUT_OF_RANGE, Status.fromThrowable(asked.failure).getCode(), why);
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

    /** It would lose the answer to its last call, though its place is free for nobody else */
    @Test
    public void aMemberWithAPlaceKeepsItWhenItAsksAgainAndNoneIsFree() {
        var observer = observers(formed(8, 0.1)).getFirst();
        var joiner = member();
        assertHeld(ask(observer, joinOf(joiner, observer), joiner.getId()));
        for (int i = 1; i < Parameters.newBuilder().getMaxPending(); i++) {
            var other = member();
            assertHeld(ask(observer, joinOf(other, observer), other.getId()));
        }
        var stranger = member();
        var refused = ask(observer, joinOf(stranger, observer), stranger.getId());
        assertEquals(Status.Code.RESOURCE_EXHAUSTED, Status.fromThrowable(refused.failure).getCode());
        assertHeld(ask(observer, joinOf(joiner, observer), joiner.getId()));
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
    public void theVoteFollowsTwentyRoundsAfterAJoin() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        observer.addJoin(joinOf(member(), observer).getNote());
        observer.viewManagement.initiateViewChange();
        assertFalse(observer.hasOngoingViewChange());
        for (int i = 0; i < 19; i++) {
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
            confirm(observers);
            pass(observers, observers);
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
        var others = observers.subList(1, observers.size());
        others.forEach(this::voteAgain);
        pass(others, others);
        others.forEach(View::finalizeViewChange);
        pass(others, List.of(waits));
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
            confirm(observers);
            pass(observers, observers);
            observers.forEach(this::voteAgain);
        }
        deliver(observers, observers);
        confirm(observers);
        pass(observers, observers);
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
        assertNull(confirmationOf(last, 0));
        vote(last);
        last.finalizeViewChange();
        assertNotNull(confirmationOf(last, 0).ballot());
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
                                   .setRun(view.run())
                                   .addObservers(view.viewManagement.chained.observers().getFirst().toProto())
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
        finish(views, views);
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
        finish(observers, views);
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
        finish(observers, views);
        views.forEach(View::finalizeViewChange);
        exchange(views);

        var next = joinOf(member(), views.getFirst()).getNote();
        views.forEach(v -> assertTrue(v.addJoin(next)));
        views.forEach(this::vote);
        deliver(observers(views), views);
        finish(observers(views), views);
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

    /** It takes no calls, or its accusers lie. The log names it for a person to decide, and nothing else happens */
    @Test
    public void aMemberThatIsAccusedAgainAndAgainIsNamed() {
        var registry = new SimpleMeterRegistry();
        metrics = new MicrometerFireflyMetrics(ALGO.getOrigin(), registry);
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var accused = views.getLast().getNode();
        var tolerated = view.getContext().toleranceLevel();
        var logger = (Logger) LoggerFactory.getLogger(View.class);
        var warnings = new ListAppender<ILoggingEvent>();
        warnings.start();
        logger.addAppender(warnings);
        try {
            for (int i = 0; i < tolerated; i++) {
                accuseAndAnswer(views, view, accused);
            }
            assertEquals(0, named(warnings, accused), "no more than there can be faulty ones");
            tick(view, 4 * roundsToAnswer(view) + 1);
            accuseAndAnswer(views, view, accused);
            assertEquals(0, named(warnings, accused), "that was long ago");
            for (int i = 1; i < 32; i++) {
                accuseAndAnswer(views, view, accused);
            }
            var often = IntStream.rangeClosed(tolerated + 1, 32)
                                 .filter(n -> n == tolerated + 1 || Integer.bitCount(n) == 1)
                                 .count();
            assertEquals(often, named(warnings, accused));
            assertEquals(tolerated + 32, registry.find(ALGO.getOrigin().shortString() + ".ff.gossip.rebuttals")
                                                 .counter()
                                                 .count());
            assertEquals(Set.of(), view.getShunnedMembers());

            // once it does not answer in time, that is the end of the row, and its next note is no answer
            accuse(views, view, view.getContext().getMember(accused.getId()));
            tick(view, 2 * roundsToAnswer(view));
            assertEquals(Set.of(accused.getId()), view.getShunnedMembers());
            accused.nextNote();
            gossipNote(accused, view);
            assertEquals(tolerated + 32, registry.find(ALGO.getOrigin().shortString() + ".ff.gossip.rebuttals")
                                                 .counter()
                                                 .count());
        } finally {
            logger.detachAppender(warnings);
        }
    }

    private void accuseAndAnswer(List<View> views, View view, View.Node accused) {
        accuse(views, view, view.getContext().getMember(accused.getId()));
        tick(view, roundsToAnswer(view) / 2);
        accused.nextNote();
        gossipNote(accused, view);
    }

    private static int roundsToAnswer(View view) {
        final var ttl = view.getContext().timeToLive();
        return Math.min(ttl, 10) * ttl;
    }

    private static void tick(View view, int rounds) {
        for (int i = 0; i < rounds; i++) {
            view.tick();
        }
    }

    private static long named(ListAppender<ILoggingEvent> warnings, View.Node accused) {
        return List.copyOf(warnings.list)
                   .stream()
                   .filter(e -> e.getLevel() == Level.WARN && e.getFormattedMessage().startsWith("Accused and has answered")
                   && e.getFormattedMessage().contains(accused.getId().toString()))
                   .count();
    }

    /**
     * Three of four observers have voted for a joiner and confirmed that. A member is accused again and again and answers in
     * time, and the last one hears all this at once.
     *
     * @param observer whether the last one is the fourth observer, else it is a member that is none
     * @param knows    whether the last one knows of the joiner too, and not only by the votes
     * @return the rounds until the last one has installed the view
     */
    private int roundsToInstall(boolean observer, boolean knows) {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var three = observers.subList(0, 3);
        var last = observer ? observers.get(3)
                            : views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        var accused = views.stream()
                           .filter(v -> !observers.contains(v) && v != last)
                           .findFirst()
                           .orElseThrow()
                           .getNode();
        var joiner = joinOf(member(), views.getFirst()).getNote();
        three.forEach(v -> assertTrue(v.addJoin(joiner)));
        if (knows) {
            assertTrue(last.addJoin(joiner));
        }
        three.forEach(this::vote);
        pass(three, three);
        confirm(three);
        accuse(views, last, last.getContext().getMember(accused.getId()));
        pass(three, List.of(last));
        assertEquals(-1, last.viewManagement.votedIn(), "it has voted already");
        var before = last.currentView();
        last.viewManagement.maybeViewChange();
        var rounds = 0;
        for (; rounds < 5_000 && last.currentView().equals(before); rounds++) {
            accused.nextNote();
            gossipNote(accused, last);
            accuse(views, last, last.getContext().getMember(accused.getId()));
            last.tick();
        }
        assertNotEquals(before, last.currentView(), "it has not installed the view");
        return rounds;
    }

    /**
     * Whether an accused member answers matters to a vote. What the others have agreed on is installed at once, also by an
     * observer that has yet to vote
     */
    @Test
    public void whatIsAgreedOnDoesNotWaitForTheAccused() {
        assertEquals(1, roundsToInstall(false, false), "no observer");
        assertEquals(1, roundsToInstall(false, true), "no observer, knows of a change");
        assertEquals(1, roundsToInstall(true, false), "an observer that knows of no change");
        assertEquals(1, roundsToInstall(true, true), "an observer that has yet to vote");
    }

    /** An observer confirms the votes of the others. Then the accused does not answer, and it has a vote after all */
    @Test
    public void anObserverVotesAfterItHasConfirmed() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var three = observers.subList(0, 3);
        var last = observers.get(3);
        var accused = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow().getNode();
        var joiner = joinOf(member(), views.getFirst()).getNote();
        three.forEach(v -> assertTrue(v.addJoin(joiner)));
        three.forEach(this::vote);
        accuse(views, last, last.getContext().getMember(accused.getId()));
        pass(three, List.of(last));
        last.viewManagement.maybeViewChange();
        var confirmedFirst = false;
        for (int i = 0; i < 5_000 && voteOf(last) == null; i++) {
            last.tick();
            confirmedFirst |= voteOf(last) == null && confirmationOf(last, 0) != null;
        }
        assertTrue(confirmedFirst, "it has not confirmed before it voted");
        assertNotNull(voteOf(last), "it has no vote");
        assertEquals(0, voteOf(last).getChange().getAttempt());
        assertEquals(1, voteOf(last).getChange().getLeavesCount());
        pass(observers, observers);
        for (int i = 0; i < 4 * View.MAX_UNDECIDED; i++) {
            pass(observers, views);
            views.forEach(View::finalizeViewChange);
        }
        assertEquals(9, onlyView(views));
    }

    /** One joiner comes after the other. The first ones get in all the same */
    @Test
    public void theVoteDoesNotWaitForJoinersForEver() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var joins = new ArrayList<Digest>();
        var rounds = roundsToVote(observer, i -> {
            if (i % 15 == 0) {
                var note = joinOf(member(), observer).getNote();
                assertTrue(observer.addJoin(note));
                joins.add(new NoteWrapper(note, ALGO).getId());
            }
        });
        assertWaited(observer, rounds);
        assertEquals(Set.copyOf(joins), Set.copyOf(voteOf(observer).getChange().getJoinsList().stream().map(Digest::from).toList()));
    }

    /** Too few observers are left. Nobody inside can change that, so the others name those that are missing */
    @Test
    public void aViewThatCannotChangeNamesThoseItWaitsFor() {
        var registry = new SimpleMeterRegistry();
        metrics = new MicrometerFireflyMetrics(ALGO.getOrigin(), registry);
        var views = formed(8, 0.1);
        var o = observers(views);
        var lost = o.subList(0, o.size() - views.getFirst().viewMajority() + 1);
        var ids = lost.stream().map(v -> v.getNode().getId()).collect(Collectors.toSet());
        var others = views.stream().filter(v -> !lost.contains(v)).toList();
        var join = joinOf(member(), views.getFirst()).getNote();
        views.forEach(v -> assertTrue(v.addJoin(join)));
        others.forEach(this::vote);
        pass(others, others);

        var most = 2 * others.getFirst().viewManagement.mostRoundsToWait();
        for (int i = 0; i < most - 10; i++) {
            others.forEach(View::tick);
        }
        others.forEach(v -> assertEquals(Set.of(), v.getMissingVoters(), "too early"));
        for (int i = 0; i < 100; i++) {
            others.forEach(View::tick);
        }
        others.forEach(v -> assertEquals(ids, v.getMissingVoters()));
        assertEquals(ids.size(), registry.find(ALGO.getOrigin().shortString() + ".ff.view.voters.missing").gauge().value());

        pass(others, lost); // they were only cut off
        deliver(lost, views);
        finish(views, views);
        onlyView(views);
        views.forEach(v -> assertEquals(Set.of(), v.getMissingVoters()));
        assertEquals(0, registry.find(ALGO.getOrigin().shortString() + ".ff.view.voters.missing").gauge().value());
    }

    /** No observer is left, so none of the others ever hears of a vote. If the change goes away nobody is missing */
    @Test
    public void whereAllObserversAreGoneTheOthersSaySo() {
        var views = formed(8, 0.1);
        var lost = observers(views);
        var ids = lost.stream().map(v -> v.getNode().getId()).collect(Collectors.toSet());
        var others = views.stream().filter(v -> !lost.contains(v)).toList();
        var accused = lost.getFirst().getNode();
        others.forEach(v -> {
            giveUp(v, accused);
            v.viewManagement.maybeViewChange();
        });
        for (int i = 0; i < 2 * others.getFirst().viewManagement.mostRoundsToWait() + 100; i++) {
            others.forEach(View::tick);
        }
        others.forEach(v -> assertEquals(ids, v.getMissingVoters()));

        others.forEach(v -> v.awaitVoters(false));
        others.forEach(v -> assertEquals(Set.of(), v.getMissingVoters()));
    }

    /** One that was cut off warns, and then hears that the others have gone on without it */
    @Test
    public void whoeverIsVotedOutWaitsForNobody() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var out = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        out.addJoin(joinOf(member(), out).getNote());
        out.viewManagement.maybeViewChange();
        for (int i = 0; i < 2 * out.viewManagement.mostRoundsToWait() + 100; i++) {
            out.tick();
        }
        assertEquals(observers.size(), out.getMissingVoters().size());

        votedOut(out, observers, views);
        assertEquals(Set.of(), out.getMissingVoters());
    }

    /** They have voted, and are gone before they could confirm it */
    @Test
    public void aViewThatIsNotConfirmedNamesThoseItWaitsFor() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var lost = o.subList(0, o.size() - views.getFirst().viewMajority() + 1);
        var ids = lost.stream().map(v -> v.getNode().getId()).collect(Collectors.toSet());
        var others = views.stream().filter(v -> !lost.contains(v)).toList();
        var join = joinOf(member(), views.getFirst()).getNote();
        views.forEach(v -> assertTrue(v.addJoin(join)));
        deliver(o, views);
        others.forEach(View::finalizeViewChange);
        pass(others, others);
        for (int i = 0; i < 2 * others.getFirst().viewManagement.mostRoundsToWait() + 100; i++) {
            others.forEach(View::tick);
        }
        others.forEach(v -> assertEquals(ids, v.getMissingVoters()));
    }

    /** The 60 rounds come after the time to answer, however many rounds that took */
    @Test
    public void theRoundsCountFromTheEndOfTheTimeToAnswer() throws Exception {
        rebuttalTime = Duration.ofMillis(200);
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var silent = views.stream().filter(v -> v != observer).findFirst().orElseThrow().getNode();
        var over = -1L;
        giveUp(observer, silent);
        observer.viewManagement.initiateViewChange();
        var began = System.nanoTime();
        while (observer.viewManagement.votedIn() < 0) {
            assertTrue(System.nanoTime() - began < TimeUnit.SECONDS.toNanos(60), "it does not vote");
            giveUp(observer, silent);
            observer.viewManagement.initiateViewChange();
            if (over < 0 && System.nanoTime() - began >= 2 * rebuttalTime.toNanos()) {
                over = observer.currentRound();
            }
            observer.tick();
            Thread.sleep(0, 100_000);
        }
        var rounds = observer.currentRound() - over;
        assertTrue(over > 300, "too few rounds for this test: " + over);
        assertTrue(rounds >= 45 && rounds <= 90, rounds + " rounds since");
    }

    /** The next view has all its time again, whatever the vote for it has waited for */
    @Test
    public void theWaitBeginsAnewInTheNextView() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        giveUp(observer, views.stream().filter(v -> v != observer).findFirst().orElseThrow().getNode());
        observer.viewManagement.initiateViewChange();
        for (int i = 0; i < 1_000; i++) {
            observer.tick();
        }
        oneJoins(views);
        var next = observers(views).contains(observer) ? observer : null;
        assertNotNull(next, "seeded so that it still votes");
        var rounds = roundsToVote(next, i -> {
            if (i % 15 == 0) {
                assertTrue(next.addJoin(joinOf(member(), next).getNote()));
            }
        });
        assertWaited(next, rounds);
    }

    /** What the vote has waited for is over. The next change has all its time again */
    @Test
    public void theWaitBeginsAnewOnceThereIsNoChangeLeft() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var accused = views.stream().filter(v -> v != observer).findFirst().orElseThrow().getNode();
        accuse(views, observer, observer.getContext().getMember(accused.getId()));
        observer.viewManagement.initiateViewChange(); // waits
        accused.nextNote();
        gossipNote(accused, observer);
        for (int i = 0; i < 2_000; i++) {
            observer.tick();
        }
        observer.viewManagement.maybeViewChange();
        var rounds = roundsToVote(observer, i -> {
            if (i % 15 == 0) {
                assertTrue(observer.addJoin(joinOf(member(), observer).getNote()));
            }
        });
        assertWaited(observer, rounds);
    }

    /** One member is given up on again and again. The one that is dead has to go all the same */
    @Test
    public void theVoteDoesNotWaitForShunningForEver() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var others = views.stream().filter(v -> v != observer).map(View::getNode).toList();
        giveUp(observer, others.get(0));
        var rounds = roundsToVote(observer, i -> {
            if (i % 30 == 0) {
                giveUp(observer, others.get(1));
            }
        });
        assertWaited(observer, rounds);
        assertTrue(voteOf(observer).getChange().getLeavesList().contains(others.get(0).getId().toDigeste()));
    }

    /** All of it at once has one end, not one after the other */
    @Test
    public void allThatTheVoteWaitsForHasOneEnd() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var others = views.stream().filter(v -> v != observer).map(View::getNode).toList();
        giveUp(observer, others.get(0));
        var accused = others.get(1);
        var rounds = roundsToVote(observer, i -> {
            if (i % 15 == 0) {
                assertTrue(observer.addJoin(joinOf(member(), observer).getNote()));
                giveUp(observer, others.get(0));
            }
            accused.nextNote();
            gossipNote(accused, observer);
            accuse(views, observer, observer.getContext().getMember(accused.getId()));
        });
        assertWaited(observer, rounds);
        assertTrue(observer.hasPendingRebuttals());
        assertFalse(voteOf(observer).getChange().getLeavesList().contains(accused.getId().toDigeste()), "it may answer");
    }

    /** @return the rounds until the observer votes, with this before each */
    private static long roundsToVote(View observer, IntConsumer before) {
        var began = observer.currentRound();
        for (int i = 0; i < 5_000 && observer.viewManagement.votedIn() < 0; i++) {
            before.accept(i);
            observer.viewManagement.initiateViewChange();
            observer.tick();
        }
        assertEquals(0, observer.viewManagement.votedIn(), "it does not vote");
        return observer.currentRound() - began;
    }

    /** As long as it may, and no longer */
    private static void assertWaited(View observer, long rounds) {
        var ttl = observer.getContext().timeToLive();
        var most = 2 * roundsToAnswer(observer) + 60;
        assertTrue(rounds >= most && rounds <= most + 2 * ttl, rounds + " rounds, not " + most);
    }

    /** It waits for twice the rounds and twice the time that they have, in every attempt */
    @Test
    public void theVoteWaitsForAccusedMembers() throws Exception {
        rebuttalTime = Duration.ofMillis(400);
        var views = formed(8, 0.1);
        var observers = observers(views);
        var observer = observers.getFirst();
        var accused = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow().getNode();
        // Each knows of another joiner, so no attempt succeeds
        observers.forEach(o -> assertTrue(o.addJoin(joinOf(member(), o).getNote())));

        for (int attempt = 1; attempt < 3; attempt++) {
            deliver(observers, observers);
            confirm(observers);
            pass(observers, observers);
            observer.finalizeViewChange();
            assertEquals(-1, observer.viewManagement.votedIn());
            assertEquals(attempt, observer.viewManagement.nextAttempt());
            accuse(views, observer, observer.getContext().getMember(accused.getId()));
            var began = System.nanoTime();
            observer.viewManagement.initiateViewChange();
            var round = observer.currentRound();
            var ticks = attempt == 1 ? 1 : 20; // few rounds in the time, then many, and never all that the accused has
            while (observer.viewManagement.votedIn() < 0) {
                assertTrue(System.nanoTime() - began < TimeUnit.SECONDS.toNanos(60), "it does not vote");
                accused.nextNote();
                gossipNote(accused, observer);
                accuse(views, observer, observer.getContext().getMember(accused.getId()));
                for (int i = 0; i < ticks && observer.viewManagement.votedIn() < 0; i++) {
                    observer.tick();
                    observer.viewManagement.initiateViewChange();
                }
                Thread.sleep(attempt == 1 ? 40 : 1);
            }
            assertTrue(System.nanoTime() - began >= 2 * rebuttalTime.toNanos(), "the time was cut short");
            assertTrue(observer.currentRound() - round >= 2 * roundsToAnswer(observer), "the rounds were cut short");
            assertEquals(attempt, observer.viewManagement.votedIn());
            observers.stream().filter(o -> o != observer).forEach(this::voteAgain);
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

    /** Only one has given up on the member when the view changes, and the view keeps it */
    @Test
    public void whoeverGaveUpOnAMemberFollowsTheViewThatKeepsIt() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var alone = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        var slow = views.stream().filter(v -> v != alone).findFirst().orElseThrow().getNode();
        giveUp(alone, slow);
        gossipNote(slow, alone);
        assertFalse(alone.getContext().isActive(slow.getId()), "that is the note that it did not answer for");

        oneJoins(views);
        assertFalse(alone.getContext().isActive(slow.getId()), "it has not said anything since");
        assertEquals(Set.of(slow.getId()), alone.getShunnedMembers());
        gossipNote(slow, alone);
        assertTrue(alone.getContext().isActive(slow.getId()));
        assertEquals(Set.of(), alone.getShunnedMembers());
    }

    /** It is reported for what it did as its note for the view that keeps it comes in */
    @Test
    public void whoeverIsShunnedAsItsNoteComesIsNotActive() throws Exception {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        oneJoins(views);
        var node = views.get(1).getNode();
        var id = node.getId();
        var member = view.getContext().getMember(id);
        var field = View.class.getDeclaredField("banned");
        field.setAccessible(true);
        @SuppressWarnings("unchecked") var banned = (Set<Digest>) field.get(view);
        for (int i = 0; i < 6_000; i++) {
            view.stable(() -> view.gc(member));
            node.nextNote();
            var start = new CountDownLatch(1);
            var note = CompletableFuture.runAsync(() -> {
                start.countDown();
                gossipNote(node, view);
            });
            start.await();
            // Earlier and later than the note is checked and taken
            for (var at = System.nanoTime() + i % 300 * 2_000L; System.nanoTime() < at; ) {
                Thread.onSpinWait();
            }
            assertTrue(view.shun(id).join());
            note.join();
            assertFalse(view.getContext().isActive(id), "active after round " + i);
            assertEquals(Set.of(id), view.getShunnedMembers());

            banned.remove(id);
        }
    }

    /** The time to answer may go on into the next view. If it ends there, the first note for that view counts all the same */
    @Test
    public void whoeverIsAccusedAsTheViewChangesIsTakenBackToo() {
        var views = formed(8, 0.1);
        var alone = views.stream().filter(v -> !observers(views).contains(v)).findFirst().orElseThrow();
        var slow = views.stream().filter(v -> v != alone).findFirst().orElseThrow().getNode();
        var member = alone.getContext().getMember(slow.getId());
        var join = joinOf(member(), alone).getNote();
        views.forEach(v -> assertTrue(v.addJoin(join)));
        views.forEach(this::vote);
        accuse(views, alone, member);
        deliver(observers(views), views);
        finish(views, views);
        onlyView(views);
        assertTrue(alone.awaitsRebuttal(member));
        for (int i = 0; i < 1_000 && alone.awaitsRebuttal(member); i++) {
            alone.tick();
        }
        assertEquals(Set.of(slow.getId()), alone.getShunnedMembers());

        gossipNote(slow, alone);
        assertTrue(alone.getContext().isActive(slow.getId()));
        assertEquals(Set.of(), alone.getShunnedMembers());
    }

    /** One is dead. Another one is given up on just before the end of all waiting, and may have its answer on the way */
    @Test
    public void whoeverWasGivenUpOnAMomentBeforeIsNotLeftOut() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var others = views.stream().filter(v -> v != observer).map(View::getNode).toList();
        giveUp(observer, others.get(0));
        var last = 2 * roundsToAnswer(observer) + 60 - 5;
        var rounds = roundsToVote(observer, i -> {
            if (i % 15 == 0) {
                assertTrue(observer.addJoin(joinOf(member(), observer).getNote()));
            }
            if (i == last) {
                giveUp(observer, others.get(1));
            }
        });
        assertWaited(observer, rounds);
        assertEquals(Set.of(others.get(0).getId(), others.get(1).getId()), observer.getShunnedMembers());
        assertEquals(List.of(others.get(0).getId().toDigeste()), voteOf(observer).getChange().getLeavesList());
    }

    /** There is nothing else to vote on, so the vote comes once the member has had its time, without anything new */
    @Test
    public void aVoteOnlyOnWhoWasJustGivenUpOnComesLater() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var others = views.stream().filter(v -> v != observer).map(View::getNode).toList();
        var accused = others.get(1);
        // Taken back and given up on again and again, until all waiting is over
        for (int i = 0; i < 2 * roundsToAnswer(observer) + 100; i++) {
            if (i % 30 == 0) {
                accused.nextNote();
                gossipNote(accused, observer);
                giveUp(observer, accused);
            }
            observer.viewManagement.initiateViewChange();
            assertNull(voteOf(observer), "left out after rounds: " + i % 30);
            observer.tick();
        }
        observer.viewManagement.initiateViewChange();
        for (int i = 0; i < 100 && voteOf(observer) == null; i++) {
            observer.tick();
        }
        assertNotNull(voteOf(observer), "it does not vote");
        assertEquals(List.of(accused.getId().toDigeste()), voteOf(observer).getChange().getLeavesList());
    }

    /** What it did is known for certain, so nothing it says would keep it */
    @Test
    public void whoeverIsShunnedForWhatItDidIsLeftOutAtOnce() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var others = views.stream().filter(v -> v != observer).map(View::getNode).toList();
        giveUp(observer, others.get(0));
        assertEquals(List.of(), observer.streamLeaving().toList());
        assertFalse(observer.viewManagement.knowsOfChange());
        assertEquals(40, observer.roundsUntilLeaving());
        assertTrue(observer.shun(others.get(1).getId()).join());
        assertEquals(List.of(others.get(1).getId()), observer.streamLeaving().toList());
        tick(observer, 39);
        assertEquals(1, observer.streamLeaving().count());
        tick(observer, 1);
        assertEquals(2, observer.streamLeaving().count());
    }

    /** The clock counts as well, as the rounds of a fast group are over soon */
    @Test
    public void whoeverWasGivenUpOnHasTheQuietTimeToo() throws Exception {
        quietTime = Duration.ofMillis(300);
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var silent = views.stream().filter(v -> v != observer).findFirst().orElseThrow().getNode();
        giveUp(observer, silent);
        var began = System.nanoTime();
        while (voteOf(observer) == null) {
            assertTrue(System.nanoTime() - began < TimeUnit.SECONDS.toNanos(60), "it does not vote");
            observer.viewManagement.initiateViewChange();
            observer.tick();
            Thread.sleep(1);
        }
        assertTrue(System.nanoTime() - began >= quietTime.toNanos(), "its time was cut short");
        assertEquals(1, voteOf(observer).getChange().getLeavesCount());
    }

    /** All have given up on a member, and vote before they leave it out. It hears of the view that keeps it from them */
    @Test
    public void aMemberThatIsKeptHearsOfTheView() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var slow = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        var id = slow.getNode().getId();
        var before = slow.currentView();
        var rest = views.stream().filter(v -> v != slow).toList();
        var join = joinOf(member(), slow).getNote();
        rest.forEach(v -> assertTrue(v.addJoin(join)));
        rest.forEach(this::vote);
        rest.forEach(v -> giveUp(v, slow.getNode()));
        deliver(observers, rest);
        finish(rest, rest);
        assertEquals(9, onlyView(rest));
        rest.forEach(v -> assertEquals(Set.of(id), v.getShunnedMembers()));

        var one = rest.getFirst();
        var said = SayWhat.newBuilder()
                          .setView(before.toDigeste())
                          .setNote(slow.getNode().getNote().getWrapped())
                          .setRing(0)
                          .setGossip(slow.commonDigests())
                          .build();
        var updates = one.new Service().rumors(said, id).getObservations().getUpdatesList();
        updates.forEach(slow::add);
        slow.tick();
        assertEquals(9, onlyView(views));
        rest.forEach(v -> gossipNote(slow.getNode(), v));
        rest.forEach(v -> assertEquals(Set.of(), v.getShunnedMembers()));

        // One that was shunned for what it did is told nothing
        var other = rest.getLast();
        assertTrue(other.shun(id).join());
        assertThrows(StatusRuntimeException.class, () -> other.new Service().rumors(said, id));
    }

    /** The view has just kept the member. This observer does not vote against it before its note can be here */
    @Test
    public void aMemberThatIsKeptHasTimeForItsNote() {
        var views = formed(8, 0.1);
        var slow = views.getLast().getNode();
        var alone = observers(views).stream().filter(v -> v.getNode() != slow).findFirst().orElseThrow();
        var join = joinOf(member(), alone).getNote();
        views.forEach(v -> assertTrue(v.addJoin(join)));
        views.forEach(this::vote);
        giveUp(alone, slow); // after its vote
        for (int i = 0; i < 300; i++) {
            alone.tick();
        }
        deliver(observers(views), views);
        finish(views, views);
        onlyView(views);
        assertEquals(Set.of(slow.getId()), alone.getShunnedMembers());

        for (int i = 0; i < roundsToAnswer(alone) + 39; i++) {
            alone.viewManagement.initiateViewChange();
            assertEquals(-1, alone.viewManagement.votedIn());
            alone.tick();
        }
        gossipNote(slow, alone);
        for (int i = 0; i < 300; i++) {
            alone.tick();
            alone.viewManagement.initiateViewChange();
        }
        assertEquals(-1, alone.viewManagement.votedIn(), "it has nothing to vote for any more");
    }

    /** A view that leaves the member out ends it. If it joins again it is like any other */
    @Test
    public void whatAMemberDidIsForgottenOnceItIsLeftOut() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var hostile = views.getLast().getNode().getId();
        assertTrue(view.shun(hostile).join());
        view.viewChange(() -> view.remove(hostile));
        assertEquals(Set.of(), view.getBannedMembers());
        assertEquals(Set.of(), view.getShunnedMembers());
    }

    /** What a member did is not undone by the others keeping it */
    @Test
    public void whoeverIsShunnedForWhatItDidStaysSo() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var alone = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        var others = views.stream().filter(v -> v != alone).map(View::getNode).toList();
        var hostile = others.get(0);
        var slow = others.get(1);
        var both = others.get(2);
        assertTrue(alone.shun(hostile.getId()).join());
        assertFalse(alone.shun(hostile.getId()).join(), "it is already");
        giveUp(alone, slow);
        giveUp(alone, both);
        assertEquals(Set.of(hostile.getId()), alone.getBannedMembers());
        assertTrue(alone.shun(both.getId()).join(), "until now it was only silent");
        assertFalse(alone.shun(both.getId()).join());
        var banned = Set.of(hostile.getId(), both.getId());
        assertEquals(banned, alone.getBannedMembers());

        oneJoins(views);
        gossipNote(hostile, alone);
        gossipNote(slow, alone);
        gossipNote(both, alone);
        assertEquals(banned, alone.getShunnedMembers());
        assertEquals(banned, alone.getBannedMembers());
        assertFalse(alone.getContext().isActive(hostile.getId()));
        assertFalse(alone.getContext().isActive(both.getId()));
        assertTrue(alone.getContext().isActive(slow.getId()));
    }

    /** As when the member has not answered an accusation in time */
    private void giveUp(View on, View.Node of) {
        on.stable(() -> on.gc(on.getContext().getMember(of.getId())));
    }

    private void oneJoins(List<View> views) {
        var before = onlyView(views);
        var join = joinOf(member(), views.getFirst()).getNote();
        views.forEach(v -> assertTrue(v.addJoin(join)));
        views.forEach(this::vote);
        deliver(observers(views), views);
        finish(views, views);
        assertEquals(before + 1, onlyView(views));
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

    /** The change with another observer that votes for it */
    private static ViewChange as(View observer, ViewChange change) {
        return change.toBuilder().setObserver(observer.getNode().getId().toDigeste()).setRun(observer.run()).build();
    }

    /** Those that have removed it may still pass the votes on to it. A view with itself in it would not be that of the others */
    @Test
    public void aMemberThatIsVotedOutDoesNotInstallTheView() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var out = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        var view = out.currentView();
        var announced = out.getCurrentViewId();
        var others = votedOut(out, observers, views);

        assertEquals(7, onlyView(others));
        assertEquals(view, out.currentView());
        assertEquals(announced, out.getCurrentViewId());
        assertEquals(8, out.getContext().size());
        out.finalizeViewChange(); // the votes are still there
        assertEquals(view, out.currentView());
        assertEquals(8, out.getContext().size());
    }

    /** It asks one that has removed it already, and that hands on what has decided it, but nothing else */
    @Test
    public void aMemberThatIsVotedOutIsToldByTheOthers() throws Exception {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var out = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        var others = views.stream().filter(v -> v != out).toList();
        var before = out.currentView();
        var told = out.votedOut();
        votedOut(out, observers, others);
        assertEquals(7, onlyView(others));
        assertFalse(told.isDone());

        var from = others.getFirst();
        var asks = SayWhat.newBuilder()
                          .setView(before.toDigeste())
                          .setNote(out.getNode().getNote().getWrapped())
                          .setGossip(out.commonDigests())
                          .build();
        var stranger = member().getId();
        assertThrows(StatusRuntimeException.class, () -> from.new Service().rumors(asks, stranger));
        var offers = SayWhat.newBuilder(asks).clearGossip().setOffer(out.offer().toDigeste()).build();
        assertThrows(StatusRuntimeException.class, () -> from.new Service().rumors(offers, stranger));
        assertEquals(Compared.DIFFERS, from.new Service().rumors(offers, out.getNodeId()).getCompared());
        var reply = from.new Service().rumors(asks, out.getNodeId());
        assertEquals(0, reply.getNotes().getUpdatesCount());
        reply.getObservations().getUpdatesList().forEach(said -> assertTrue(out.add(said)));
        out.finalizeViewChange();

        assertEquals(out.getCurrentViewId(), told.get(10, TimeUnit.SECONDS));
        assertEquals(before, out.currentView());
        assertTrue(others.stream().noneMatch(v -> v.votedOut().isDone()), "another was told");
        var again = SayWhat.newBuilder(asks).setGossip(out.commonDigests()).build();
        assertThrows(StatusRuntimeException.class, () -> from.new Service().rumors(again, out.getNodeId()),
                     "it has them all, and is no member");
    }

    /** One that has not installed the view yet is not told that it has the same, and gets the votes in the same exchange */
    @Test
    public void aMemberThatIsBehindGetsTheVotesWithItsOffer() {
        var views = formed(8, 0.1);
        var late = views.getLast();
        var others = views.subList(0, 7);
        oneJoins(others);
        assertNotEquals(others.getFirst().currentView(), late.currentView());

        var asked = new ArrayList<SayWhat>();
        var reply = late.ask(link(others.getFirst(), late, asked), 0, late.currentView(), false);
        assertEquals(2, asked.size());
        assertFalse(reply.getObservations().getUpdatesList().isEmpty());
        reply.getObservations().getUpdatesList().forEach(late::add);
        late.finalizeViewChange();
        assertEquals(others.getFirst().currentView(), late.currentView());
    }

    /** Nothing but the offer is sent as long as nobody has something new */
    @Test
    public void membersWithTheSameSendNoFilters() {
        var views = formed(8, 0.1);
        for (var view : views) {
            for (int ring = 0; ring < view.getContext().getRingCount(); ring++) {
                var asked = new ArrayList<SayWhat>();
                var reply = view.ask(link(successor(views, view, ring), view, asked), ring, view.currentView(), false);
                assertEquals(Gossip.newBuilder().setCompared(Compared.SAME).build(), reply);
                assertEquals(1, asked.size());
                assertFalse(asked.getFirst().hasGossip());
            }
        }
    }

    /** Whatever the other has more comes with the same exchange, and so does what the other lacks */
    @Test
    public void whatOnlyOneOfTheTwoHasIsExchangedAtOnce() {
        var changes = new LinkedHashMap<String, java.util.function.BiConsumer<List<View>, View>>();
        changes.put("vote", (views, has) -> {
            oneJoinIsAsked(views);
            has.add(vote(observers(views).stream().filter(v -> v != has).findFirst().orElseThrow()));
        });
        changes.put("join", (_, has) -> assertTrue(has.addJoin(note(member(), has.currentView(), has))));
        changes.put("accusation", (views, has) -> {
            var accused = views.stream()
                               .filter(v -> v != has && v != successor(views, has, 0) && v != predecessor(views, has, 0))
                               .findFirst()
                               .orElseThrow();
            accuse(views, has, has.getContext().getMember(accused.getNode().getId()));
        });
        changes.put("note", (views, has) -> {
            var other = views.stream()
                             .filter(v -> v != has && v != successor(views, has, 0) && v != predecessor(views, has, 0))
                             .findFirst()
                             .orElseThrow();
            other.getNode().nextNote();
            assertTrue(has.addToView(other.getNode().getNote()));
        });
        changes.forEach((what, change) -> {
            for (boolean asks : new boolean[] { true, false }) {
                var views = formed(8, 0.1);
                var has = views.getFirst();
                change.accept(views, has);
                var from = asks ? has : predecessor(views, has, 0);
                var to = asks ? successor(views, has, 0) : has;
                assertNotEquals(from.offer(), to.offer(), what);
                var asked = new ArrayList<SayWhat>();
                var reply = from.ask(link(to, from, asked), 0, from.currentView(), false);
                assertEquals(2, asked.size(), what);
                assertTrue(asked.getFirst().hasOffer() && !asked.getFirst().hasGossip(), what);
                assertTrue(asked.getLast().hasGossip() && !asked.getLast().hasOffer(), what);
                var lacks = asks ? from.updatesForDigests(reply)
                                 : Update.newBuilder()
                                         .addAllNotes(reply.getNotes().getUpdatesList())
                                         .addAllAccusations(reply.getAccusations().getUpdatesList())
                                         .addAllObservations(reply.getObservations().getUpdatesList())
                                         .addAllJoins(reply.getJoins().getUpdatesList())
                                         .build();
                assertEquals(1, switch (what) {
                    case "vote" -> lacks.getObservationsCount();
                    case "join" -> lacks.getJoinsCount();
                    case "accusation" -> lacks.getAccusationsCount();
                    default -> lacks.getNotesCount();
                }, what);
            }
        });
    }

    /** Some exchanges are full, whatever the offers would say */
    @Test
    public void aMemberThatAlwaysSaysTheSameIsSentTheFiltersNowAndThen() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var asked = new ArrayList<SayWhat>();
        var link = org.mockito.Mockito.mock(com.hellblazer.delos.fireflies.comm.gossip.Fireflies.class);
        org.mockito.Mockito.when(link.getMember())
                           .thenReturn(view.getContext().getMember(successor(views, view, 0).getNode().getId()));
        org.mockito.Mockito.when(link.gossip(org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
            asked.add(call.getArgument(0));
            return Gossip.newBuilder().setCompared(Compared.SAME).build();
        });
        for (int i = 0; i < 40 * View.FULL_EXCHANGE; i++) {
            view.gossip(link, 0, view.currentView());
        }
        assertEquals(40 * View.FULL_EXCHANGE, asked.size());
        var full = asked.stream().filter(SayWhat::hasGossip).count();
        assertTrue(full > 0 && full < 5 * View.FULL_EXCHANGE, "full: " + full);
    }

    /** One that says it differs, whatever it is sent, costs one more call and no more */
    @Test
    public void aMemberThatAlwaysDiffersIsAskedTwice() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var link = org.mockito.Mockito.mock(com.hellblazer.delos.fireflies.comm.gossip.Fireflies.class);
        org.mockito.Mockito.when(link.getMember()).thenReturn(successor(views, view, 0).getNode());
        org.mockito.Mockito.when(link.gossip(org.mockito.ArgumentMatchers.any()))
                           .thenReturn(Gossip.newBuilder().setCompared(Compared.DIFFERS).build());
        view.ask(link, 0, view.currentView(), false);
        org.mockito.Mockito.verify(link, org.mockito.Mockito.times(2)).gossip(org.mockito.ArgumentMatchers.any());
    }

    /** Whatever else an offer fails for is handled as before, and the member is not asked again */
    @Test
    public void anOfferThatFailsIsNotFollowedByTheFilters() {
        var views = formed(8, 0.1);
        var view = accuser(views);
        var ring = accusable(view);
        var member = view.getContext().getMember(successor(views, view, ring).getNode().getId());
        var link = org.mockito.Mockito.mock(com.hellblazer.delos.fireflies.comm.gossip.Fireflies.class);
        org.mockito.Mockito.when(link.getMember()).thenReturn(member);
        org.mockito.Mockito.when(link.gossip(org.mockito.ArgumentMatchers.any()))
                           .thenThrow(io.grpc.Status.UNAVAILABLE.asRuntimeException());
        assertNull(view.ask(link, ring, view.currentView(), false));
        org.mockito.Mockito.verify(link, org.mockito.Mockito.times(1)).gossip(org.mockito.ArgumentMatchers.any());
        assertTrue(member.isAccused());
    }

    /** One that fails with both is accused, and one that is told of another successor is not asked again */
    @Test
    public void aMemberThatFailsWithTheFiltersTooIsAccused() {
        var views = formed(8, 0.1);
        var view = accuser(views);
        var ring = accusable(view);
        var member = view.getContext().getMember(successor(views, view, ring).getNode().getId());
        var link = org.mockito.Mockito.mock(com.hellblazer.delos.fireflies.comm.gossip.Fireflies.class);
        org.mockito.Mockito.when(link.getMember()).thenReturn(member);
        var redirect = Gossip.newBuilder().setRedirect(views.getLast().getNode().getNote().getWrapped()).build();
        org.mockito.Mockito.when(link.gossip(org.mockito.ArgumentMatchers.any())).thenReturn(redirect);
        assertEquals(redirect, view.ask(link, ring, view.currentView(), false));
        org.mockito.Mockito.verify(link, org.mockito.Mockito.times(1)).gossip(org.mockito.ArgumentMatchers.any());
        assertFalse(member.isAccused());

        org.mockito.Mockito.reset(link);
        org.mockito.Mockito.when(link.getMember()).thenReturn(member);
        org.mockito.Mockito.when(link.gossip(org.mockito.ArgumentMatchers.any()))
                           .thenThrow(io.grpc.Status.INTERNAL.asRuntimeException());
        assertNull(view.ask(link, ring, view.currentView(), false));
        org.mockito.Mockito.verify(link, org.mockito.Mockito.times(2)).gossip(org.mockito.ArgumentMatchers.any());
        assertTrue(member.isAccused());
    }

    /** What is wrong here is no fault of the member that would have been asked */
    @Test
    public void aRequestThatCannotBeMadeAccusesNobody() {
        var views = formed(8, 0.1);
        var view = accuser(views);
        var ring = accusable(view);
        var member = view.getContext().getMember(successor(views, view, ring).getNode().getId());
        var link = org.mockito.Mockito.mock(com.hellblazer.delos.fireflies.comm.gossip.Fireflies.class);
        org.mockito.Mockito.when(link.getMember()).thenReturn(member);
        var broken = org.mockito.Mockito.mock(Participant.class);
        org.mockito.Mockito.when(broken.getId()).thenReturn(member().getId());
        org.mockito.Mockito.when(broken.getNote()).thenThrow(new IllegalStateException("broken here"));
        view.getContext().activate(broken);
        for (boolean full : new boolean[] { true, false }) {
            assertThrows(IllegalStateException.class, () -> view.ask(link, ring, view.currentView(), full));
        }
        assertFalse(member.isAccused());
    }

    /** One of a release before the offers cannot read a request without filters */
    @Test
    public void aMemberThatDoesNotKnowOffersGetsTheFilters() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var old = successor(views, view, 0);
        var asked = new ArrayList<SayWhat>();
        var link = org.mockito.Mockito.mock(com.hellblazer.delos.fireflies.comm.gossip.Fireflies.class);
        org.mockito.Mockito.when(link.getMember()).thenReturn(old.getNode());
        org.mockito.Mockito.when(link.gossip(org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
            asked.add(call.getArgument(0));
            try {
                return old.new Service().rumors(asked.getLast().toBuilder().clearOffer().build(), view.getNodeId());
            } catch (IllegalArgumentException e) {
                throw io.grpc.Status.INTERNAL.asRuntimeException(); // as the server makes of it
            }
        });
        var join = note(member(), old.currentView(), old);
        assertTrue(old.addJoin(join));
        var reply = view.ask(link, 0, view.currentView(), false);
        assertEquals(2, asked.size());
        assertEquals(List.of(join), reply.getJoins().getUpdatesList());
    }

    /** The offer stands for the four sets, whatever their order, and nothing passes from one kind to the next unseen */
    @Test
    public void anOfferIsOfTheSetsOfEachKind() {
        var a = ALGO.digest("a");
        var b = ALGO.digest("b");
        var c = ALGO.digest("c");
        var none = List.<Digest>of();
        var offer = View.offer(ALGO, List.of(List.of(a, b), List.of(c), none, none));
        assertEquals(offer, View.offer(ALGO, List.of(List.of(b, a), List.of(c), none, none)));
        assertEquals(6, Stream.of(List.of(List.of(a, b), List.of(c), none, none), List.of(List.of(a), List.of(b, c), none, none),
                                  List.of(List.of(a, b, c), none, none, none), List.of(List.of(a, b), none, List.of(c), none),
                                  List.of(List.of(a, b), none, none, none), List.of(none, none, none, none))
                              .map(kinds -> View.offer(ALGO, kinds))
                              .distinct()
                              .count());
    }

    private void oneJoinIsAsked(List<View> views) {
        var note = note(member(), views.getFirst().currentView(), views.getFirst());
        views.forEach(v -> assertTrue(v.addJoin(note)));
    }

    /** Calls of the one to the other, as they come */
    private static com.hellblazer.delos.fireflies.comm.gossip.Fireflies link(View to, View from, List<SayWhat> asked) {
        var link = org.mockito.Mockito.mock(com.hellblazer.delos.fireflies.comm.gossip.Fireflies.class);
        org.mockito.Mockito.when(link.getMember()).thenReturn(to.getNode());
        org.mockito.Mockito.when(link.gossip(org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
            asked.add(call.getArgument(0));
            return to.new Service().rumors(asked.getLast(), from.getNode().getId());
        });
        return link;
    }

    private static View successor(List<View> views, View of, int ring) {
        return viewOf(views, of.getContext().successor(ring, of.getNode(), _ -> true));
    }

    private static View predecessor(List<View> views, View of, int ring) {
        return viewOf(views, of.getContext().predecessor(ring, of.getNode(), _ -> true));
    }

    private static View viewOf(List<View> views, Participant member) {
        return views.stream().filter(v -> v.getNode().getId().equals(member.getId())).findFirst().orElseThrow();
    }

    /** What the application does then is not under the lock of the view, and may stop it */
    @Test
    public void anApplicationThatIsVotedOutCanStopItsView() throws Exception {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var out = views.stream().filter(v -> !observers.contains(v)).findFirst().orElseThrow();
        out.votedOut().cancel(true); // which is no other's
        var stopped = out.votedOut().thenRun(() -> {
            assertTrue(CompletableFuture.supplyAsync(() -> out.stable(() -> true), executor).join());
            out.stop();
        });
        votedOut(out, observers, views);
        stopped.get(10, TimeUnit.SECONDS);
        assertFalse(out.isStarted());
        assertTrue(out.votedOut().isDone());
    }

    @Test
    public void aViewThatIsStoppedTellsNothing() throws Exception {
        var out = formed(8, 0.1).getFirst();
        out.stop();
        out.tellVotedOut();
        assertThrows(TimeoutException.class, () -> out.votedOut().get(200, TimeUnit.MILLISECONDS));
    }

    /** What it said would count for nothing, and nobody joins through it */
    @Test
    public void anObserverThatIsVotedOutTakesNoMorePart() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var out = observers.getFirst();
        var waits = member();
        var asked = new Joining();
        out.viewManagement.join(joinOf(waits, out), waits.getId(), asked, 0);
        assertNull(asked.failure);
        var others = votedOut(out, observers.subList(1, observers.size()), views);

        assertEquals(7, onlyView(others));
        assertEquals(8, out.getContext().size());
        assertEquals(Status.Code.OUT_OF_RANGE, Status.fromThrowable(asked.failure).getCode());
        var late = member();
        var refused = new Joining();
        out.viewManagement.join(joinOf(late, out), late.getId(), refused, 0);
        assertEquals(Status.Code.OUT_OF_RANGE, Status.fromThrowable(refused.failure).getCode());
        var join = joinOf(late, out);
        var by = observers.getLast().getNode().getId();
        assertEquals(Status.Code.OUT_OF_RANGE,
                     assertThrows(StatusRuntimeException.class, () -> out.viewManagement.enjoin(join, by)).getStatus().getCode());

        assertThrows(StatusRuntimeException.class,
                     () -> out.viewManagement.seed(Registration.newBuilder().setView(out.bootstrapView().toDigeste()).build(),
                                                   late.getId()));

        out.addJoin(join.getNote());
        out.viewManagement.maybeViewChange();
        out.viewManagement.initiateViewChange();
        for (int i = 0; i < 1_000; i++) {
            out.tick();
        }
        assertNull(voteOf(out), "a vote on a view that it is not in");
    }

    /** It can still have to vote for this ballot, and then for the same as the others */
    @Test
    public void allListTheSameObserversOfAViewWithoutOneOfThem() {
        var views = formed(8, 0.1);
        for (var out : views) {
            var leaving = List.of(out.getNode().getId());
            assertEquals(1, views.stream().map(v -> v.viewManagement.ballot(leaving, List.of())).distinct().count());
        }
    }

    /** It is voted out after the first check of the call, which then waits for the view */
    @Test
    public void aMemberThatAsksWhileItsObserverIsVotedOutIsRefused() throws Exception {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var out = observers.getFirst();
        var member = observers.getLast().getNode();
        var asked = new Joining();
        var join = Join.newBuilder().setView(out.currentView().toDigeste()).setNote(member.getNote().getWrapped()).build();
        var held = new AtomicReference<Thread>();
        out.viewChange(() -> {
            held.set(Thread.ofVirtual().start(() -> out.viewManagement.join(join, member.getId(), asked, 0)));
            assertTrue(Utils.waitForCondition(10_000, () -> held.get().getState() == Thread.State.WAITING
            || held.get().getState() == Thread.State.TIMED_WAITING));
            out.viewManagement.leave();
        });
        held.get().join();
        assertNotNull(asked.failure, "it was given the view that it is in no more");
        assertEquals(Status.Code.OUT_OF_RANGE, Status.fromThrowable(asked.failure).getCode());
    }

    /** The observers vote for the view without the member, and all get the votes. @return the other members */
    private List<View> votedOut(View out, List<View> observers, List<View> views) {
        var id = out.getNode().getId();
        var ballot = observers.getFirst().viewManagement.ballot(List.of(id), List.of());
        var votes = observers.stream()
                             .map(v -> signed(v, ViewChange.newBuilder()
                                                           .setObserver(v.getNode().getId().toDigeste())
                                                           .setCurrent(v.currentView().toDigeste())
                                                           .setRun(v.run())
                                                           .addLeaves(id.toDigeste())
                                                           .addAllObservers(ballot.observers().stream().map(Observing::toProto).toList())
                                                           .build()))
                             .toList();
        views.forEach(v -> votes.forEach(v::add));
        observers.forEach(View::finalizeViewChange);
        pass(observers, views);
        views.forEach(View::finalizeViewChange);
        return views.stream().filter(v -> v != out).toList();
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

    /** @return what the member has confirmed in the attempt, or null */
    private static ViewVotes.Said confirmationOf(View view, int attempt) {
        return view.votes.at(ViewVotes.levelOf(attempt, true))
                         .stream()
                         .filter(said -> said.observer.equals(view.getNode().getId()))
                         .findFirst()
                         .orElse(null);
    }

    /** Have each confirm the votes it has, when it has waited long enough for those that are missing */
    private static void confirm(List<View> observers) {
        for (var view : observers) {
            var attempt = view.viewManagement.votedIn();
            assertTrue(attempt >= 0);
            for (int i = 0; i < 2 * View.MAX_UNDECIDED && confirmationOf(view, attempt) == null; i++) {
                view.finalizeViewChange();
            }
            assertNotNull(confirmationOf(view, attempt));
        }
    }

    /** Give all that the ones hold to the others */
    private static void pass(List<View> from, List<View> to) {
        var said = from.stream()
                       .flatMap(v -> v.votes.toPassOn().stream())
                       .sorted(Comparator.comparingInt(s -> s.level))
                       .map(ViewVotes.Said::signed)
                       .distinct()
                       .toList();
        to.forEach(v -> said.forEach(v::add));
    }

    /** The ones have the votes. They confirm them, and all hear of it */
    private static void finish(List<View> of, List<View> views) {
        of.forEach(View::finalizeViewChange);
        pass(of, views);
        of.forEach(View::finalizeViewChange);
    }

    private void deliver(List<View> observers, List<View> views) {
        var votes = observers.stream().map(this::vote).toList();
        views.forEach(v -> votes.forEach(v::add));
    }

    /** @return the number of members of the one view that all have */
    private static int onlyView(List<View> views) {
        assertEquals(1, views.stream().map(View::currentView).distinct().count(), "the members have different views");
        assertEquals(1, views.stream().map(v -> v.getContext().size()).distinct().count());
        assertEquals(1, views.stream().map(v -> v.viewManagement.chained).distinct().count());
        views.forEach(v -> assertEquals(v.viewManagement.observers(),
                                        new HashSet<>(v.viewManagement.chained.observers().stream().map(Observing::id).toList()),
                                        "the vote has listed other observers"));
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
            var store = new Kept();
            stores.put(member.getId(), store);
            var parameters = Parameters.newBuilder().setRebuttalTime(rebuttalTime).setQuietTime(quietTime).build();
            views.add(timers == null ? new View(context, member, "0", EventValidation.NONE, verifiers, comms, parameters,
                                                comms, ALGO, metrics, store)
                                     : new View(context, member, "0", EventValidation.NONE, verifiers, comms, parameters,
                                                comms, ALGO, metrics, store, executor, timers.get()));
            known.put(views.getLast(), keys);
            routers.put(views.getLast(), comms);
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
        for (var view : views) {
            var listed = views.stream()
                              .filter(v -> view.viewManagement.isObserver(v.getNode().getId()))
                              .map(v -> new Observing(v.getNode().getId(), view.lastEstablishment(v.getNode().getId()), v.run()))
                              .sorted(Comparator.comparing(Observing::id))
                              .toList();
            view.viewManagement.chained = new Binding.Chained(ALGO.getOrigin(), 0, ALGO.getOrigin(), listed);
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
        return accusables(view).findFirst().orElseThrow();
    }

    /** The first that can accuse its successor on some ring. By chance there can be one that cannot */
    private static View accuser(List<View> views) {
        return views.stream().filter(v -> accusables(v).findFirst().isPresent()).findFirst().orElseThrow();
    }

    private static java.util.stream.IntStream accusables(View view) {
        var context = view.getContext();
        return java.util.stream.IntStream.range(0, context.getRingCount())
                                         .filter(r -> !context.successor(r, view.getNode(), context::isActive)
                                                              .isDisabled(r));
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

    /** What shuns a member for silence ends with a later note of it, in the same view */
    @Test
    public void aShunnedMemberComesBackWithALaterNote() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var slow = views.getLast().getNode();
        var before = slow.getNote();
        silence(views, view, slow);

        view.addToView(before);
        gossipNote(slow, view);
        assertEquals(Set.of(slow.getId()), view.getShunnedMembers(), "that note was accused");
        assertFalse(view.getContext().isActive(slow.getId()), "that note was accused");
        var observers = view.viewManagement.observers();
        slow.nextNote();
        gossipNote(slow, view);
        assertEquals(observers, view.viewManagement.observers());
        assertEquals(Set.of(), view.getShunnedMembers());
        assertTrue(view.getContext().isActive(slow.getId()));
        assertFalse(view.getContext().getMember(slow.getId()).isAccused());
    }

    /** That it answers does not undo what it did. Holds today, and has to stay so */
    @Test
    public void aMemberShunnedForWhatItDidStaysShunned() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var hostile = views.getLast().getNode();
        assertTrue(view.shun(hostile.getId()).join());
        hostile.nextNote();
        gossipNote(hostile, view);
        assertEquals(Set.of(hostile.getId()), view.getShunnedMembers());
        assertFalse(view.getContext().isActive(hostile.getId()));
    }

    /** It was silent before that, and is back with a later note. The silence must not hide the cause */
    @Test
    public void aSilentMemberThatIsShunnedForWhatItDidStaysShunned() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var hostile = views.getLast().getNode();
        silence(views, view, hostile);
        assertTrue(view.shun(hostile.getId()).join(), "the cause is not recorded");
        hostile.nextNote();
        gossipNote(hostile, view);
        assertEquals(Set.of(hostile.getId()), view.getShunnedMembers());
        assertFalse(view.getContext().isActive(hostile.getId()));
    }

    /** The member has not heard of it. It answers with a note that comes after the one held */
    @Test
    public void aMemberThatIsAskedComesBack() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var other = views.getLast();
        giveUp(view, other.getNode());
        var before = other.getNode().getNote();
        reconcile(view, other);
        assertTrue(takesPart(view, other));
        assertNotEquals(before.getHash(), other.getNode().getNote().getHash());
        assertEquals(before.currentView(), other.getNode().getNote().currentView());
    }

    /** As after a partition that has healed */
    @Test
    public void bothComeBackIfOneOfThemAsks() {
        var views = formed(8, 0.1);
        var one = views.getFirst();
        var two = views.getLast();
        giveUp(one, two.getNode());
        giveUp(two, one.getNode());
        reconcile(one, two);
        assertTrue(takesPart(one, two));
        assertTrue(takesPart(two, one));
    }

    /** Nobody else has to be asked for a note that is there already */
    @Test
    public void aLaterNoteThatIsThereWillDo() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var other = views.getLast();
        giveUp(view, other.getNode());
        other.getNode().nextNote();
        var present = other.getNode().getNote();
        reconcile(view, other);
        assertTrue(takesPart(view, other));
        assertSame(present, other.getNode().getNote());
    }

    @Test
    public void whoeverIsShunnedForWhatItDidIsNotAskedNorAnswered() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var hostile = views.getLast();
        assertTrue(view.shun(hostile.getNode().getId()).join());
        var held = view.getContext().getMember(hostile.getNode().getId()).getNote();
        hostile.getNode().nextNote();
        var refused = assertThrows(StatusRuntimeException.class, () -> reconcile(hostile, view));
        assertEquals(Status.Code.UNKNOWN, refused.getStatus().getCode());
        reconcile(view, hostile); // not that it would
        assertFalse(view.getContext().isActive(hostile.getNode().getId()));
        assertSame(held, view.getContext().getMember(hostile.getNode().getId()).getNote());
    }

    @Test
    public void nothingIsTakenOfAnotherView() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var other = views.getLast();
        giveUp(view, other.getNode());
        other.getNode().nextNote();
        var refused = assertThrows(StatusRuntimeException.class, () -> other.reconcile(view.getNode().getId(), said ->
        view.new Service().reconcile(said.toBuilder().setView(ALGO.digest("another").toDigeste()).build(),
                                     other.getNode().getId())));
        assertEquals(Status.Code.FAILED_PRECONDITION, refused.getStatus().getCode());
        assertFalse(view.getContext().isActive(other.getNode().getId()));
    }

    /** Else one that has the note of another member could say that this one is back */
    @Test
    public void onlyTheMemberItselfSaysThatItIsBack() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var lost = views.getLast();
        var liar = views.get(1);
        giveUp(view, lost.getNode());
        lost.getNode().nextNote();
        liar.reconcile(view.getNode().getId(), said ->
        view.new Service().reconcile(said.toBuilder().setNote(lost.getNode().getNote().getWrapped()).build(),
                                     liar.getNode().getId()));
        assertFalse(view.getContext().isActive(lost.getNode().getId()));
    }

    /** One note is enough for all that ask at about the same time */
    @Test
    public void aMemberThatManyAskMakesOneNote() {
        var views = formed(8, 0.1);
        var lost = views.getLast();
        var others = views.subList(0, 7);
        others.forEach(v -> giveUp(v, lost.getNode()));
        var before = lost.getNode().getNote().getEpoch();
        others.forEach(v -> reconcile(v, lost));
        assertEquals(before + 1, lost.getNode().getNote().getEpoch());
        assertTrue(others.stream().allMatch(v -> takesPart(v, lost)));
    }

    /** It could have a member make notes without end, or choose their epoch */
    @Test
    public void aFaultyMemberCannotHaveNotesMade() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var liar = views.getLast();
        var from = liar.getNode().getId();
        var service = view.new Service();
        UnaryOperator<SignedNote> forged = note -> note.toBuilder()
                                                       .setNote(note.getNote().toBuilder().setEpoch(1_000_000))
                                                       .build();
        var own = view.getNode().getNote();
        liar.reconcile(view.getNode().getId(), said -> service.reconcile(
        said.toBuilder().setShunned(true).setHeld(forged.apply(own.getWrapped())).build(), from));
        assertSame(own, view.getNode().getNote(), "that is not its signature");
        liar.reconcile(view.getNode().getId(), said -> service.reconcile(
        said.toBuilder().setShunned(true).setHeld(liar.getNode().getNote().getWrapped()).build(), from));
        assertSame(own, view.getNode().getNote(), "that is not its note");

        for (int i = 0; i < 100; i++) {
            liar.reconcile(view.getNode().getId(), said -> service.reconcile(
            said.toBuilder().setShunned(true).setHeld(view.getNode().getNote().getWrapped()).build(), from));
            view.tick();
        }
        var made = view.getNode().getNote().getEpoch() - own.getEpoch();
        assertTrue(made > 0 && made <= 100 / View.RECONCILE_ROUNDS + 1, "notes made: " + made);
    }

    /** It is given up on as its later note comes in. Whichever is first, it is not left inactive without being shunned */
    @Test
    public void whoeverIsGivenUpOnAsItsNoteComesIsOneOrTheOther() throws Exception {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var node = views.get(1).getNode();
        var id = node.getId();
        var member = view.getContext().getMember(id);
        for (int i = 0; i < 6_000; i++) {
            node.nextNote();
            var start = new CountDownLatch(1);
            var note = CompletableFuture.runAsync(() -> {
                start.countDown();
                gossipNote(node, view);
            });
            start.await();
            for (var at = System.nanoTime() + i % 300 * 2_000L; System.nanoTime() < at; ) {
                Thread.onSpinWait();
            }
            view.stable(() -> view.gc(member));
            note.join();
            assertEquals(view.getContext().isActive(id), view.getShunnedMembers().isEmpty(), "in round " + i);
        }
    }

    /** Its process has started again before the others gave up on it, or after. It joins the view that it is in */
    @Test
    public void aSilentMemberThatJoinsAgainIsBack() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var again = views.stream().filter(v -> !o.contains(v)).findFirst().orElseThrow().getNode().getId();
        o.forEach(v -> giveUp(v, nodeOf(views, again)));
        for (var observer : o) {
            var asked = new Joining();
            observer.viewManagement.join(joinOf(members.get(again), observer), again, asked, 0);
            assertNotNull(asked.gateway);
            assertEquals(Set.of(), observer.getShunnedMembers());
            assertTrue(observer.getContext().isActive(again));
        }
    }

    /** Its note is of an earlier view, or of one before the note held. The accusations go all the same */
    @Test
    public void aSilentMemberThatJoinsAgainWithAnOldNoteCanBeAccusedAnew() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var observer = o.getFirst();
        var node = views.stream().filter(v -> !o.contains(v)).findFirst().orElseThrow().getNode();
        silence(views, observer, node);
        var member = observer.getContext().getMember(node.getId());
        var asked = new Joining();
        var join = Join.newBuilder()
                       .setView(observer.currentView().toDigeste())
                       .setNote(note(members.get(node.getId()), ALGO.digest("an earlier view"), observer))
                       .build();
        observer.viewManagement.join(join, node.getId(), asked, 0);
        assertNotNull(asked.gateway);
        assertTrue(observer.getContext().isActive(node.getId()));
        assertFalse(member.isAccused());
        silence(views, observer, node);
    }

    /** A member that is no observer */
    private static View other(List<View> views) {
        var o = observers(views);
        return views.stream().filter(v -> !o.contains(v)).findFirst().orElseThrow();
    }

    /** What the process asks with that was started as this run */
    private Join joinAs(Digest id, View view, String run, long epoch) {
        var member = members.get(id);
        joinOf(member, view); // its keys are known
        return Join.newBuilder()
                   .setView(view.currentView().toDigeste())
                   .setNote(noteAs(id, view, run, epoch))
                   .build();
    }

    private SignedNote noteAs(Digest id, View view, String run, long epoch) {
        var member = members.get(id);
        var note = note(member, view.currentView(), view, epoch).getNote()
                                                                .toBuilder()
                                                                .setRun(ByteString.copyFromUtf8(run))
                                                                .build();
        return SignedNote.newBuilder().setNote(note).setSignature(member.sign(note.toByteString()).toSig()).build();
    }

    private static Joining ask(View observer, Join join, Digest from) {
        var asked = new Joining();
        observer.viewManagement.join(join, from, asked, 0);
        return asked;
    }

    private static void assertHeld(Joining asked) {
        assertNull(asked.gateway, "it waits for the next view");
        assertNull(asked.failure);
    }

    private static String runOf(View view, Digest id) {
        return view.getContext().getMember(id).getNote().getRun().toStringUtf8();
    }

    private static void ticks(View view, int rounds) {
        for (int i = 0; i < rounds; i++) {
            view.tick();
        }
    }

    /** It has joined and is back. However long that is ago, it can start again as often as it likes */
    @Test
    public void aMemberCanStartAgainMoreThanOnceInAView() {
        var views = formed(8, 0.1);
        var id = other(views).getNode().getId();
        for (var observer : observers(views)) {
            for (int start = 1; start <= 3; start++) {
                var run = "run " + start;
                assertNotNull(ask(observer, joinAs(id, observer, run, 100), id).gateway, run);
                assertEquals(run, runOf(observer, id));
                assertTrue(observer.addToView(new NoteWrapper(noteAs(id, observer, run, 101), ALGO)));
                ticks(observer, 1_000);
                assertEquals(Set.of(), observer.getShunnedMembers(), run);
            }
        }
    }

    /** Nobody accuses it, and the others would have nothing to vote for if one of them keeps it waiting */
    @Test
    public void whoeverAsksToJoinAndIsNotBackInTimeIsGivenUpOn() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var id = other(views).getNode().getId();
        assertNotNull(ask(observer, joinAs(id, observer, "again", 0), id).gateway);
        assertEquals(Set.of(), observer.getShunnedMembers());
        var asked = new ArrayList<Joining>();
        for (int i = 0; i < 1_000 && observer.getShunnedMembers().isEmpty(); i++) {
            asked.add(ask(observer, joinAs(id, observer, "again", 0), id)); // which does not give it more time
            observer.tick();
        }
        assertEquals(Set.of(id), observer.getShunnedMembers());
        assertHeld(asked.getLast());
        assertHeld(ask(observer, joinAs(id, observer, "once more", 0), id));
        assertEquals(Set.of(id), observer.getShunnedMembers());

        // It got enough answers of the others, and is heard after all
        assertTrue(observer.addToView(new NoteWrapper(noteAs(id, observer, "again", 200), ALGO)));
        assertEquals(Set.of(), observer.getShunnedMembers());
        assertNotNull(ask(observer, joinAs(id, observer, "once more", 0), id).gateway);
    }

    @Test
    public void anObserverAnswersOnlyInTheFirstHalfOfTheTime() throws Exception {
        rebuttalTime = Duration.ofSeconds(4);
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var id = other(views).getNode().getId();
        assertNotNull(ask(observer, joinAs(id, observer, "one", 100), id).gateway);
        assertNotNull(ask(observer, joinAs(id, observer, "two", 0), id).gateway, "it asks again at once");
        assertEquals("two", runOf(observer, id), "that is the one that runs");
        ticks(observer, 1_000);
        assertEquals(Set.of(), observer.getShunnedMembers(), "the rounds alone are not enough");
        Thread.sleep(2_200);
        assertHeld(ask(observer, joinAs(id, observer, "two", 0), id));
        assertEquals(Set.of(), observer.getShunnedMembers());
        Thread.sleep(2_200);
        ticks(observer, 100);
        assertEquals(Set.of(id), observer.getShunnedMembers());
    }

    /** One of the others may still pass it on */
    @Test
    public void aNoteOfTheRunBeforeDoesNotSayThatTheMemberIsBack() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var id = other(views).getNode().getId();
        assertNotNull(ask(observer, joinAs(id, observer, "after", 0), id).gateway);
        observer.addToView(new NoteWrapper(noteAs(id, observer, "before", 1_000), ALGO));
        ticks(observer, 1_000);
        assertEquals(Set.of(id), observer.getShunnedMembers());
    }

    /** What it asks to join with, handled only now */
    private static Join lateCallOf(View node, View observer) {
        return Join.newBuilder()
                   .setView(observer.currentView().toDigeste())
                   .setNote(node.getNode().getNote().getWrapped())
                   .build();
    }

    /** Only one that has joined exchanges anything but joins */
    @Test
    public void aMemberThatIsHeardItselfIsBack() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var node = other(views);
        var id = node.getNode().getId();
        var call = lateCallOf(node, observer);
        node.getNode().nextNote();
        assertTrue(observer.addToView(node.getNode().getNote()), "in with the answers of the others");
        assertNotNull(ask(observer, call, id).gateway);
        reconcile(node, observer);
        ticks(observer, 1_000);
        assertEquals(Set.of(), observer.getShunnedMembers());
    }

    /** One observer has voted to leave a member out, and this member waits for the others. Then the member is back */
    @Test
    public void nobodyIsMissedOnceTheChangeIsGone() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var node = other(views);
        var waits = views.stream().filter(v -> v != node && !o.contains(v)).findFirst().orElseThrow();
        giveUp(o.getFirst(), node.getNode());
        giveUp(waits, node.getNode());
        observe(waits, o.getFirst());
        waits.viewManagement.maybeViewChange();
        assertTrue(waits.hasOngoingViewChange());
        var rounds = (int) (2 * waits.viewManagement.mostRoundsToWait() + 100);
        ticks(waits, rounds);
        assertEquals(4, o.size());
        assertEquals(3, waits.getMissingVoters().size());

        reconcile(waits, node);
        assertTrue(takesPart(waits, node));
        ticks(waits, 2 * waits.getContext().timeToLive()); // until it counts the votes the next time
        for (int i = 0; i < rounds; i++) {
            waits.tick();
            assertEquals(Set.of(), waits.getShunnedMembers());
            assertEquals(Set.of(), waits.getMissingVoters());
        }
    }

    /** Its vote stands, but nobody owes it another */
    @Test
    public void aVoterMissesNobodyOnceTheChangeIsGone() {
        var views = formed(8, 0.1);
        var voter = observers(views).getFirst();
        var node = other(views);
        giveUp(voter, node.getNode());
        vote(voter);
        voter.viewManagement.maybeViewChange();
        var rounds = (int) (2 * voter.viewManagement.mostRoundsToWait() + 100);
        ticks(voter, rounds);
        assertEquals(3, voter.getMissingVoters().size());

        node.getNode().nextNote();
        voter.addToView(node.getNode().getNote());
        assertTrue(takesPart(voter, node));
        ticks(voter, 2 * voter.getContext().timeToLive());
        for (int i = 0; i < rounds; i++) {
            voter.tick();
            assertEquals(Set.of(), voter.getMissingVoters());
        }
    }

    @Test
    public void aMemberThatGossipsIsBack() {
        var views = formed(8, 0.1);
        var o = observers(views);
        for (var observer : o) {
            for (int ring = 0; ring < observer.getContext().getRingCount(); ring++) {
                var id = observer.getContext().predecessor(ring, observer.getNode(), _ -> true).getId();
                var node = views.stream().filter(v -> v.getNode().getId().equals(id)).findFirst().orElseThrow();
                if (o.contains(node)) {
                    continue;
                }
                var call = lateCallOf(node, observer);
                node.getNode().nextNote();
                assertTrue(observer.addToView(node.getNode().getNote()), "in with the answers of the others");
                assertNotNull(ask(observer, call, id).gateway);
                observer.new Service().rumors(SayWhat.newBuilder()
                                                     .setView(node.currentView().toDigeste())
                                                     .setNote(node.getNode().getNote().getWrapped())
                                                     .setRing(ring)
                                                     .setGossip(node.commonDigests())
                                                     .build(), id);
                ticks(observer, 1_000);
                assertEquals(Set.of(), observer.getShunnedMembers());
                return;
            }
        }
        fail("no observer is asked by one that is none");
    }

    /** Its later note was here before its call was. It has nothing more to say, so it has to be asked */
    @Test
    public void aMemberThatIsInAsItsCallIsHandledIsNotGivenUpOn() throws Exception {
        rebuttalTime = Duration.ofMillis(800);
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var node = other(views);
        var id = node.getNode().getId();
        var call = lateCallOf(node, observer);
        node.getNode().nextNote();
        assertTrue(observer.addToView(node.getNode().getNote()));
        assertNotNull(ask(observer, call, id).gateway);
        routers.get(observer).start();
        routers.get(node).start();
        var end = System.nanoTime() + 2 * rebuttalTime.toNanos();
        while (System.nanoTime() < end) {
            observer.tick();
            Thread.sleep(2);
        }
        assertEquals(Set.of(), observer.getShunnedMembers());

        // The same call, but the member is gone
        routers.get(node).close(Duration.ZERO);
        assertNotNull(ask(observer, call, id).gateway);
        assertTrue(Utils.waitForCondition(10_000, 2, () -> {
            observer.tick();
            return observer.getShunnedMembers().equals(Set.of(id));
        }));
    }

    /** Two of four want it to leave the view that let it in. The other two are t + 1, and know of nothing */
    @Test
    public void aCallForTheViewBeforeIsAnsweredForAShortTimeOnly() {
        var views = formed(8, 0.1);
        var joiner = member();
        var join = joinOf(joiner, views.getFirst());
        views.forEach(v -> assertTrue(v.addJoin(join.getNote())));
        views.forEach(this::vote);
        deliver(observers(views), views);
        finish(views, views);
        assertEquals(9, onlyView(views));
        var observer = observers(views).getFirst();
        assertNotNull(ask(observer, join, joiner.getId()).gateway, "it was let in with this view");
        ticks(observer, 1_000);
        var refused = ask(observer, join, joiner.getId());
        assertNull(refused.gateway);
        assertEquals(Status.Code.OUT_OF_RANGE, Status.fromThrowable(refused.failure).getCode());
    }

    /** Two have voted to leave it out, and the others know of nothing. Nobody else comes or goes */
    @Test
    public void aMemberThatOnlySomeTakeBackDoesNotWaitForEver() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var out = other(views);
        var id = out.getNode().getId();
        var against = o.subList(0, 2);
        var others = o.subList(2, 4);
        against.forEach(v -> giveUp(v, out.getNode()));
        against.forEach(this::vote);
        against.forEach(v -> assertHeld(ask(v, joinAs(id, v, "again", 0), id)));
        others.forEach(v -> assertNotNull(ask(v, joinAs(id, v, "again", 0), id).gateway));
        assertTrue(Binding.present(4, 1, 4, false, true) > others.size(), "it does not go on with these");
        others.forEach(v -> ticks(v, 1_000));
        others.forEach(v -> assertEquals(Set.of(id), v.getShunnedMembers()));
        deliver(others, o);
        pass(o, o);
        finish(o, o);
        assertEquals(7, onlyView(o));
    }

    /** What it is about to vote for counts as well as what it has voted for */
    @Test
    public void whoeverHasToVoteAgainstAMemberNextDoesNotTakeItBack() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var id = other(views).getNode().getId();
        observer.viewManagement.voteAgain(1, new ViewManagement.Ballot(observer.currentView(), List.of(id), List.of(),
                                                                       List.of(), ALGO));
        assertHeld(ask(observer, joinAs(id, observer, "again", 0), id));
    }

    /** No view can leave it out, so nobody has to wait for one */
    @Test
    public void aMemberThatIsNeededForTheNextViewIsAlwaysTakenBack() {
        var views = formed(3, 0.1);
        var observer = views.getFirst();
        var id = views.getLast().getNode().getId();
        assertFalse(observer.viewManagement.canChangeWithout(id));
        giveUp(observer, views.getLast().getNode());
        vote(observer);
        for (int start = 0; start < 3; start++) {
            assertNotNull(ask(observer, joinAs(id, observer, "run " + start, 0), id).gateway);
            assertEquals(Set.of(), observer.getShunnedMembers());
            ticks(observer, 1_000);
            assertEquals(Set.of(id), observer.getShunnedMembers());
        }
    }

    /** Two of four observers cannot leave out the others, whatever they have voted for */
    @Test
    public void observersThatTheViewNeedsAreTakenBackAfterTheVote() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var one = o.get(2).getNode();
        var two = o.get(3).getNode();
        var observer = o.getFirst();
        giveUp(observer, one);
        assertEquals(1, vote(observer).getChange().getLeavesCount());
        assertHeld(ask(observer, joinAs(one.getId(), observer, "again", 0), one.getId()));

        giveUp(observer, two);
        assertFalse(observer.viewManagement.canChangeWithout(one.getId()));
        for (var id : List.of(one.getId(), two.getId())) {
            assertNotNull(ask(observer, joinAs(id, observer, "again", 0), id).gateway);
        }
        assertEquals(Set.of(), observer.getShunnedMembers());

        // Both still have to come back, so neither can be left out for the other
        assertFalse(observer.viewManagement.canChangeWithout(one.getId()));
        assertTrue(observer.addToView(new NoteWrapper(noteAs(two.getId(), observer, "again", 200), ALGO)));
        assertEquals(!runOf(observer, two.getId()).equals(listedRun(observer, two.getId())),
                     !observer.viewManagement.canChangeWithout(one.getId()), "another run does not vote");
    }

    private static String listedRun(View view, Digest id) {
        return view.viewManagement.chained.observers().stream().filter(l -> l.id().equals(id)).findFirst().orElseThrow()
                                          .run().toStringUtf8();
    }

    /** A view of two stays as it is for ever, and nobody can join it. The one of four goes on once one more is back */
    @Test
    public void nobodyVotesForAViewThatCouldNotChangeAgain() {
        for (int size : List.of(4, 5)) {
            var views = formed(size, 0.1);
            var o = observers(views);
            var observer = o.getFirst();
            giveUp(observer, o.get(2).getNode());
            giveUp(observer, o.get(3).getNode());
            ticks(observer, 1_000);
            observer.viewManagement.initiateViewChange();
            if (size == 4) {
                assertNull(voteOf(observer));
            } else {
                assertEquals(2, voteOf(observer).getChange().getLeavesCount());
            }
        }
    }

    /** It knows of its vote, but not why it has voted so. It would have nothing to vote for if that attempt fails */
    @Test
    public void whoeverRefusesAMemberAfterItsOwnRestartGivesUpOnIt() throws Exception {
        var views = formed(8, 0.1);
        var before = observers(views).getFirst();
        var id = other(views).getNode().getId();
        giveUp(before, other(views).getNode());
        vote(before);
        var again = restarted(before, stores.get(before.getNode().getId()));
        assertEquals(Set.of(), again.getShunnedMembers());
        assertHeld(ask(again, joinAs(id, again, "again", 0), id));
        for (int i = 0; i < 100 && again.getShunnedMembers().isEmpty(); i++) {
            Thread.sleep(100); // rebuttalTime is that of a View by default
            ticks(again, 100);
        }
        assertEquals(Set.of(id), again.getShunnedMembers());
    }

    /** It takes an answer for another view than it has asked for as a sign that it was let in there */
    @Test
    public void aMemberThatAsksForAnEarlierViewIsRefused() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var observer = o.getFirst();
        var id = other(views).getNode().getId();
        var before = joinAs(id, observer, "again", 0);
        var joiner = member();
        var join = joinOf(joiner, observer);
        views.forEach(v -> assertTrue(v.addJoin(join.getNote())));
        views.forEach(this::vote);
        deliver(o, views);
        finish(views, views);
        assertEquals(9, onlyView(views));
        var again = observers(views).getFirst();
        var refused = ask(again, before, id);
        assertNull(refused.gateway);
        assertEquals(Status.Code.OUT_OF_RANGE, Status.fromThrowable(refused.failure).getCode());
        assertNotNull(ask(again, join, joiner.getId()).gateway, "that one was let in with this view");
    }

    /** It may have said that the member is to leave */
    @Test
    public void anObserverThatDoesNotKnowWhatItHasVotedForDoesNotAnswerAMember() throws Exception {
        var views = formed(8, 0.1);
        var before = observers(views).getFirst();
        var id = other(views).getNode().getId();
        var again = restarted(before, new Kept());
        assertFalse(again.viewManagement.mayVote());
        var refused = ask(again, joinAs(id, again, "again", 0), id);
        assertNull(refused.gateway);
        assertEquals(Status.Code.FAILED_PRECONDITION, Status.fromThrowable(refused.failure).getCode());
    }

    /** Or it would take the one that has voted against it for one that is dead */
    @Test
    public void aMemberIsIntroducedAlsoToTheObserversThatWereSilent() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var seed = o.getFirst();
        var id = other(views).getNode().getId();
        giveUp(seed, o.get(1).getNode());
        assertTrue(seed.shun(o.get(2).getNode().getId()).join());
        assertEquals(3, introductions(seed, id)); // itself, the silent one and the last
        assertEquals(2, introductions(seed, member().getId()), "a stranger needs those that are there");
    }

    private int introductions(View seed, Digest id) {
        var note = joinOf(members.get(id), seed).getNote();
        return seed.viewManagement.seed(
        Registration.newBuilder().setView(seed.viewManagement.bootstrapView.toDigeste()).setNote(note).build(), id).getIntroductionsCount();
    }

    /** The others tell each other its notes, and take a later one for a sign that it is in */
    @Test
    public void aJoinerAsksWithOneNoteForAView() {
        var node = formed(8, 0.1).getFirst().getNode();
        var next = ALGO.digest("the next view");
        node.noteToJoin(next);
        var note = node.getNote();
        assertEquals(next, note.currentView());
        node.noteToJoin(next);
        assertSame(note, node.getNote());
        node.noteToJoin(ALGO.digest("another view"));
        assertTrue(node.getNote().getEpoch() > note.getEpoch());
    }

    @Test
    public void whoeverHasALaterNoteIsNotGivenUpOnForTheOneBefore() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var node = views.getLast().getNode();
        var member = view.getContext().getMember(node.getId());
        var before = member.getNote();
        node.nextNote();
        assertTrue(view.addToView(node.getNote()));
        view.stable(() -> view.gc(member, before));
        assertEquals(Set.of(), view.getShunnedMembers());
        assertFalse(member.isAccused());
        view.stable(() -> view.gc(member, member.getNote()));
        assertEquals(Set.of(node.getId()), view.getShunnedMembers());
    }

    /** It would make a note for each that asks, member or not */
    @Test
    public void aStrangerCannotHaveNotesMade() {
        var views = formed(8, 0.1);
        var view = views.getFirst();
        var stranger = member();
        var own = view.getNode().getNote();
        var said = Estranged.newBuilder()
                            .setView(view.currentView().toDigeste())
                            .setNote(joinOf(stranger, view).getNote())
                            .setShunned(true)
                            .setHeld(own.getWrapped())
                            .build();
        var refused = assertThrows(StatusRuntimeException.class,
                                   () -> view.new Service().reconcile(said, stranger.getId()));
        assertEquals(Status.Code.PERMISSION_DENIED, refused.getStatus().getCode());
        assertSame(own, view.getNode().getNote());
    }

    /** The others can install the view without it at any time. It must not go on in this one */
    @Test
    public void aMemberThatIsVotedAgainstWaitsForTheNextView() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var out = views.stream().filter(v -> !o.contains(v)).findFirst().orElseThrow();
        var id = out.getNode().getId();
        o.forEach(v -> giveUp(v, out.getNode()));
        o.forEach(v -> assertTrue(vote(v).getChange().getLeavesList().contains(id.toDigeste())));
        var calls = o.stream().map(v -> {
            var asked = new Joining();
            v.viewManagement.join(joinOf(members.get(id), v), id, asked, 0);
            assertNull(asked.gateway);
            assertNull(asked.failure);
            assertEquals(Set.of(id), v.getShunnedMembers());
            return asked;
        }).toList();
        deliver(o, o);
        finish(o, o);
        assertEquals(7, onlyView(o));
        calls.forEach(asked -> {
            assertNull(asked.gateway);
            assertEquals(Status.Code.OUT_OF_RANGE, Status.fromThrowable(asked.failure).getCode());
        });
    }

    /** Whatever it did, it hears that this view has ended */
    @Test
    public void aBannedMemberThatJoinsAgainWaitsForTheNextView() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var observer = o.getFirst();
        var id = views.stream().filter(v -> !o.contains(v)).findFirst().orElseThrow().getNode().getId();
        assertTrue(observer.shun(id).join());
        var asked = new Joining();
        observer.viewManagement.join(joinOf(members.get(id), observer), id, asked, 0);
        assertNull(asked.gateway);
        assertNull(asked.failure);
        assertEquals(Set.of(id), observer.getBannedMembers());
        observer.stop();
        assertEquals(Status.Code.UNAVAILABLE, Status.fromThrowable(asked.failure).getCode());
    }

    private static Node nodeOf(List<View> views, Digest id) {
        return views.stream().map(View::getNode).filter(n -> n.getId().equals(id)).findFirst().orElseThrow();
    }

    /** One asks the other, as every so many rounds */
    private static void reconcile(View asks, View asked) {
        asks.reconcile(asked.getNode().getId(),
                       said -> asked.new Service().reconcile(said, asks.getNode().getId()));
    }

    private static boolean takesPart(View in, View of) {
        var id = of.getNode().getId();
        return in.getContext().isActive(id) && in.getShunnedMembers().isEmpty();
    }

    /** Have the view shun the member as it does not answer an accusation in time */
    private void silence(List<View> views, View view, Node silent) {
        var member = view.getContext().getMember(silent.getId());
        accuse(views, view, member);
        for (int i = 0; i < 5_000 && !view.getShunnedMembers().contains(silent.getId()); i++) {
            view.tick();
        }
        assertEquals(Set.of(silent.getId()), view.getShunnedMembers());
        assertFalse(view.getContext().isActive(silent.getId()));
    }

    /** Three of the four rings have to agree, whoever is on them */
    @Test
    public void aViewOfThreeChangesOnlyWithAllOfThem() {
        var views = formed(3, 0.1);
        assertEquals(3, views.getFirst().viewManagement.observers().size());
        var join = joinOf(member(), views.getFirst()).getNote();
        views.forEach(v -> v.addJoin(join));
        views.forEach(this::vote);
        var two = views.subList(0, 2);
        pass(two, two);
        for (int i = 0; i < 2 * View.MAX_UNDECIDED; i++) {
            two.forEach(View::finalizeViewChange);
        }
        assertEquals(3, onlyView(views));

        pass(views, views);
        confirm(views);
        pass(views, views);
        views.forEach(View::finalizeViewChange);
        assertEquals(4, onlyView(views));
    }

    /** It is safe, but never changes. A cluster does not come to such a view by itself: the first one waits for three more */
    @Test
    public void aViewOfTwoDoesNotChange() {
        var views = formed(2, 0.1);
        var join = joinOf(member(), views.getFirst()).getNote();
        views.forEach(v -> v.addJoin(join));
        views.forEach(this::vote);
        pass(views, views);
        for (int i = 0; i < 2 * View.MAX_UNDECIDED; i++) {
            views.forEach(View::finalizeViewChange);
        }
        assertEquals(2, onlyView(views));
    }

    @Test
    public void aLoneMemberChangesItsViewByItself() {
        var views = formed(1, 0.1);
        for (int i = 0; i < 3; i++) {
            views.getFirst().addJoin(joinOf(member(), views.getFirst()).getNote());
        }
        vote(views.getFirst());
        views.getFirst().finalizeViewChange();
        assertEquals(4, onlyView(views));
    }

    /** Start the member of the view again, in the view that the others are in, as if the gateways had just answered */
    private View restarted(View before, VoteStore store) throws Exception {
        return restarted(before, store, boundOf(before), before.viewManagement.observers());
    }

    /** What the gateways say as long as they are in the view that this one is in now */
    private static Binding.Bound boundOf(View view) {
        return new Binding.Bound(HexBloom.from(view.viewManagement.diadem.get().toHexBloome()), view.viewManagement.chained,
                                 view.getContext().allMembers().filter(p -> !p.getId().equals(view.getNode().getId()))
                                     .map(Participant::getNote).toList(), List.of());
    }

    private View restarted(View before, VoteStore store, Binding.Bound in, Set<Digest> observing) throws Exception {
        var member = members.get(before.getNode().getId());
        before.stop();
        DynamicContext<Participant> context = DynamicContext.<Participant>newBuilder().setBias(3).setpByz(0.1).setCardinality(4).build();
        var comms = new LocalServer(UUID.randomUUID().toString(), member).router(ServerConnectionCache.newBuilder(), executor);
        var view = new View(context, member, "0", EventValidation.NONE, Verifiers.from(kerl), comms,
                            Parameters.newBuilder().build(), comms, ALGO, null, store) {
            @Override
            void schedule(Duration duration) {
                // It would shun the first that it cannot reach. The test passes on what they say
            }
        };
        all.add(view);
        var joined = new CompletableFuture<Void>();
        view.viewManagement.start(joined, false);
        view.started.set(true);
        view.viewManagement.join(Duration.ofHours(1), 0)
                           .accept(in, null);
        joined.get(10, TimeUnit.SECONDS);
        assertEquals(in.view().compact(), view.viewManagement.viewId());
        assertEquals(in.successors().size() + 1, view.getContext().size());
        assertEquals(observing, view.viewManagement.observers());
        assertEquals(in.chained().link(), view.viewManagement.currentView());
        return view;
    }

    /** An observer that votes, stops, and hears of something else to vote for once it is back */
    private record Restart(List<View> views, List<View> observers, View before, SignedViewChange voted, SignedNote other) {
    }

    private Restart restart() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var one = joinOf(member(), views.getFirst()).getNote();
        var other = joinOf(member(), views.getFirst()).getNote();
        var before = observers.getFirst();
        before.addJoin(one);
        return new Restart(views, observers, before, vote(before), other);
    }

    private static <T> List<T> with(List<T> all, T before, T now) {
        return all.stream().map(v -> v == before ? now : v).toList();
    }

    @Test
    public void anObserverThatStartsAgainGoesOnFromItsVote() throws Exception {
        var r = restart();
        var again = restarted(r.before, stores.get(r.before.getNode().getId()));
        again.addJoin(r.other);

        assertEquals(r.voted, vote(again));
        assertEquals(1, again.votes.at(0).size());
        assertEquals(0, again.viewManagement.votedIn());

        // The others vote for the other one, and it confirms that a majority has
        var observers = with(r.observers, r.before, again);
        var views = with(r.views, r.before, again);
        observers.stream().filter(v -> v != again).forEach(v -> {
            v.addJoin(r.other);
            vote(v);
        });
        pass(observers, observers);
        confirm(observers);
        pass(observers, views);
        observers.forEach(View::finalizeViewChange);
        assertEquals(9, onlyView(observers));
        assertTrue(again.getContext().isMember(new NoteWrapper(r.other, ALGO).getId()));
    }

    /** After a confirmation too: another one could be of another ballot */
    @Test
    public void anObserverThatStartsAgainGoesOnFromItsConfirmation() throws Exception {
        var r = restart();
        r.observers.stream().filter(v -> v != r.before).forEach(v -> {
            v.addJoin(r.other);
            vote(v);
        });
        pass(r.observers, r.observers);
        confirm(r.observers);
        var confirmed = confirmationOf(r.before, 0);

        var again = restarted(r.before, stores.get(r.before.getNode().getId()));
        again.addJoin(r.other);
        for (int i = 0; i < 2 * View.MAX_UNDECIDED; i++) {
            again.finalizeViewChange();
        }

        // The votes that it names are with the others
        var observers = with(r.observers, r.before, again);
        pass(observers, observers);
        assertEquals(confirmed.signed(), confirmationOf(again, 0).signed());
        assertEquals(1, again.votes.at(1).stream().filter(s -> s.observer.equals(again.getNode().getId())).count());
        observers.forEach(View::finalizeViewChange);
        assertEquals(9, onlyView(observers));
    }

    /** The vote for the next view lists its new run, if the others have a note of it */
    @Test
    public void anObserverThatHasForgottenIsSilentUntilTheNextView() throws Exception {
        for (var store : List.of(VoteStore.NONE, new Kept())) {
            for (var heard : List.of(true, false)) {
                var r = restart();
                var again = restarted(r.before, store);
                again.addJoin(r.other);
                assertNull(vote(again));

                var observers = r.observers.stream().filter(v -> v != r.before).toList();
                var views = with(r.views, r.before, again);
                if (heard) {
                    assertTrue(again.getNode().outrun(r.before.getNode().getNote()));
                    observers.forEach(v -> assertTrue(v.addToView(again.getNode().getNote())));
                }
                observers.forEach(v -> {
                    v.addJoin(r.other);
                    vote(v);
                });
                pass(observers, views);
                for (int i = 0; i < 2 * View.MAX_UNDECIDED; i++) {
                    again.finalizeViewChange();
                }
                assertNull(confirmationOf(again, 0));
                confirm(observers);
                pass(observers, views);
                observers.forEach(View::finalizeViewChange);
                again.finalizeViewChange();
                assertEquals(9, onlyView(with(r.observers, r.before, again)));

                again.addJoin(joinOf(member(), again).getNote());
                var listed = again.viewManagement.listed(again.getNode().getId());
                if (listed != null) {
                    var vote = vote(again);
                    assertEquals(heard, vote != null);
                    if (heard) {
                        observers.forEach(v -> assertTrue(v.add(vote)));
                    }
                }
            }
        }
    }

    /** They tell it that its new run is listed, or that the view is another one, so that it votes a second time */
    @Test
    public void gatewaysThatLieCannotMakeASecondVoteCount() throws Exception {
        var r = restart();
        var in = boundOf(r.before);
        var kept = new Kept();
        var run = ALGO.digest("the next run").toDigeste().toByteString();
        kept.kept = CastVotes.newBuilder().setRun(run).build();
        var id = r.before.getNode().getId();
        var listed = in.chained().observers().stream().map(o -> o.id().equals(id) ? new Observing(id, o.seal(), run) : o).toList();
        var chained = in.chained();
        var again = restarted(r.before, kept,
                              new Binding.Bound(in.view(), new Binding.Chained(chained.origin(), chained.height(), chained.history(), listed),
                                                in.successors(), List.of()), r.before.viewManagement.observers());
        again.addJoin(joinOf(member(), again).getNote());
        var second = vote(again);
        assertNotNull(second);
        r.observers.stream().filter(v -> v != r.before).forEach(v -> {
            assertFalse(v.add(second));
            assertTrue(v.add(r.voted));
        });

        // With its votes it takes a view of another height for one that it has said nothing in
        var other = restart();
        var its = boundOf(other.before);
        var higher = new Binding.Chained(its.chained().origin(), 1, its.chained().history(), its.chained().observers());
        var misled = restarted(other.before, stores.get(other.before.getNode().getId()),
                               new Binding.Bound(its.view(), higher, its.successors(), List.of()),
                               other.before.viewManagement.observers());
        misled.addJoin(joinOf(member(), misled).getNote());
        var vote = vote(misled);
        assertNotNull(vote);
        other.observers.stream().filter(v -> v != other.before).forEach(v -> assertFalse(v.add(vote)));
    }

    /** It says something in a new group, and then comes back to the one before, where it does not know any more what it said */
    @Test
    public void anObserverThatWasInAnotherGroupSinceIsSilent() throws Exception {
        var r = restart();
        var in = boundOf(r.before);
        var store = stores.get(r.before.getNode().getId());
        var observing = r.before.viewManagement.observers();
        var anew = new Binding.Chained(ALGO.digest("a new group"), 0, in.chained().history(), in.chained().observers());
        var there = restarted(r.before, store, new Binding.Bound(in.view(), anew, in.successors(), List.of()), observing);
        there.addJoin(joinOf(member(), there).getNote());
        assertNotNull(vote(there));
        var back = restarted(there, store, in, observing);
        back.addJoin(r.other);
        assertNull(vote(back));
        var again = restarted(back, store, new Binding.Bound(in.view(), anew, in.successors(), List.of()), observing);
        assertNotNull(again.observation(again.getNode().getId()), "what it said in the last group is still here");
    }

    /** Some have heard that an observer has started again, and others not. They come to one list */
    @Test
    public void observersThatKnowOfDifferentRunsAgree() throws Exception {
        var r = restart();
        var again = restarted(r.before, VoteStore.NONE);
        assertTrue(again.getNode().outrun(r.before.getNode().getNote()));
        var observers = r.observers.stream().filter(v -> v != r.before).toList();
        assertTrue(observers.getFirst().addToView(again.getNode().getNote()));
        observers.forEach(v -> {
            v.addJoin(r.other);
            vote(v);
        });
        for (int i = 0; i < 6_000 && observers.stream().anyMatch(v -> v.getContext().size() == 8); i++) {
            if (i % 7 == 0) {
                pass(observers, observers);
            }
            observers.forEach(View::tick);
        }
        assertEquals(9, onlyView(observers));
        assertEquals(1, observers.stream().map(v -> v.viewManagement.chained).distinct().count());
    }

    private record Ahead(List<View> views, List<View> observers, View before, Binding.Bound in, Set<Digest> observing,
                         SignedViewChange first, SignedViewChange second) {
    }

    /** One observer installs the next view before the others, and votes in it */
    private Ahead ahead() {
        var views = formed(8, 0.1);
        var observers = observers(views);
        var one = joinOf(member(), views.getFirst()).getNote();
        var before = observers.getFirst();
        observers.forEach(v -> v.addJoin(one));
        var first = vote(before);
        observers.forEach(this::vote);
        pass(observers, observers);
        confirm(observers);
        var in = boundOf(before);
        var observing = before.viewManagement.observers();
        pass(observers, List.of(before));
        before.finalizeViewChange();
        assertNotEquals(in.chained().link(), before.viewManagement.currentView());
        assumeTrue(before.viewManagement.isObserver(), "no observer of the next view");
        before.addJoin(joinOf(member(), before).getNote());
        return new Ahead(views, observers, before, in, observing, first, vote(before));
    }

    @Test
    public void anObserverThatStartsAgainInTheViewBeforeSaysNothingElseThere() throws Exception {
        var a = ahead();
        assertNotNull(a.second);
        var again = restarted(a.before, stores.get(a.before.getNode().getId()), a.in, a.observing);
        again.addJoin(joinOf(member(), again).getNote());
        var vote = vote(again);
        assertTrue(vote == null || vote.equals(a.first), "a second vote in the view before");
    }

    /** It has replaced its keys and starts again with gateways behind it. The view that it was in lists the keys before */
    @Test
    public void anObserverWithOtherKeysInTheViewBeforeIsAnotherRunInTheNextToo() throws Exception {
        apart = true;
        var a = ahead();
        var id = a.before.getNode().getId();
        members.get(id).getIdentifier().rotate();
        var again = restarted(a.before, stores.get(id), a.in, a.observing);
        pass(a.observers.stream().filter(v -> v != a.before).toList(), List.of(again));
        again.finalizeViewChange();
        assertEquals(a.second.getChange().getCurrent(), again.viewManagement.currentView().toDigeste());
        assertFalse(again.viewManagement.mayVote());
        assertNotEquals(again.viewManagement.listed(id).run(), again.run(), "silent, and the others cannot see why");
    }

    @Test
    public void anObserverThatHasForgottenSaysNothingElseInTheNextView() throws Exception {
        var a = ahead();
        assertNotNull(a.second);
        var again = restarted(a.before, VoteStore.NONE, a.in, a.observing);
        assertNull(vote(again));
        pass(a.observers.stream().filter(v -> v != a.before).toList(), List.of(again));
        again.finalizeViewChange();
        assertEquals(a.second.getChange().getCurrent(), again.viewManagement.currentView().toDigeste());
        again.addJoin(joinOf(member(), again).getNote());
        var vote = vote(again);
        assertTrue(vote == null || vote.equals(a.second), "a second vote in the next view");
    }

    /** With what it has said in the later view, once it is there again */
    @Test
    public void anObserverGoesOnFromItsVoteInTheNextViewOnceItIsThereAgain() throws Exception {
        var a = ahead();
        var again = restarted(a.before, stores.get(a.before.getNode().getId()), a.in, a.observing);
        assertNull(vote(again));
        pass(a.observers.stream().filter(v -> v != a.before).toList(), List.of(again));
        again.finalizeViewChange();
        assertEquals(a.second.getChange().getCurrent(), again.viewManagement.currentView().toDigeste());
        assertTrue(again.viewManagement.mayVote());
        again.addJoin(joinOf(member(), again).getNote());
        assertEquals(a.second, vote(again));
        assertEquals(1, again.votes.at(0).size());
    }

    /** The liar has shown its vote to one observer alone, which has confirmed with it and starts again */
    @Test
    public void whatAConfirmationNamesIsThereAfterARestart() throws Exception {
        var views = formed(8, 0.1);
        var o = observers(views);
        var before = o.get(0);
        var liar = o.get(3);
        var one = joinOf(member(), views.getFirst()).getNote();
        var two = joinOf(member(), views.getFirst()).getNote();
        for (var v : o) {
            assertTrue(v.addJoin(v == o.get(2) ? two : one));
        }
        o.forEach(this::vote);
        assertTrue(before.add(voteOf(o.get(1))));
        assertTrue(before.add(voteOf(liar)));
        confirm(List.of(before));
        assertNotNull(confirmationOf(before, 0).ballot());

        var again = restarted(before, stores.get(before.getNode().getId()));
        assertEquals(1, again.votes.observersAt(1), "it does not count here");
        var others = List.of(o.get(1), o.get(2));
        pass(List.of(again), others);
        others.forEach(v -> assertEquals(1, v.votes.observersAt(1)));
    }

    /** Else a member that stops before its first vote would be silent */
    @Test
    public void aMemberThatHasSaidNothingYetVotesAfterARestart() throws Exception {
        var views = formed(8, 0.1);
        var before = observers(views).getFirst();
        var again = restarted(before, stores.get(before.getNode().getId()));
        var join = joinOf(member(), again).getNote();
        again.addJoin(join);
        var vote = vote(again);
        assertNotNull(vote);
        assertTrue(observers(views).get(1).add(vote));
    }

    /** Three of four are needed. One has lost its votes, and another one is gone: the two others cannot change the view */
    @Test
    public void aViewOfFourStaysWithOneThatHasForgottenAndOneThatIsLost() throws Exception {
        var views = formed(4, 0.1);
        var observers = observers(views);
        assertEquals(4, observers.size());
        var again = restarted(views.getFirst(), VoteStore.NONE);
        var alive = List.of(again, views.get(1), views.get(2));
        var join = joinOf(member(), views.get(1)).getNote();
        alive.forEach(v -> v.addJoin(join));
        alive.forEach(this::vote);
        for (int i = 0; i < 2 * View.MAX_UNDECIDED; i++) {
            pass(alive, alive);
            alive.forEach(View::finalizeViewChange);
        }
        assertEquals(4, onlyView(alive));

        // With the fourth it changes
        var all = List.of(again, views.get(1), views.get(2), views.get(3));
        views.get(3).addJoin(join);
        vote(views.get(3));
        for (int i = 0; i < 2 * View.MAX_UNDECIDED; i++) {
            pass(all, all);
            all.forEach(View::finalizeViewChange);
        }
        assertEquals(5, onlyView(all));
    }

    /** All four observers have to count again, or the next one that is lost stops the view. Nobody joins or leaves */
    @Test
    public void anObserverThatHasForgottenIsListedAnew() throws Exception {
        var views = formed(8, 0.1);
        var id = views.getFirst().viewManagement.viewId();
        var late = views.stream().filter(v -> !observers(views).contains(v)).findFirst().orElseThrow();
        var told = new AtomicInteger();
        late.register("test", _ -> told.incrementAndGet());
        var running = views;
        var height = 0;
        for (var before : observers(views).subList(0, 2)) {
            var last = before.getNode().getNote();
            var again = restarted(running.stream().filter(v -> v.getNode().getId().equals(before.getNode().getId())).findFirst().orElseThrow(), VoteStore.NONE);
            running = with(running, before, again);
            assertFalse(again.viewManagement.mayVote());
            again.getNode().outrun(last);
            exchange(running);
            var others = running.stream().filter(v -> v != late).toList();
            height++;
            assertTrue(goesOnTo(height, others));

            // One has missed it, and has the same members. It is seen by the place of the view that it names
            assertEquals(height - 1, late.viewManagement.height());
            assertEquals(id, others.getFirst().viewManagement.viewId());
            assertNotEquals(late.currentView(), others.getFirst().currentView());
            handOn(others.getFirst(), late);
            assertEquals(8, onlyView(running));
            assertTrue(again.viewManagement.mayVote());
            exchange(running);

            // A note from before that would name the run that is over
            var holds = others.stream().filter(v -> v != again).findFirst().orElseThrow();
            updates(running, holds, _ -> State.newBuilder().setUpdate(Update.newBuilder().addNotes(last.getWrapped())));
            assertEquals(again.run(), holds.getContext().getMember(again.getNode().getId()).getNote().getRun());
        }
        assertEquals(id, late.viewManagement.viewId());
        assertEquals(0, told.get(), "the members are the same");
    }

    /** Nobody joins or leaves, and it has told each of the others of another run. They come to one list */
    @Test
    public void anObserverWithManyRunsDoesNotKeepTheViewFromChanging() {
        var views = formed(8, 0.1);
        var liar = observers(views).getFirst();
        var id = liar.getNode().getId();
        var others = views.stream().filter(v -> v != liar).toList();
        for (int i = 0; i < others.size(); i++) {
            var note = Note.newBuilder(liar.getNode().getNote().getWrapped().getNote())
                           .setEpoch(10)
                           .setRun(ByteString.copyFromUtf8("run " + i))
                           .build();
            assertTrue(others.get(i).addToView(new NoteWrapper(
            SignedNote.newBuilder().setNote(note).setSignature(liar.getNode().sign(note.toByteString()).toSig()).build(), ALGO)));
        }
        assertTrue(goesOnTo(1, others));
        assertEquals(8, onlyView(others));
        assertTrue(others.getFirst().viewManagement.listed(id).run().toStringUtf8().startsWith("run "));
    }

    /** One that starts again all the time does not keep the view changing */
    @Test
    public void anObserverIsNotListedAnewAllTheTime() throws Exception {
        var views = formed(8, 0.1);
        var before = observers(views).getFirst();
        var again = before;
        var running = views;
        for (int i = 0; i < 2; i++) {
            var last = again.getNode().getNote();
            var next = restarted(again, VoteStore.NONE);
            running = with(running, again, next);
            again = next;
            again.getNode().outrun(last);
            exchange(running);
            if (i == 0) {
                assertTrue(goesOnTo(1, running));
                exchange(running);
            }
        }
        final var now = running;
        now.stream().filter(v -> !v.isViewChangeScheduledOrOngoing()).forEach(v -> v.scheduleViewChange());
        for (int i = 0; i < ViewManagement.LISTED_ANEW_ROUNDS / 2; i++) {
            now.forEach(View::tick);
            if (i % 5 == 0) {
                pass(now, now);
            }
        }
        now.forEach(v -> assertEquals(-1, v.viewManagement.votedIn()));
        now.forEach(v -> assertEquals(1, v.viewManagement.height()));
        assertTrue(goesOnTo(2, now), "but it is listed in the end");
    }

    /** The late one gossips with one that has installed the next view, and gets what it needs for that */
    private static void handOn(View from, View late) {
        var asks = SayWhat.newBuilder()
                          .setView(late.currentView().toDigeste())
                          .setNote(late.getNode().getNote().getWrapped())
                          .setGossip(late.commonDigests())
                          .build();
        try {
            from.new Service().rumors(asks, late.getNode().getId())
                              .getObservations()
                              .getUpdatesList()
                              .forEach(late::add);
        } catch (StatusRuntimeException e) {
            assertEquals(io.grpc.Status.Code.FAILED_PRECONDITION, e.getStatus().getCode()); // it has them all
        }
        late.finalizeViewChange();
    }

    private static boolean goesOnTo(long height, List<View> views) {
        return goesOnTo(height, 6_000, views);
    }

    private static boolean goesOnTo(long height, int rounds, List<View> views) {
        views.stream().filter(v -> !v.isViewChangeScheduledOrOngoing()).forEach(v -> v.scheduleViewChange());
        for (int i = 0; i < rounds && views.stream().anyMatch(v -> v.viewManagement.height() < height); i++) {
            views.forEach(View::tick);
            if (i % 5 == 0) {
                pass(views, views);
                views.stream()
                     .filter(v -> v.viewManagement.height() == height)
                     .findFirst()
                     .ifPresent(ahead -> views.stream()
                                              .filter(v -> v.viewManagement.height() < height)
                                              .forEach(late -> handOn(ahead, late)));
            }
        }
        return views.stream().allMatch(v -> v.viewManagement.height() == height);
    }

    /** The view changes for a join, and one of the observers starts again meanwhile. The next view lists that at once */
    @Test
    public void anObserverThatForgetsDuringAViewChangeIsListedInTheNextOne() throws Exception {
        var views = formed(8, 0.1);
        var o = observers(views);
        SignedNote join = null; // of one that the next view has as no observer, as it has no view here
        for (int i = 0; i < 200 && join == null; i++) {
            var candidate = joinOf(member(), views.getFirst()).getNote();
            var id = new NoteWrapper(candidate, ALGO).getId();
            var next = views.getFirst().viewManagement.ballot(List.of(), List.of(id)).observers();
            if (next.stream().noneMatch(l -> l.id().equals(id))
            && next.stream().anyMatch(l -> l.id().equals(o.getLast().getNode().getId()))) {
                join = candidate;
            }
        }
        assertNotNull(join);
        for (var v : views) {
            v.addJoin(join);
        }
        var lost = o.getLast();
        o.stream().filter(v -> v != lost).forEach(this::vote);
        var last = lost.getNode().getNote();
        var again = restarted(lost, VoteStore.NONE);
        var running = with(views, lost, again);
        again.getNode().outrun(last);
        exchange(running);
        assertTrue(goesOnTo(1, running), "the join");
        exchange(running);
        var id = again.getNode().getId();
        assertNotEquals(again.run(), running.getFirst().viewManagement.listed(id).run(), "it was voted without the restart");
        assertTrue(goesOnTo(2, ViewManagement.LISTED_ANEW_ROUNDS / 2, running), "the restart");
        assertEquals(again.run(), running.getFirst().viewManagement.listed(id).run());
    }

    /** It gives each another run in every view, and votes for the one that is listed itself */
    @Test
    public void anObserverWhoseRunsAreNeverListedDoesNotKeepTheViewChanging() {
        var views = formed(8, 0.1);
        var liar = observers(views).getFirst();
        var id = liar.getNode().getId();
        var others = views.stream().filter(v -> v != liar).toList();
        var run = liar.run();
        for (int view = 0; view < 3; view++) {
            var place = others.getFirst().currentView();
            for (int i = 0; i < others.size(); i++) {
                var note = Note.newBuilder(liar.getNode().getNote().getWrapped().getNote())
                               .setCurrentView(place.toDigeste())
                               .setEpoch(10 * (view + 1))
                               .setRun(ByteString.copyFrom(new byte[] { 0, (byte) i }))
                               .build();
                others.get(i).addToView(new NoteWrapper(
                SignedNote.newBuilder().setNote(note).setSignature(liar.getNode().sign(note.toByteString()).toSig()).build(), ALGO));
            }
            var listed = others.getFirst().viewManagement.chained.observers();
            var vote = signed(liar, ViewChange.newBuilder()
                                              .setObserver(id.toDigeste())
                                              .setCurrent(place.toDigeste())
                                              .setRun(run)
                                              .addAllObservers(listed.stream().map(Observing::toProto).toList())
                                              .build());
            others.forEach(v -> v.add(vote));
            goesOnTo(view + 1, ViewManagement.LISTED_ANEW_ROUNDS / 4, others);
            assertEquals(run, others.getFirst().viewManagement.listed(id).run());
        }
        others.forEach(v -> assertEquals(1, v.viewManagement.height()));
    }

    /** One member has not heard of the restart when it installs the view that lists it. The limit is the same for all */
    @Test
    public void allKnowWhichObserverIsListedAnew() throws Exception {
        var views = formed(8, 0.1);
        var lost = observers(views).getFirst();
        var last = lost.getNode().getNote();
        var again = restarted(lost, VoteStore.NONE);
        var running = with(views, lost, again);
        again.getNode().outrun(last);
        var unaware = running.stream().filter(v -> !v.viewManagement.isObserver()).findFirst().orElseThrow();
        exchange(running.stream().filter(v -> v != unaware).toList());
        assertTrue(goesOnTo(1, running));
        assertEquals(again.run(), unaware.viewManagement.listed(again.getNode().getId()).run());
        running.stream()
               .filter(v -> v != again)
               .forEach(v -> assertEquals(Set.of(again.getNode().getId()), v.viewManagement.listedAnew.keySet()));
    }

    /** Only two of four have voted for a view with this observer, and one liar alone cannot have said the same */
    @Test
    public void aRunThatMoreThanTheFaultyNameIsListed() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var of = o.getFirst().getNode().getId();
        var run = ByteString.copyFromUtf8("another");
        var ballot = o.get(1).viewManagement.ballot(List.of(), List.of());
        assertEquals(1, o.getFirst().getContext().toleranceLevel());
        var votes = new ArrayList<ViewVotes.Said>();
        for (int i = 0; i < 4; i++) {
            final var names = i < 2;
            votes.add(voteFor(o.get(i), ballot.observers()
                                              .stream()
                                              .filter(l -> names || !l.id().equals(of))
                                              .map(l -> l.id().equals(of) ? new Observing(of, l.seal(), run) : l)
                                              .toList()));
        }
        var agreed = o.get(1).viewManagement.agreed(List.of(), List.of(), votes);
        assertEquals(run, agreed.observers().stream().filter(l -> l.id().equals(of)).findFirst().orElseThrow().run());
    }

    /** All have voted for a view with this observer and know no run of it, so it has none, whoever has heard of it since */
    @Test
    public void anObserverWhoseRunNobodyNamesIsListedWithoutOne() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var of = o.getFirst().getNode().getId();
        var ballot = o.get(1).viewManagement.ballot(List.of(), List.of());
        var votes = new ArrayList<ViewVotes.Said>();
        for (int i = 0; i < 4; i++) {
            votes.add(voteFor(o.get(i), ballot.observers()
                                              .stream()
                                              .map(l -> l.id().equals(of) ? new Observing(of, l.seal(), ByteString.EMPTY) : l)
                                              .toList()));
        }
        var agreed = o.get(1).viewManagement.agreed(List.of(), List.of(), votes);
        assertEquals(ByteString.EMPTY, agreed.observers().stream().filter(l -> l.id().equals(of)).findFirst().orElseThrow().run());
    }

    /** Few have voted for a view with this observer, and one of those lies about its run */
    @Test
    public void aLiarCannotListARunThatDoesNotExist() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var of = o.getFirst().getNode().getId();
        var run = ByteString.copyFromUtf8("none");
        var ballot = o.get(1).viewManagement.ballot(List.of(), List.of());
        var votes = new ArrayList<ViewVotes.Said>();
        for (int i = 0; i < 4; i++) {
            final var liar = i == 3;
            var listed = ballot.observers()
                               .stream()
                               .filter(l -> liar || !l.id().equals(of))
                               .map(l -> l.id().equals(of) ? new Observing(of, l.seal(), run) : l)
                               .toList();
            votes.add(voteFor(o.get(i), listed));
        }
        assertEquals(ballot, o.get(1).viewManagement.agreed(List.of(), List.of(), votes));
    }

    /** It has given each another one. They have the same votes, and so the same list */
    @Test
    public void anObserverWithManyRunsIsListedAlike() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var of = o.getFirst().getNode().getId();
        var ballot = o.get(1).viewManagement.ballot(List.of(), List.of());
        var votes = new ArrayList<ViewVotes.Said>();
        for (int i = 0; i < 4; i++) {
            final var run = ByteString.copyFromUtf8("run " + i);
            votes.add(voteFor(o.get(i), ballot.observers().stream().map(l -> l.id().equals(of) ? new Observing(of, l.seal(), run) : l).toList()));
        }
        var agreed = o.stream().map(v -> v.viewManagement.agreed(List.of(), List.of(), votes)).distinct().toList();
        assertEquals(1, agreed.size());
        assertTrue(agreed.getFirst().observers().stream().filter(l -> l.id().equals(of)).allMatch(l -> l.run().toStringUtf8().startsWith("run ")));
    }

    private static ViewVotes.Said voteFor(View voter, List<Observing> listed) {
        return new ViewVotes.Said(signed(voter, ViewChange.newBuilder()
                                                          .setObserver(voter.getNode().getId().toDigeste())
                                                          .setCurrent(voter.currentView().toDigeste())
                                                          .setRun(voter.run())
                                                          .addAllObservers(listed.stream().map(Observing::toProto).toList())
                                                          .build()), ALGO);
    }

    @Test
    public void aVoteThatCannotBeKeptIsNotSent() {
        var views = formed(8, 0.1);
        var observer = observers(views).getFirst();
        var store = (Kept) stores.get(observer.getNode().getId());
        observer.addJoin(joinOf(member(), observer).getNote());
        store.full = true;
        assertNull(vote(observer));
        assertTrue(observer.votes.at(0).isEmpty());
        assertEquals(-1, observer.viewManagement.votedIn());
        store.full = false;
        assertNotNull(vote(observer));
    }

    /** It gives each its own vote, and fills the room for more with others. What each has confirmed has to count for all */
    @Test
    public void aLiarCannotStopTheViewWithManyVotes() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var one = joinOf(member(), views.getFirst()).getNote();
        var two = joinOf(member(), views.getFirst()).getNote();
        var liar = o.stream().min(Comparator.comparing(v -> v.getNode().getId())).orElseThrow(); // the first that is named
        var honest = o.stream().filter(v -> v != liar).toList();
        var others = views.stream().filter(v -> v != liar).toList();
        // They are divided, so that each confirms no ballot, and names the vote of the liar that it has
        for (var v : honest) {
            assertTrue(v.addJoin(v == honest.getLast() ? two : one));
        }
        var votes = honest.stream().map(this::vote).toList();
        others.forEach(v -> votes.forEach(v::add));
        var its = IntStream.range(0, 8).mapToObj(i -> signed(liar, as(liar, votes.getFirst().getChange())
            .toBuilder().clearJoins().addJoins(ALGO.digest("its " + i).toDigeste()).build())).toList();
        var namesThem = signed(liar, its.getFirst().getChange().toBuilder().clearJoins().clearObservers().setConfirms(true)
                                        .addAllNames(its.subList(4, 7).stream()
                                                        .map(v -> ViewVotes.nameOf(v.getChange(), ALGO).toDigeste()).toList())
                                        .build());
        for (int i = 0; i < honest.size(); i++) {
            assertTrue(honest.get(i).add(its.get(i)));
        }
        others.forEach(v -> {
            v.add(its.get(7));
            assertTrue(v.add(namesThem));
            its.subList(4, 7).forEach(v::add);
        });
        var before = liar.currentView();
        for (int i = 0; i < 6_000 && others.stream().anyMatch(v -> v.currentView().equals(before)); i++) {
            others.forEach(View::tick);
            if (i % 5 == 0) {
                pass(others, others);
            }
        }
        // The timers of these views do not run until they vote, and those that are no observers do not
        others.forEach(View::finalizeViewChange);
        onlyView(others);
        assertNotEquals(before, others.getFirst().currentView());
    }

    /** The others are divided, so that its votes for one ballot would be the most if each of them counted */
    @Test
    public void aLiarCannotChooseTheNextVoteWithManyVotes() {
        var views = formed(8, 0.1);
        var o = observers(views);
        var one = joinOf(member(), views.getFirst()).getNote();
        var two = joinOf(member(), views.getFirst()).getNote();
        var liar = o.get(3);
        var honest = o.subList(0, 3);
        var others = views.stream().filter(v -> v != liar).toList();
        var victim = views.stream().filter(v -> !o.contains(v)).findFirst().orElseThrow().getNode().getId();
        for (var v : honest) {
            assertTrue(v.addJoin(v == o.get(2) ? two : one));
        }
        var votes = honest.stream().map(this::vote).toList();
        others.forEach(v -> votes.forEach(v::add));
        // Each is for another list of observers, but all have the victim leave
        var its = IntStream.range(0, 4).mapToObj(i -> {
            var change = as(liar, votes.getFirst().getChange()).toBuilder().clearJoins().addLeaves(victim.toDigeste());
            change.getObserversBuilder(0).setRun(com.google.protobuf.ByteString.copyFromUtf8("run " + i));
            return signed(liar, change.build());
        }).toList();
        var namesThem = signed(liar, its.getFirst().getChange().toBuilder().clearLeaves().clearObservers().setConfirms(true)
                                        .addAllNames(its.subList(1, 4).stream()
                                                        .map(v -> ViewVotes.nameOf(v.getChange(), ALGO).toDigeste()).toList())
                                        .build());
        others.forEach(v -> {
            assertTrue(v.add(its.getFirst()));
            assertTrue(v.add(namesThem));
            its.subList(1, 4).forEach(vote -> assertTrue(v.add(vote)));
        });
        var before = liar.currentView();
        for (int i = 0; i < 8_000 && honest.stream().anyMatch(v -> v.currentView().equals(before)); i++) {
            others.forEach(View::tick);
            if (i % 5 == 0) {
                pass(others, others);
            }
        }
        onlyView(honest);
        assertNotEquals(before, honest.getFirst().currentView());
        assertTrue(honest.getFirst().getContext().isMember(victim), "one liar has removed a member");
    }

    /** They have not voted yet, and know that */
    @Test
    public void twoObserversThatStartAgainBeforeAVoteDoNotStopTheView() throws Exception {
        var views = formed(8, 0.1);
        var now = views;
        for (var before : observers(views).subList(0, 2)) {
            now = with(now, before, restarted(before, stores.get(before.getNode().getId())));
        }
        var running = now;
        var join = joinOf(member(), running.getLast()).getNote();
        running.forEach(v -> v.addJoin(join));
        observers(running).forEach(v -> assertNotNull(vote(v)));
        pass(running, running);
        running.forEach(View::finalizeViewChange);
        for (int i = 0; i < 6_000 && running.stream().anyMatch(v -> v.getContext().size() == 8); i++) {
            running.forEach(View::tick);
            if (i % 5 == 0) {
                pass(running, running);
            }
        }
        running.forEach(View::finalizeViewChange);
        assertEquals(9, onlyView(running));
    }

    /** The member is there all the same, and is silent */
    @Test
    public void aMemberJoinsIfItsVotesCannotBeRead() throws Exception {
        var r = restart();
        var store = stores.get(r.before.getNode().getId());
        store.store(store.load().orElseThrow().toBuilder().clearSaid().addSaid(
            SignedViewChange.newBuilder().setChange(ViewChange.newBuilder().setAttempt(-1))).build());
        var again = restarted(r.before, store);
        again.addJoin(r.other);
        assertFalse(again.viewManagement.mayVote());
        assertNull(vote(again));
    }

    /** It has voted, and would vote for something else */
    @Test
    public void aMemberIsSilentIfItsVotesCannotBeReadOnceItJoins() throws Exception {
        var r = restart();
        var store = (Kept) stores.get(r.before.getNode().getId());
        store.loads = 1; // for the run
        var again = restarted(r.before, store);
        assertEquals(r.before.run(), again.run());
        again.addJoin(r.other);
        assertFalse(again.viewManagement.mayVote());
        assertNull(vote(again));
    }

    /** What is said as the view stops is stored with all before it, or not said */
    @Test
    public void nothingIsForgottenAsTheViewStops() throws Exception {
        var views = formed(8, 0.1);
        var o = observers(views);
        var one = joinOf(member(), views.getFirst()).getNote();
        views.forEach(v -> assertTrue(v.addJoin(one)));
        o.forEach(this::vote);
        pass(o, o);
        var view = o.getFirst();
        var store = (Kept) stores.get(view.getNode().getId());
        var link = store.kept.getLink();
        var stopping = new Thread(view::stop);
        store.storing = () -> {
            stopping.start();
            Utils.waitForCondition(500, () -> !stopping.isAlive());
        };
        view.finalizeViewChange();
        stopping.join(10_000);
        assertFalse(stopping.isAlive());
        assertEquals(link, store.kept.getLink());
        assertEquals(List.of(false, true), store.kept.getSaidList().stream().map(s -> s.getChange().getConfirms()).toList());

        var stopped = o.get(1);
        stopped.stop();
        var before = ((Kept) stores.get(stopped.getNode().getId())).kept;
        assertFalse(stopped.initiate(confirmationOf(o.get(2), 0) == null ? voteOf(o.get(2)) : confirmationOf(o.get(2), 0).signed()));
        assertEquals(before, ((Kept) stores.get(stopped.getNode().getId())).kept);
    }

    private static class Kept implements VoteStore {
        private volatile CastVotes kept;
        private volatile boolean   full;
        private volatile Runnable  storing;
        /** Those that go well until one that does not */
        private volatile int       loads = Integer.MAX_VALUE;

        @Override
        public Optional<CastVotes> load() {
            if (loads-- == 0) {
                throw new IllegalStateException("not read");
            }
            return Optional.ofNullable(kept);
        }

        @Override
        public void store(CastVotes votes) {
            if (full) {
                throw new IllegalStateException("full");
            }
            var first = storing;
            storing = null;
            if (first != null) {
                first.run();
            }
            kept = votes;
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
