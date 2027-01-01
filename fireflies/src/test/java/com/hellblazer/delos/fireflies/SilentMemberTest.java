/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.archipelago.Constants;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.RouterImpl;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.View.Seed;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EventValidation;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.hellblazer.delos.cryptography.QualifiedBase64.digest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Members that do not answer, for good or for a while. The others go on, and come to the same verdict
 *
 * @author hal.hildebrand
 */
@Timeout(value = 300, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class SilentMemberTest {
    private final List<ControlledIdentifierMember> members  = new ArrayList<>();
    private final List<View>                       views    = new ArrayList<>();
    private final List<Runnable>                   closing  = new ArrayList<>();
    private final AtomicLong                       latency  = new AtomicLong();
    private final AtomicBoolean                    silent   = new AtomicBoolean();
    private final ExecutorService                  executor = Executors.newVirtualThreadPerTaskExecutor();
    private final MemKERL                          kerl     = new MemKERL(DigestAlgorithm.DEFAULT);
    private final String                           prefix   = UUID.randomUUID().toString();
    private final String                           gateways = UUID.randomUUID().toString();
    private final Parameters.Builder               parameters = Parameters.newBuilder();
    private final Set<Digest>                      slow     = ConcurrentHashMap.newKeySet();
    private       List<Duration>                   rebuttalTimes = List.of(parameters.build().rebuttalTime());
    private       boolean                          shared;
    private final AtomicInteger                    closed   = new AtomicInteger(); // connections

    @AfterEach
    public void after() {
        latency.set(0);
        closing.forEach(Runnable::run);
        executor.shutdown();
    }

    /** One that takes calls and never answers them does not hold up the rounds of the others, and is accused */
    @Test
    public void theOthersGoOn() throws Exception {
        start(4, Duration.ofMillis(10));
        var last = views.getLast();
        var epoch = last.stable(() -> last.getNode().getEpoch()); // see aMemberThatMissesSomeCallsIsNotAccused
        silent.set(true);
        var others = others();
        var before = others.stream().map(View::currentRound).toList();
        Thread.sleep(3_000); // less than the time it has to answer
        for (int i = 0; i < others.size(); i++) {
            var rounds = others.get(i).currentRound() - before.get(i);
            assertTrue(rounds > 50, "rounds of: " + i + " in 3 seconds: " + rounds);
        }
        assertTrue(Utils.waitForCondition(60_000, () -> isAccused(last, epoch)), "nobody accuses the silent member");
    }

    /** Members can have different settings. They shun a dead one at different times, and agree all the same */
    @Test
    public void theOthersAgreeThoughTheyWaitForDifferentTimes() throws Exception {
        rebuttalTimes = List.of(Duration.ZERO, Duration.ofSeconds(1), Duration.ofSeconds(3), Duration.ofSeconds(6));
        start(8, Duration.ofMillis(10));
        dieAndBeDropped(members.getLast());
        assertTrue(views.stream().allMatch(v -> v.getContext().size() == 7), "another was dropped");
    }

    /** Its process goes on and answers that it has no view. It would hold its place, and a vote, for as long as that */
    @Test
    public void aMemberWhoseViewHasStoppedIsDropped() throws Exception {
        start(8, Duration.ofMillis(10));
        views.getLast().stop();
        var id = members.getLast().getId();
        assertTrue(Utils.waitForCondition(60_000, () -> others().stream().allMatch(
        v -> v.getContext().getMember(id) == null)), "it is not dropped");
        assertTrue(Utils.waitForCondition(60_000, () -> others().stream().map(View::getCurrentViewId).distinct().count()
        == 1), "the others have different views");
        assertTrue(others().stream().allMatch(v -> v.getContext().size() == 7), "another was dropped");
    }

    /** By default it has 5 seconds to answer */
    @Test
    public void theTimeForACallCanBeSet() throws Exception {
        parameters.setCallTimeout(Duration.ofMillis(300));
        start(4, Duration.ofMillis(10));
        var last = views.getLast();
        var epoch = last.stable(() -> last.getNode().getEpoch());
        silent.set(true);
        assertTrue(Utils.waitForCondition(4_000, () -> isAccused(last, epoch)), "nobody accuses the silent member in time");
    }

    /** What it does not answer is asked again on another connection, and it answers that */
    @Test
    public void aMemberThatMissesSomeCallsIsNotAccused() throws Exception {
        parameters.setCallTimeout(Duration.ofSeconds(3));
        start(4, Duration.ofMillis(10));
        var last = views.getLast();
        // It has joined a moment before it makes its note for the view, both under the lock
        var epoch = last.stable(() -> last.getNode().getEpoch());
        var replaced = closed.get();
        silent.set(true);
        Thread.sleep(1_000);
        silent.set(false);
        var end = System.nanoTime() + TimeUnit.SECONDS.toNanos(9); // for both tries, and more
        while (System.nanoTime() < end) {
            assertTrue(others().stream().noneMatch(v -> v.getAccusedMembers().findAny().isPresent()), "accused");
            Thread.sleep(10);
        }
        assertEquals(epoch, last.getNode().getEpoch(), "had to rebut");
        assertTrue(closed.get() > replaced, "no connection was replaced");
    }

    @Test
    public void nobodyDropsAMemberThatStallsForAShortTime() throws Exception {
        rebuttalTimes = List.of(Duration.ZERO); // the rounds alone are enough
        start(12, Duration.ofMillis(10));
        stallTheLast(Duration.ofSeconds(2));
        var end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < end) {
            assertEquals(Set.of(), verdicts().stream().flatMap(v -> v.shunned.stream()).collect(Collectors.toSet()));
            Thread.sleep(50);
        }
        assertEquals(1, verdicts().size());
    }

    /** They drop it, and nobody else, and go on to a view without it */
    @Test
    public void theOthersAgreeOnAMemberThatStalls() throws Exception {
        start(12, Duration.ofMillis(10));
        var before = views.getFirst().getCurrentViewId();
        stallTheLast(Duration.ofSeconds(20)); // two calls to it, and then the time that it has to answer
        awaitOnlyTheLastShunned(Duration.ofSeconds(90), () -> verdicts().size() == 1 && others().stream().allMatch(
        v -> !v.getCurrentViewId().equals(before) && v.getContext().size() == 11));
        var settled = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        awaitOnlyTheLastShunned(Duration.ofSeconds(10), () -> System.nanoTime() > settled);
        assertEquals(1, verdicts().size());
    }

    /** It comes back when the others have gone on, and hears that from them */
    @Test
    public void aMemberThatStallsIsToldThatItWasVotedOut() throws Exception {
        start(12, Duration.ofMillis(10));
        var last = views.getLast();
        var before = last.getCurrentViewId();
        var told = last.votedOut();
        stallTheLast(Duration.ofSeconds(25));
        assertTrue(Utils.waitForCondition(90_000, () -> others().stream().allMatch(v -> v.getContext().size() == 11)),
                   "it was not dropped");
        assertEquals(before, told.get(60, TimeUnit.SECONDS));
        assertTrue(others().stream().noneMatch(v -> v.votedOut().isDone()), "another was told");
    }

    /** It is back before the others have a view without it, and is refused until then. */
    @Test
    public void aMemberThatIsShunnedIsToldThatItWasVotedOut() throws Exception {
        start(12, Duration.ofMillis(10));
        var last = views.getLast();
        var before = last.getCurrentViewId();
        var told = last.votedOut();
        for (var other : others()) {
            assertTrue(other.shun(last.getNodeId()).get(10, TimeUnit.SECONDS));
        }
        assertEquals(before, told.get(60, TimeUnit.SECONDS));
    }

    /** They have all given up on it, and it is back within the quiet time that follows. It keeps its place */
    @Test
    public void theOthersAgreeOnAMemberThatStallsWithSlowGossip() throws Exception {
        parameters.setQuietTime(Duration.ofSeconds(15));
        start(12, Duration.ofMillis(100));
        stallTheLast(Duration.ofSeconds(20)); // a call to it and the time to answer take ten, two calls fifteen
        var stalled = members.getLast().getId();
        awaitOnlyTheLastShunned(Duration.ofSeconds(60),
                                () -> others().stream().allMatch(v -> v.getShunnedMembers().contains(stalled)));
        var before = views.getFirst().currentView();
        // it is back by the end of this, long before they would vote for a view without it
        var settled = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        awaitOnlyTheLastShunned(Duration.ofSeconds(30), () -> System.nanoTime() > settled);
        assertTrue(views.stream().allMatch(v -> v.getShunnedMembers().isEmpty() && v.getContext().activeCount() == 12),
                   "members are missing");
        assertTrue(views.stream().allMatch(v -> v.currentView().equals(before)), "the view has changed");
    }

    /** Every member can rebut once the view has changed: the others know the epoch of its note, and it is for the view */
    @Test
    public void aMemberRebutsAfterAViewChange() throws Exception {
        start(12, Duration.ofMillis(10));
        for (var accused : views) {
            var id = accused.getNode().getId();
            assertEquals(accused.currentView(), accused.getNode().getNote().currentView(), "note of: " + id);
            assertTrue(Utils.waitForCondition(10_000, () -> views.stream().allMatch(
            v -> v.getContext().getMember(id).getEpoch() == accused.getNode().getEpoch())), "note not taken: " + id);
            int ring = 0;
            while (accused.getNode().isDisabled(ring)) {
                ring++;
            }
            var predecessor = accused.getContext().predecessor(ring, accused.getNode(), _ -> true).getId();
            var accuser = views.stream().filter(v -> v.getNode().getId().equals(predecessor)).findFirst().orElseThrow();
            var epoch = accused.getNode().getEpoch();
            var accusation = accuser.getNode().accuse(accuser.getContext().getMember(id), ring);
            assertTrue(views.stream().filter(v -> v != accused).filter(v -> v.add(accusation)).count() > 0,
                       "accusation not taken: " + id);
            assertTrue(Utils.waitForCondition(10_000, () -> views.stream().allMatch(v -> {
                var held = v.getContext().getMember(id);
                return held.getEpoch() > epoch && !held.isAccused();
            })), "did not rebut: " + id);
            assertTrue(views.stream().allMatch(v -> v.getShunnedMembers().isEmpty()), "shunned: " + id);
        }
    }

    /** The others may not have shunned the accuser, and drop the member if it does not rebut */
    @Test
    public void aMemberRebutsOneItHasShunned() throws Exception {
        start(12, Duration.ofMillis(10));
        var view = views.get(2);
        var id = view.getNode().getId();
        var accuser = predecessorOf(view);
        assertTrue(Utils.waitForCondition(10_000, () -> accuser.getContext().getMember(id).getEpoch()
        == view.getNode().getEpoch()), "note not taken");
        var epoch = view.getNode().getEpoch();
        assertTrue(view.shun(accuser.getNode().getId()).get(10, TimeUnit.SECONDS));

        view.add(accuser.getNode().accuse(accuser.getContext().getMember(id), ringOf(view)));

        assertTrue(view.getNode().getEpoch() > epoch, "did not rebut");
        // it goes on accusing, as it is refused
        var end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < end) {
            assertTrue(views.stream()
                            .filter(v -> v != view && v != accuser)
                            .noneMatch(v -> v.getShunnedMembers().contains(id)), "dropped by the others");
            Thread.sleep(20);
        }
    }

    /** All calls end in time, though the network is slow. Then a rebuttal is slow as well, and is to be waited for */
    @Test
    public void nobodyIsDroppedOverASlowNetwork() throws Exception {
        nobodyIsDroppedWithADelayOf(500, false);
    }

    /**
     * An answer takes up to some 9 seconds and 70 rounds here, and can come after both the 5 seconds and the 81 rounds that
     * it has. Then a member gives up on the accused for a moment, and takes it back with its note
     */
    @Test
    public void nobodyIsDroppedOverAVerySlowNetwork() throws Exception {
        nobodyIsDroppedWithADelayOf(1_500, true);
    }

    /** The rounds follow the others, and are over long before the slow one can answer */
    @Test
    public void aSlowMemberOfASmallGroupIsNotDropped() throws Exception {
        start(4, Duration.ofMillis(10));
        slow.add(members.get(1).getId());
        nobodyIsDroppedWithADelayOf(1_500, views.get(1), true);
    }

    private void nobodyIsDroppedWithADelayOf(long delay, boolean forAMoment) throws Exception {
        start(12, Duration.ofMillis(10));
        slow.addAll(members.stream().map(ControlledIdentifierMember::getId).toList());
        nobodyIsDroppedWithADelayOf(delay, views.get(3), forAMoment);
    }

    /**
     * @param forAMoment - whether others may give up on the accused, if they take it back before a vote may leave it out
     */
    private void nobodyIsDroppedWithADelayOf(long delay, View accused, boolean forAMoment) throws Exception {
        var before = views.getFirst().getCurrentViewId();
        latency.set(delay);
        Thread.sleep(5_000); // until no call of before is under way
        var id = accused.getNode().getId();
        var epoch = accused.getNode().getEpoch();
        var accuser = predecessorOf(accused);
        accuser.accuse(accuser.getContext().getMember(id), ringOf(accused), new IllegalStateException("test"));

        var end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < end) {
            assertTrue(views.stream()
                            .allMatch(v -> forAMoment ? v.streamLeaving().findAny().isEmpty()
                                                      : v.getShunnedMembers().isEmpty()),
                       () -> "dropped: " + views.stream().map(View::getShunnedMembers).toList());
            Thread.sleep(50);
        }
        assertTrue(views.stream().allMatch(v -> v.getShunnedMembers().isEmpty()),
                   () -> "not taken back: " + views.stream().map(View::getShunnedMembers).toList());
        assertTrue(accused.getNode().getEpoch() > epoch, "did not rebut");
        assertTrue(views.stream().allMatch(v -> v.getCurrentViewId().equals(before)), "another view");
    }

    /** A view change can remove a member while an exchange with it fails */
    @Test
    public void anAccusationWaitsForAViewChange() throws Exception {
        start(4, Duration.ofMillis(100));
        var view = views.getFirst();
        var gone = view.getContext().getMember(members.get(2).getId());
        int ring = 0;
        while (gone.isDisabled(ring)) {
            ring++;
        }
        var on = ring;
        var accusing = Thread.ofPlatform().unstarted(() -> view.accuse(gone, on, new IllegalStateException("late")));
        view.viewChange(() -> {
            accusing.start();
            try {
                accusing.join(1_000);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            view.remove(gone.getId());
        });
        accusing.join(10_000);
        assertFalse(accusing.isAlive(), "still accusing");
        assertFalse(gone.isAccused(), "accused a member that the view change removed");
        assertFalse(view.awaitsRebuttal(gone), "timer for a removed member");
    }

    /** An exchange can end after its member was shunned or removed, or after the view it began in */
    @Test
    public void anExchangeThatFailsLateAccusesNobody() throws Exception {
        start(4, Duration.ofMillis(10));
        var view = views.getFirst();
        var failure = new IllegalStateException("late");
        int ring = 0;
        var other = view.getContext().successor(ring, view.getNode(), _ -> true);
        while (other.isDisabled(ring)) {
            ring++;
            other = view.getContext().successor(ring, view.getNode(), _ -> true);
        }
        view.failed(other, ring, DigestAlgorithm.DEFAULT.getOrigin(), failure);
        assertFalse(isHeld(other, ring, view), "accused for a call of another view");

        var gone = view.getContext().getMember(members.get(2).getId());
        view.viewChange(() -> view.remove(gone.getId()));
        ring = 0;
        while (gone.isDisabled(ring)) {
            ring++;
        }
        view.failed(gone, ring, view.getCurrentViewId(), failure);
        view.accuse(gone, ring, failure);
        assertFalse(gone.isAccused(), "accused when removed");
        assertFalse(view.awaitsRebuttal(gone), "timer for a removed member");
    }

    /** One accusation and the note that rebuts it, at the same time. No timer may be left without an accusation */
    @Test
    public void noTimerOutlivesItsAccusation() throws Exception {
        start(4, Duration.ofMillis(100));
        var accused = views.get(2);
        var id = accused.getNode().getId();
        var accuser = predecessorOf(accused);
        var ring = ringOf(accused);
        var view = views.stream().filter(v -> v != accused && v != accuser).findFirst().orElseThrow();
        var held = view.getContext().getMember(id);
        int raced = 0;
        for (int i = 0; i < 300; i++) {
            view.addToView(accused.getNode().getNote());
            var accusation = accuser.getNode().accuse(held, ring);
            accused.getNode().nextNote();
            var note = accused.getNode().getNote();
            var begin = new CyclicBarrier(2);
            var delay = i % 30 * 20_000L;
            var accusing = executor.submit(() -> {
                begin.await();
                return view.add(accusation);
            });
            var rebutting = executor.submit(() -> {
                begin.await();
                LockSupport.parkNanos(delay);
                return view.addToView(note);
            });
            if (accusing.get(10, TimeUnit.SECONDS)) {
                raced++;
            }
            rebutting.get(10, TimeUnit.SECONDS);
            synchronized (held) {
                assertTrue(held.isAccused() || !view.awaitsRebuttal(held), "a timer without accusation, at: " + i);
            }
        }
        assertTrue(raced > 0, "no accusation was ever taken");
        assertTrue(view.getShunnedMembers().isEmpty(), "shunned");
    }

    /** As in a process domain: the connections are kept from when the members were only seeds */
    @Test
    public void aDeadSeedIsDroppedWithOneRouterForAll() throws Exception {
        shared = true;
        start(8, Duration.ofMillis(10));
        var id = members.getFirst().getId();
        closing.removeFirst().run();
        assertTrue(Utils.waitForCondition(60_000, () -> views.stream()
                                                             .skip(1)
                                                             .allMatch(v -> v.getContext().getMember(id) == null)),
                   "the seed is not dropped");
    }

    /** The others may have connections and notes left of the time before */
    @Test
    public void aMemberThatCameBackAndDiedIsDropped() throws Exception {
        comesBackAndDies();
    }

    @Test
    public void aMemberThatCameBackAndDiedIsDroppedWithOneRouterForAll() throws Exception {
        shared = true;
        comesBackAndDies();
    }

    private void comesBackAndDies() throws Exception {
        var gossip = Duration.ofMillis(10);
        start(8, gossip);
        var member = members.getLast();
        var seeds = List.of(new Seed(members.getFirst().getIdentifier().getIdentifier(), "0"));
        dieAndBeDropped(member);
        for (int i = 0; i < 2; i++) {
            var joined = add(member, 8, silent, gossip, seeds);
            assertTrue(joined.await(90, TimeUnit.SECONDS), "did not come back: " + i);
            assertTrue(Utils.waitForCondition(60_000, () -> views.stream()
                                                                 .map(View::getCurrentViewId)
                                                                 .distinct()
                                                                 .count() == 1), "not in one view: " + i);
            dieAndBeDropped(member);
        }
    }

    /** The rounds alone are enough. No view can do without any of the three, so it has to get in again */
    @Test
    public void aMemberOfThreeStartsAgain() throws Exception {
        rebuttalTimes = List.of(Duration.ZERO);
        var gossip = Duration.ofMillis(10);
        start(4, gossip);
        dieAndBeDropped(members.getLast());
        var before = views.getFirst().currentView();
        assertTrue(startAgain(views.getLast(), 4, gossip).await(30, TimeUnit.SECONDS), "did not come back");
        assertEquals(before, views.getLast().currentView());
    }

    /**
     * Two of the four observers do not take it back. The other two know of nothing, and are enough for a new view only: the
     * member does not go on in this one
     */
    @Test
    public void aMemberThatTwoHoldDoesNotGoOnInTheView() throws Exception {
        var before = startsAgainAndIsHeldBy(2, false);
        assertNotEquals(before, views.getLast().currentView());
    }

    /** Else a faulty one could keep an observer out alone */
    @Test
    public void anObserverThatOneHoldsGoesOnInTheView() throws Exception {
        var before = startsAgainAndIsHeldBy(1, true);
        assertEquals(before, views.getLast().currentView());
    }

    /** @return the place of the view that it was in. One with the same members has the same id */
    private Digest startsAgainAndIsHeldBy(int holding, boolean observer) throws Exception {
        var gossip = Duration.ofMillis(10);
        start(8, gossip);
        var observers = views.getFirst().viewManagement.observers();
        assertEquals(4, observers.size());
        var again = views.stream()
                         .skip(1) // the seed
                         .filter(v -> observers.contains(v.getNode().getId()) == observer)
                         .findFirst()
                         .orElseThrow();
        var id = again.getNode().getId();
        var before = again.currentView();
        views.stream()
             .filter(v -> v != again && observers.contains(v.getNode().getId()))
             .limit(holding)
             .forEach(v -> assertTrue(v.shun(id).join()));
        assertTrue(startAgain(again, 8, gossip).await(90, TimeUnit.SECONDS), "did not come back");
        return before;
    }

    /** The process of the member ends, and another one starts. Its view is the last one */
    private CountDownLatch startAgain(View view, int cardinality, Duration gossip) {
        var i = views.indexOf(view);
        var member = members.remove(i);
        views.remove(i);
        closing.remove(i).run();
        var seeds = List.of(new Seed(members.getFirst().getIdentifier().getIdentifier(), "0"));
        return add(member, cardinality, new AtomicBoolean(), gossip, seeds);
    }

    /** Stop the last member, and wait until the others have a view without it */
    private void dieAndBeDropped(ControlledIdentifierMember member) {
        closing.removeLast().run();
        views.removeLast();
        members.removeLast();
        assertTrue(Utils.waitForCondition(60_000, () -> views.stream()
                                                             .allMatch(v -> v.getContext().getMember(member.getId())
                                                             == null)), "the member is not dropped");
        assertTrue(Utils.waitForCondition(60_000, () -> views.stream().map(View::getCurrentViewId).distinct().count()
        == 1), "the others have different views");
    }

    private static boolean isHeld(Participant member, int ring, View by) {
        var held = member.getAccusation(ring);
        return held != null && held.getAccuser().equals(by.getNode().getId());
    }

    /** The first ring the member of the view can be accused on */
    private static int ringOf(View view) {
        int ring = 0;
        while (view.getNode().isDisabled(ring)) {
            ring++;
        }
        return ring;
    }

    /** The view of the member that is to accuse the member of this one */
    private View predecessorOf(View view) {
        var id = view.getContext().predecessor(ringOf(view), view.getNode(), _ -> true).getId();
        return views.stream().filter(v -> v.getNode().getId().equals(id)).findFirst().orElseThrow();
    }

    /** Wait for the condition or the time to pass. None but the last member may be shunned by the others meanwhile */
    private void awaitOnlyTheLastShunned(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        var stalled = members.getLast().getId();
        var end = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                fail("they do not agree: " + verdicts());
            }
            var verdicts = verdicts();
            assertTrue(verdicts.stream().flatMap(v -> v.shunned.stream()).allMatch(stalled::equals),
                       () -> "another was dropped: " + verdicts);
            Thread.sleep(20);
        }
    }

    /** What a member holds of the others */
    private record Verdict(Digest view, Set<Digest> shunned) {
    }

    /** The verdicts of all but the last member */
    private Set<Verdict> verdicts() {
        return others().stream()
                       .map(v -> new Verdict(v.getCurrentViewId(), v.getShunnedMembers()))
                       .collect(Collectors.toSet());
    }

    private List<View> others() {
        return views.subList(0, views.size() - 1);
    }

    /** The view lock is held for as long, so the member answers no gossip. It goes on afterwards */
    private void stallTheLast(Duration duration) {
        var last = views.getLast();
        Thread.ofPlatform().daemon().start(() -> last.viewChange(() -> {
            try {
                Thread.sleep(duration);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
    }

    /**
     * Both sides have shunned the other for silence, and can reach each other again. Neither has enough observers for
     * another view, so nobody is put out, and all are to have each other back
     */
    @Test
    public void bothSidesOfAHealedPartitionAreWholeAgain() throws Exception {
        start(8, Duration.ofMillis(10));
        var observers = views.getFirst().viewManagement.observers();
        assertEquals(4, observers.size());
        var one = new ArrayList<View>();
        var two = new ArrayList<View>();
        Stream.concat(views.stream().filter(v -> observers.contains(v.getNode().getId())),
                      views.stream().filter(v -> !observers.contains(v.getNode().getId())))
              .forEach(v -> (one.size() > two.size() ? two : one).add(v));
        var shunned = new ArrayList<Integer>();
        together(views, () -> { // or the first are back before the last are given up on
            giveUp(one, two);
            giveUp(two, one);
            views.forEach(v -> shunned.add(v.getShunnedMembers().size()));
        });
        assertEquals(Collections.nCopies(8, 4), shunned);

        assertTrue(Utils.waitForCondition(60_000, () -> views.stream().allMatch(
        v -> v.getShunnedMembers().isEmpty() && v.getContext().activeCount() == 8)),
                   () -> "shunned, members, view: " + views.stream()
                                                               .map(v -> v.getShunnedMembers().size() + ", "
                                                               + v.getContext().size() + ", " + v.getCurrentViewId())
                                                               .toList());
        assertEquals(1, views.stream().map(View::getCurrentViewId).distinct().count());
    }

    /** Do it while none of them takes anything of another */
    private static void together(List<View> views, Runnable what) {
        if (views.isEmpty()) {
            what.run();
        } else {
            views.getFirst().viewChange(() -> together(views.subList(1, views.size()), what));
        }
    }

    /** As after a rebuttal that did not come in time */
    private static void giveUp(List<View> on, List<View> of) {
        on.forEach(view -> view.stable(() -> of.forEach(
        lost -> view.gc(view.getContext().getMember(lost.getNode().getId())))));
    }

    /** Start as many members, all in one view */
    private void start(int cardinality, Duration gossip) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        List<Seed> seeds = List.of();
        var joins = new ArrayList<CountDownLatch>();
        int kernel = 1;
        for (int i = 0; i < Math.max(kernel, cardinality); i++) {
            var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
            var last = i > 0 && i == Math.max(kernel, cardinality) - 1;
            var joined = add(member, cardinality, last ? silent : new AtomicBoolean(), gossip, seeds);
            joins.add(joined);
            if (i == 0) {
                assertTrue(joined.await(60, TimeUnit.SECONDS), "did not start");
                seeds = List.of(new Seed(member.getIdentifier().getIdentifier(), "0"));
                // the first member waits for as many others as its context has rings before it admits any of them
                kernel = views.getFirst().getContext().getRingCount();
            } else if (i == kernel - 1) {
                await(joins);
            }
        }
        await(joins);
        var size = views.size();
        assertTrue(Utils.waitForCondition(60_000, () -> views.stream()
                                                             .allMatch(v -> v.getContext().activeCount() == size)
        && views.stream().map(View::getCurrentViewId).distinct().count() == 1), "not in one view");
    }

    /**
     * The silent member still calls the others, hears from them that it is accused, and rebuts within some 10 ms. That is
     * easily missed, but the epoch of its note tells of it afterwards.
     *
     * @param epoch - of its note, before it was silent
     */
    private boolean isAccused(View member, long epoch) {
        var id = member.getNode().getId();
        return member.getNode().getEpoch() > epoch || others().stream().anyMatch(
        v -> v.getShunnedMembers().contains(id) || v.getAccusedMembers().anyMatch(p -> p.getId().equals(id))
        || v.getContext().getMember(id) == null);
    }

    /** Start a view of the member. The last of the views and what closes it are its */
    private CountDownLatch add(ControlledIdentifierMember member, int cardinality, AtomicBoolean silent, Duration gossip,
                               List<Seed> seeds) {
        var metrics = mock(ServerConnectionCache.ServerConnectionCacheMetrics.class);
        doAnswer(_ -> closed.incrementAndGet()).when(metrics).recordCloseConnection();
        var comms = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setMetrics(metrics),
                                                           RouterImpl::defaultServerLimit, null,
                                                           List.of(new Delay(member.getId(), slow, latency)), null,
                                                           new Serving(silent));
        var gateway = shared ? comms : new LocalServer(gateways, member).router(ServerConnectionCache.newBuilder(),
                                                                                executor);
        comms.start();
        if (!shared) {
            gateway.start();
        }
        DynamicContext<Participant> context = DynamicContext.<Participant>newBuilder()
                                                            .setBias(3)
                                                            .setpByz(0.1)
                                                            .setCardinality(cardinality)
                                                            .build();
        parameters.setRebuttalTime(rebuttalTimes.get(views.size() % rebuttalTimes.size()));
        var view = new View(context, member, "0", EventValidation.NONE, Verifiers.from(kerl), comms,
                            parameters.build(), gateway, DigestAlgorithm.DEFAULT, null);
        members.add(member);
        views.add(view);
        closing.add(() -> {
            view.stop();
            comms.close(Duration.ofSeconds(1));
            if (gateway != comms) {
                gateway.close(Duration.ofSeconds(1));
            }
        });
        var joined = new CountDownLatch(1);
        view.start(joined::countDown, gossip, seeds);
        return joined;
    }

    private static void await(List<CountDownLatch> joins) throws InterruptedException {
        for (var joined : joins) {
            assertTrue(joined.await(90, TimeUnit.SECONDS), "did not join: " + joins.indexOf(joined));
        }
    }

    /** Every call to or from a slow member takes as much longer */
    private record Delay(Digest member, Set<Digest> slow, AtomicLong latency) implements ServerInterceptor {
        @Override
        public <Q, A> ServerCall.Listener<Q> interceptCall(ServerCall<Q, A> call, Metadata headers,
                                                           ServerCallHandler<Q, A> next) {
            if (slow.contains(member) || slow.contains(digest(headers.get(Constants.METADATA_CLIENT_ID_KEY)))) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(latency.get()));
            }
            return next.startCall(call, headers);
        }
    }

    /** Runs the tasks of a server. Once silent, the calls are taken, and nothing comes of them */
    private static class Serving extends ThreadPoolExecutor {
        private final AtomicBoolean silent;

        private Serving(AtomicBoolean silent) {
            super(0, Integer.MAX_VALUE, 1, TimeUnit.SECONDS, new SynchronousQueue<>(),
                  Thread.ofVirtual().factory());
            this.silent = silent;
        }

        @Override
        public void execute(Runnable task) {
            if (!silent.get()) {
                super.execute(task);
            }
        }
    }
}
