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
     * Some of those that held what this member is to hold now have left. The others are asked before they can leave too,
     * and for all that they have, with no more than one period between two rounds that got somewhere
     */
    @Test
    public void theOthersAreAskedAtOnceWhenAHolderHasLeft() throws Exception {
        var view = view(10);
        var others = view.members().size() - 2;
        var rounds = new Rounds(view);
        // each has two stretches
        var middle = Position.newBuilder()
                             .setIdentifier("c".repeat(DigestAlgorithm.DEFAULT.getOrigin().getBytes().length * 4 / 3 + 1))
                             .build();
        rounds.answer = holdings -> holdings.getAfter().equals(middle) ? Update.getDefaultInstance()
                                                                       : Update.newBuilder().setReached(middle).build();
        rounds.reconciliation.nextView(view.context());
        rounds.run(2 + 2 * view.members().size());
        rounds.clear();

        rounds.change(view.without(view.members().getLast()));
        // the others may not have the new view at once, so the first one is as always
        var periods = rounds.run(1 + 2 * others);
        assertEquals(2, periods);
        var asked = rounds.asked.subList(1, 1 + 2 * others);
        assertEquals(others, new HashSet<>(asked.subList(0, others)).size());
        assertEquals(asked.subList(0, others), asked.subList(others, 2 * others));

        // and then as always
        assertEquals(5, rounds.run(5));
    }

    /** One that joins takes the place of others, and leaves the rest where they were */
    @Test
    public void nobodyIsAskedAtOnceWhenAMemberHasJoined() throws Exception {
        var view = view(10);
        var rounds = new Rounds(view);
        rounds.change(view.without(view.members().getLast()));
        rounds.run(2 + view.members().size());
        rounds.change(view.context());
        assertEquals(20, rounds.run(20));
    }

    /** Those that do not answer, and those that never come to an end, take a part of the requests only */
    @Test
    public void nobodyKeepsAMemberAskingAtOnce() throws Exception {
        var view = view(10);
        var others = view.members().size() - 2;
        var rounds = new Rounds(view);
        rounds.reconciliation.nextView(view.context());
        rounds.run(2 + view.members().size());

        rounds.answer = _ -> {
            throw new IllegalStateException("gone");
        };
        rounds.change(view.without(view.members().getLast()));
        var tries = DhtReconciliationService.TRIES;
        assertEquals(1 + tries, rounds.run(1 + tries * others));
        assertEquals(5, rounds.run(5));

        var steps = new AtomicInteger();
        var identifier = "c".repeat(DigestAlgorithm.DEFAULT.getOrigin().getBytes().length * 4 / 3 + 1);
        rounds.answer = _ -> Update.newBuilder()
                                   .setReached(Position.newBuilder()
                                                       .setIdentifier(identifier)
                                                       .setSequenceNumber(steps.incrementAndGet()))
                                   .build();
        rounds.clear();
        rounds.change(view.context());
        rounds.change(view.without(view.members().getLast()));
        rounds.run(1 + (DhtReconciliationService.SWEEPS + 1) * others);
        assertEquals(5, rounds.run(5));
    }

    /** Runs the rounds one after the other, and counts the periods between them */
    private static class Rounds {
        private static final Duration PERIOD = Duration.ofSeconds(1);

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

        private void clear() {
            asked.clear();
        }

        /** @return the periods that are waited for after each of these rounds, in all */
        private long run(int rounds) throws Exception {
            var before = waited.get();
            for (int i = 0; i < rounds; i++) {
                var round = next.poll(10, TimeUnit.SECONDS);
                assertNotNull(round, "no round follows");
                round.call();
                var following = next.poll(10, TimeUnit.SECONDS);
                assertNotNull(following, "no round follows");
                next.add(following);
            }
            return (waited.get() - before) / PERIOD.toNanos();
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
        /** The view after one has left */
        private StaticContext<Member> without(Member gone) {
            DynamicContext<Member> next = DynamicContext.<Member>newBuilder()
                                                        .setpByz(0.1)
                                                        .setCardinality(cardinality)
                                                        .build();
            members.stream().filter(m -> !m.equals(gone)).forEach(next::activate);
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
