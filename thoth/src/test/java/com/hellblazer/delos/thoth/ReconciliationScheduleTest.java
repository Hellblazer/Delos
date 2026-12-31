/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DelegatedContext;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.thoth.grpc.reconciliation.Reconciliation;
import com.hellblazer.delos.thoth.grpc.reconciliation.ReconciliationService;
import com.hellblazer.delos.thoth.metrics.KerlDhtMetrics;
import com.hellblazer.delos.thoth.proto.Holdings;
import com.hellblazer.delos.thoth.proto.Position;
import com.hellblazer.delos.thoth.proto.Update;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * @author hal.hildebrand
 */
public class ReconciliationScheduleTest {

    @Test
    @SuppressWarnings("unchecked")
    public void aRoundThatThrowsDoesNotEndTheSchedule() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        DynamicContext<Member> context = DynamicContext.<Member>newBuilder().setpByz(0.1).setCardinality(4).build();
        var members = new ArrayList<SigningMember>();
        for (int i = 0; i < 4; i++) {
            members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
            context.activate(members.getLast());
        }

        var space = mock(KerlSpace.class);
        when(space.populate(anyLong(), any(), any(), anyDouble())).thenThrow(new IllegalStateException("no store"))
                                                                  .thenThrow(new AssertionError("worse"))
                                                                  .thenReturn(Holdings.getDefaultInstance());
        var link = mock(ReconciliationService.class);
        when(link.reconcile(any())).thenReturn(Update.getDefaultInstance());
        CommonCommunications<ReconciliationService, Reconciliation> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenReturn(link);

        var started = new AtomicBoolean(true);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var reconciliation = new DhtReconciliationService(started::get, members.getFirst(),
                                                          new DelegatedContext<Member>(
                                                          (Context<Member>) new StaticContext<Member>(context)),
                                                          space, null, 0.01, null, null, KerlDhtMetrics.noOp(),
                                                          DigestAlgorithm.DEFAULT, scheduler);
        reconciliation.bind(comms);
        try {
            reconciliation.schedule(Duration.ofMillis(5));
            verify(link, timeout(10_000).atLeast(3)).reconcile(any());
        } finally {
            started.set(false);
            reconciliation.stop(Duration.ofSeconds(5));
            scheduler.shutdownNow();
        }
    }

    /** Only so many requests are answered at once: the others are told at once to ask again */
    @Test
    public void onlyAFewRequestsAreAnsweredAtOnce() throws Exception {
        var view = view(10);
        var permits = view.context().toleranceLevel() + DhtReconciliationService.SPARE_ANSWERS;
        assertTrue(permits < view.members().size() - 1);

        var answering = new CountDownLatch(permits);
        var release = new CountDownLatch(1);
        var space = mock(KerlSpace.class);
        when(space.reconcile(any(), any())).thenAnswer(_ -> {
            answering.countDown();
            release.await();
            return Update.getDefaultInstance();
        });
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var reconciliation = view.reconciliation(() -> true, space, scheduler);
        var holdings = Holdings.newBuilder().setAfter(Position.newBuilder().setIdentifier("here")).build();
        var last = view.members().getLast().getId();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int i = 1; i <= permits; i++) {
                    var from = view.members().get(i).getId();
                    executor.submit(() -> reconciliation.reconcile(holdings, from));
                }
                assertTrue(answering.await(10, TimeUnit.SECONDS));
                var refused = assertTimeoutPreemptively(Duration.ofSeconds(5),
                                                        () -> reconciliation.reconcile(holdings, last));
                assertEquals(holdings.getAfter(), refused.getReached());
            } finally {
                release.countDown();
            }
        } finally {
            scheduler.shutdownNow();
        }
        // those are done, and the next is answered
        assertFalse(reconciliation.reconcile(holdings, last).hasReached());
        // one that is not known is told to ask again
        var stranger = DigestAlgorithm.DEFAULT.getOrigin();
        assertEquals(holdings.getAfter(), reconciliation.reconcile(holdings, stranger).getReached());
    }

    /** A member that asks again while it is being answered is told to wait, and another is answered */
    @Test
    public void oneMemberDoesNotTakeAllTheAnswers() throws Exception {
        var view = view(4);
        var answering = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new AtomicBoolean(true);
        var space = mock(KerlSpace.class);
        when(space.reconcile(any(), any())).thenAnswer(_ -> {
            if (first.getAndSet(false)) {
                answering.countDown();
                release.await();
            }
            return Update.getDefaultInstance();
        });
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var reconciliation = view.reconciliation(() -> true, space, scheduler);
        var holdings = Holdings.newBuilder().setAfter(Position.newBuilder().setIdentifier("here")).build();
        var greedy = view.members().get(1).getId();
        var other = view.members().get(2).getId();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                executor.submit(() -> reconciliation.reconcile(holdings, greedy));
                assertTrue(answering.await(10, TimeUnit.SECONDS));
                assertEquals(holdings.getAfter(), reconciliation.reconcile(holdings, greedy).getReached());
                assertFalse(reconciliation.reconcile(holdings, other).hasReached());
            } finally {
                release.countDown();
            }
        } finally {
            scheduler.shutdownNow();
        }
    }

    /**
     * Each of the others is asked in its turn, about all that the one that asks is to hold. The one that answers may be
     * a former holder, and the only one to have it
     */
    @Test
    @SuppressWarnings("unchecked")
    public void eachOfTheOthersIsAskedInTurnAboutWhatTheAskerHolds() throws Exception {
        var view = view(10);
        var me = view.members().getFirst();
        var others = view.members().size() - 1;

        var asked = new AtomicReference<Member>();
        var rounds = new CopyOnWriteArrayList<Asked>();
        var space = mock(KerlSpace.class);
        when(space.populate(anyLong(), any(), any(), anyDouble())).thenAnswer(invocation -> {
            rounds.add(new Asked(asked.get(), invocation.getArgument(2)));
            return Holdings.getDefaultInstance();
        });
        var answered = new AtomicReference<Predicate<Digest>>();
        when(space.reconcile(any(), any())).thenAnswer(invocation -> {
            answered.set(invocation.getArgument(1));
            return Update.getDefaultInstance();
        });
        var link = mock(ReconciliationService.class);
        when(link.reconcile(any())).thenReturn(Update.getDefaultInstance());
        CommonCommunications<ReconciliationService, Reconciliation> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenAnswer(invocation -> {
            asked.set(invocation.getArgument(0));
            return link;
        });

        var started = new AtomicBoolean(true);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var reconciliation = view.reconciliation(started::get, space, scheduler);
        reconciliation.bind(comms);
        try {
            reconciliation.schedule(Duration.ofMillis(5));
            verify(link, timeout(10_000).atLeast(2 * others)).reconcile(any());
        } finally {
            started.set(false);
            reconciliation.stop(Duration.ofSeconds(5));
            scheduler.shutdownNow();
        }

        var turns = rounds.stream().limit(2L * others).map(Asked::peer).toList();
        assertEquals(others, new HashSet<>(turns.subList(0, others)).size());
        assertEquals(turns.subList(0, others), turns.subList(others, 2 * others));

        var peer = rounds.getFirst().peer();
        reconciliation.reconcile(Holdings.getDefaultInstance(), peer.getId());
        var former = 0;
        for (int i = 0; i < 500; i++) {
            var placement = DigestAlgorithm.DEFAULT.digest("identifier " + i);
            var holders = view.context().bftSubset(placement);
            assertEquals(holders.contains(me), rounds.getFirst().wanted().test(placement));
            assertEquals(holders.contains(peer), answered.get().test(placement));
            if (holders.contains(peer) && !holders.contains(me)) {
                former++;
            }
        }
        assertTrue(former > 0, "this member holds all that the peer does");
    }

    /** Whatever is answered, or goes wrong, the next request is of a bounded size and goes on */
    @Test
    @SuppressWarnings("unchecked")
    public void noAnswerHoldsTheRequestsWhereTheyAre() throws Exception {
        // with one other member, every request goes to it
        var view = view(4, 2);
        var width = DigestAlgorithm.DEFAULT.getOrigin().getBytes().length * 4 / 3 + 1;
        var good = Position.newBuilder().setIdentifier("c".repeat(width)).setSequenceNumber(1).build();
        var huge = "z".repeat(4 * 1024 * 1024 - 1024);
        var carrying = good.toBuilder()
                           .setUnknownFields(UnknownFieldSet.newBuilder()
                                                            .addField(99, UnknownFieldSet.Field.newBuilder()
                                                                                               .addLengthDelimited(
                                                                                               ByteString.copyFromUtf8(
                                                                                               huge))
                                                                                               .build())
                                                            .build())
                           .build();

        var cursors = new CopyOnWriteArrayList<Position>();
        var space = mock(KerlSpace.class);
        when(space.populate(anyLong(), any(), any(), anyDouble())).thenAnswer(invocation -> {
            Position after = invocation.getArgument(1);
            cursors.add(after);
            return Holdings.newBuilder().setAfter(after).build();
        });
        var link = mock(ReconciliationService.class);
        when(link.reconcile(any())).thenReturn(Update.newBuilder().setReached(good).build())
                                   .thenReturn(Update.newBuilder()
                                                     .setReached(Position.newBuilder().setIdentifier(huge))
                                                     .build())
                                   .thenReturn(Update.newBuilder().setReached(carrying).build())
                                   .thenThrow(new IllegalStateException("too large"))
                                   .thenReturn(Update.getDefaultInstance());
        CommonCommunications<ReconciliationService, Reconciliation> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenReturn(link);

        var started = new AtomicBoolean(true);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var reconciliation = view.reconciliation(started::get, space, scheduler);
        reconciliation.bind(comms);
        try {
            reconciliation.schedule(Duration.ofMillis(5));
            verify(link, timeout(10_000).atLeast(5)).reconcile(any());
        } finally {
            started.set(false);
            reconciliation.stop(Duration.ofSeconds(5));
            scheduler.shutdownNow();
        }

        var start = Position.getDefaultInstance();
        var seen = cursors.subList(0, 5);
        var sizes = seen.stream().map(Position::getSerializedSize).toList();
        assertTrue(sizes.stream().allMatch(size -> size < 256), "requests from positions of %s bytes".formatted(sizes));
        assertEquals(List.of(start, good, start, good, start), seen);
    }

    /**
     * Members have left that held what this one is to hold now. The others are asked before they can leave too, and for all
     * that they have
     */
    @Test
    public void theOthersAreAskedAtOnceWhenAMemberHasLeft() throws Exception {
        var view = view(10);
        var others = view.members().size() - 2;
        var rounds = new Rounds(view);
        rounds.settle();
        rounds.answer = twoStretches();

        rounds.change(view.without(view.members().getLast()));
        // the others may not have the new view at once, so the first round is as always
        assertEquals(Rounds.PERIOD, rounds.run(1));
        rounds.asked.clear();
        // the one that was asked in that round is past its first stretch, and is asked from the start after the rest
        assertEquals(Rounds.PACE.multipliedBy(2 * others).plus(Rounds.PERIOD), rounds.run(2 * others + 1));
        assertEquals(others, new HashSet<>(rounds.asked.subList(0, others)).size());
        assertEquals(rounds.asked.subList(0, others), rounds.asked.subList(others, 2 * others));

        // and then as always
        assertEquals(Rounds.PERIOD.multipliedBy(5), rounds.run(5));
    }

    /** The member that takes the place of one that has left can come from anywhere on the rings */
    @Test
    public void nobodyThatHoldsMoreIsMissed() throws Exception {
        var view = view(13);
        var me = view.members().getFirst();
        var placements = IntStream.range(0, 2_000).mapToObj(i -> DigestAlgorithm.DEFAULT.digest("placement " + i)).toList();
        var gained = 0;
        for (var gone : view.members().subList(1, 13)) {
            var next = view.without(gone);
            if (placements.stream()
                          .noneMatch(p -> next.bftSubset(p).contains(me) && !view.context().bftSubset(p).contains(me))) {
                continue;
            }
            gained++;
            var rounds = new Rounds(view);
            rounds.settle();
            rounds.change(next);
            rounds.run(1);
            assertEquals(Rounds.PACE, rounds.run(1), "nobody is asked at once without: " + gone.getId());
        }
        assertTrue(gained > 0, "this member never holds more");
    }

    /** One leaves in each period. Nobody waits until that has ended, and those that are being asked are asked to the end */
    @Test
    public void membersThatLeaveOneAfterTheOtherPutNothingOff() throws Exception {
        var view = view(13);
        var rounds = new Rounds(view);
        rounds.settle();
        rounds.answer = twoStretches();

        var left = new ArrayList<Member>();
        for (int i = 0; i < 4; i++) {
            left.add(view.members().get(12 - i));
            rounds.change(view.without(left.toArray(Member[]::new)));
            for (var step = Duration.ZERO; step.compareTo(Rounds.PERIOD) < 0; ) {
                step = step.plus(rounds.run(1));
            }
        }
        var stayed = view.members().subList(1, 9);
        for (var m : stayed) {
            assertTrue(rounds.asked.stream().filter(m::equals).count() >= 4, "asked %s times: %s".formatted(
            rounds.asked.stream().filter(m::equals).count(), m.getId()));
        }
        // each ends with a pass that has begun after the last change
        rounds.asked.clear();
        rounds.settle();
        for (var m : stayed) {
            assertTrue(rounds.asked.stream().filter(m::equals).count() >= 2, "not asked after the last: " + m.getId());
        }
    }

    /** The others may have the first of two changes when they are asked, and not yet the second */
    @Test
    public void aChangeWhileTheOneBeforeItWaitsHasThemAskedOnceMore() throws Exception {
        var view = view(13);
        var rounds = new Rounds(view);
        rounds.settle();

        var left = new ArrayList<Member>();
        for (int i = 0; i < 3; i++) {
            left.add(view.members().get(12 - i));
            rounds.change(view.without(left.toArray(Member[]::new)));
            rounds.run(2); // the second and the third come while the others are asked for the first
        }
        rounds.asked.clear();
        rounds.settle();
        for (var m : view.members().subList(1, 10)) {
            assertTrue(rounds.asked.stream().filter(m::equals).count() >= 2, "not asked for each: " + m.getId());
        }
    }

    @Test
    public void aMemberThatIsLeftAloneWaitsAsAlways() throws Exception {
        var view = view(4);
        var rounds = new Rounds(view);
        rounds.settle();
        rounds.answer = twoStretches();
        rounds.change(view.without(view.members().getLast()));
        rounds.run(2);
        rounds.change(view.without(view.members().subList(1, 4).toArray(Member[]::new)));
        rounds.run(1);
        assertEquals(Rounds.PERIOD.multipliedBy(5), rounds.run(5));
    }

    /** One that joins takes the place of others, and leaves the rest where they were */
    @Test
    public void nobodyIsAskedAtOnceWhenAMemberHasJoined() throws Exception {
        var view = view(10);
        var rounds = new Rounds(view);
        rounds.change(view.without(view.members().getLast()));
        rounds.settle();
        rounds.change(view.context());
        assertEquals(Rounds.PERIOD.multipliedBy(20), rounds.run(20));
    }

    /** Those that do not answer, and those that never come to an end, take a part of the requests only */
    @Test
    public void nobodyKeepsAMemberAskingAtOnce() throws Exception {
        var view = view(10);
        var others = view.members().size() - 2;
        var rounds = new Rounds(view);
        rounds.settle();

        rounds.answer = _ -> {
            throw new IllegalStateException("gone");
        };
        rounds.change(view.without(view.members().getLast()));
        rounds.run(1);
        var tries = DhtReconciliationService.TRIES;
        assertEquals(Rounds.PACE.multipliedBy(others - 1).plus(Rounds.PERIOD).multipliedBy(tries),
                     rounds.run(tries * others));
        assertEquals(Rounds.PERIOD.multipliedBy(5), rounds.run(5));

        var steps = new AtomicInteger();
        rounds.answer = _ -> Update.newBuilder().setReached(at(steps.incrementAndGet())).build();
        rounds.change(view.context());
        rounds.change(view.without(view.members().getLast()));
        rounds.run(1);
        var requests = DhtReconciliationService.REQUESTS * others;
        assertEquals(Rounds.PACE.multipliedBy(requests - 1).plus(Rounds.PERIOD), rounds.run(requests));
        assertEquals(Rounds.PERIOD.multipliedBy(5), rounds.run(5));
    }

    private static Position at(long sequenceNumber) {
        return Position.newBuilder()
                       .setIdentifier("c".repeat(DigestAlgorithm.DEFAULT.getOrigin().getBytes().length * 4 / 3 + 1))
                       .setSequenceNumber(sequenceNumber)
                       .build();
    }

    private static Function<Holdings, Update> twoStretches() {
        return holdings -> holdings.getAfter().equals(at(1)) ? Update.getDefaultInstance()
                                                             : Update.newBuilder().setReached(at(1)).build();
    }

    /** Runs the rounds one after the other, and counts the time between them */
    private static class Rounds {
        private static final Duration PERIOD = Duration.ofSeconds(32);
        private static final Duration PACE   = PERIOD.dividedBy(DhtReconciliationService.PACE);

        private final List<Member>                 asked = new CopyOnWriteArrayList<>();
        private final LinkedBlockingQueue<Callable<?>> next = new LinkedBlockingQueue<>();
        private final AtomicLong                   waited = new AtomicLong();
        private final DelegatedContext<Member>     context;
        private final DhtReconciliationService     reconciliation;
        private volatile Function<Holdings, Update> answer = _ -> Update.getDefaultInstance();

        @SuppressWarnings("unchecked")
        private Rounds(View view) {
            context = new DelegatedContext<>((Context<Member>) view.context());
            var space = mock(KerlSpace.class);
            when(space.populate(anyLong(), any(), any(), anyDouble())).thenAnswer(
            invocation -> Holdings.newBuilder().setAfter((Position) invocation.getArgument(1)).build());
            var link = mock(ReconciliationService.class);
            when(link.reconcile(any())).thenAnswer(invocation -> answer.apply(invocation.getArgument(0)));
            CommonCommunications<ReconciliationService, Reconciliation> comms = mock(CommonCommunications.class);
            when(comms.connect(any())).thenAnswer(invocation -> {
                asked.add(invocation.getArgument(0));
                return link;
            });
            var scheduler = mock(ScheduledExecutorService.class);
            when(scheduler.schedule(any(Callable.class), anyLong(), any())).thenAnswer(invocation -> {
                TimeUnit unit = invocation.getArgument(2);
                waited.addAndGet(unit.toNanos(invocation.getArgument(1)));
                next.add(invocation.getArgument(0));
                return null;
            });
            reconciliation = new DhtReconciliationService(() -> true, view.members().getFirst(), context, space, null,
                                                          0.01, null, null, KerlDhtMetrics.noOp(),
                                                          DigestAlgorithm.DEFAULT, scheduler);
            reconciliation.bind(comms);
            reconciliation.schedule(PERIOD);
        }

        private void change(Context<Member> view) {
            reconciliation.nextView(view);
            context.setContext(view);
        }

        /** The first view, or the last, and all that follows from it */
        private void settle() throws Exception {
            reconciliation.nextView(context);
            for (int ordinary = 0; ordinary < 3; ) {
                ordinary = run(1).equals(PERIOD) ? ordinary + 1 : 0;
            }
        }

        /** @return the time that is waited after each of these rounds, in all */
        private Duration run(int rounds) throws Exception {
            var before = waited.get();
            for (int i = 0; i < rounds; i++) {
                var round = next.poll(10, TimeUnit.SECONDS);
                assertNotNull(round, "no round follows");
                round.call();
                var following = next.poll(10, TimeUnit.SECONDS);
                assertNotNull(following, "no round follows");
                next.add(following);
            }
            return Duration.ofNanos(waited.get() - before);
        }
    }

    private View view(int size) throws Exception {
        return view(size, size);
    }

    private View view(int cardinality, int active) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        DynamicContext<Member> context = DynamicContext.<Member>newBuilder()
                                                       .setpByz(0.1)
                                                       .setCardinality(cardinality)
                                                       .build();
        var members = new ArrayList<SigningMember>();
        for (int i = 0; i < active; i++) {
            members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
            context.activate(members.getLast());
        }
        return new View(new StaticContext<Member>(context), members, cardinality);
    }

    /** The members of a context, and the reconciliation of the first of them */
    private record View(StaticContext<Member> context, List<SigningMember> members, int cardinality) {
        /** The view after some have left */
        private StaticContext<Member> without(Member... gone) {
            DynamicContext<Member> next = DynamicContext.<Member>newBuilder()
                                                        .setpByz(0.1)
                                                        .setCardinality(cardinality)
                                                        .build();
            members.stream().filter(m -> !List.of(gone).contains(m)).forEach(next::activate);
            return new StaticContext<>(next);
        }

        @SuppressWarnings("unchecked")
        private DhtReconciliationService reconciliation(Supplier<Boolean> started, KerlSpace space,
                                                        ScheduledExecutorService scheduler) {
            return new DhtReconciliationService(started, members.getFirst(),
                                                new DelegatedContext<Member>((Context<Member>) context), space, null,
                                                0.01, null, null, KerlDhtMetrics.noOp(), DigestAlgorithm.DEFAULT, scheduler);
        }
    }

    private record Asked(Member peer, Predicate<Digest> wanted) {
    }
}
