/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.archipelago.LocalServer;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    private final AtomicBoolean                    silent   = new AtomicBoolean();
    private final ExecutorService                  executor = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    public void after() {
        closing.forEach(Runnable::run);
        executor.shutdown();
    }

    /** One that takes calls and never answers them does not hold up the rounds of the others, and is accused */
    @Test
    public void theOthersGoOn() throws Exception {
        start(4, Duration.ofMillis(10));
        silent.set(true);
        var others = others();
        var before = others.stream().map(View::currentRound).toList();
        Thread.sleep(3_000); // less than the time it has to answer
        for (int i = 0; i < others.size(); i++) {
            var rounds = others.get(i).currentRound() - before.get(i);
            assertTrue(rounds > 50, "rounds of: " + i + " in 3 seconds: " + rounds);
        }
        var id = members.getLast().getId();
        assertTrue(Utils.waitForCondition(60_000, () -> others.stream().anyMatch(
        v -> v.getShunnedMembers().contains(id) || v.getAccusedMembers().anyMatch(p -> p.getId().equals(id))
        || v.getContext().getMember(id) == null)), "nobody accuses the silent member");
    }

    @Test
    public void nobodyDropsAMemberThatStallsForAShortTime() throws Exception {
        start(12, Duration.ofMillis(10));
        stallTheLast(Duration.ofSeconds(2));
        var end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < end) {
            assertEquals(Set.of(), verdicts().stream().flatMap(v -> v.shunned.stream()).collect(Collectors.toSet()));
            Thread.sleep(50);
        }
        assertEquals(1, verdicts().size());
    }

    @Test
    public void theOthersAgreeOnAMemberThatStalls() throws Exception {
        agreeAfter(Duration.ofSeconds(8), Duration.ofMillis(10));
    }

    @Test
    public void theOthersAgreeOnAMemberThatStallsWithSlowGossip() throws Exception {
        agreeAfter(Duration.ofSeconds(20), Duration.ofMillis(100));
    }

    private void agreeAfter(Duration stall, Duration gossip) throws Exception {
        start(12, gossip);
        stallTheLast(stall);
        Thread.sleep(stall.toMillis());
        assertTrue(Utils.waitForCondition(60_000, () -> verdicts().size() == 1),
                   () -> "they do not agree: " + verdicts());
        Thread.sleep(10_000);
        var verdicts = verdicts();
        assertEquals(1, verdicts.size(), () -> "they do not agree any longer: " + verdicts);
        var stalled = members.getLast().getId();
        assertTrue(verdicts.iterator().next().shunned.stream().allMatch(stalled::equals),
                   () -> "another was dropped: " + verdicts);
        assertTrue(others().stream().allMatch(v -> v.getContext().activeCount() >= 11), "members are missing");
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

    /** Start as many members, all in one view */
    private void start(int cardinality, Duration gossip) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        var prefix = UUID.randomUUID().toString();
        var gatewayPrefix = UUID.randomUUID().toString();
        List<Seed> seeds = List.of();
        var joins = new ArrayList<CountDownLatch>();
        int kernel = 1;
        for (int i = 0; i < Math.max(kernel, cardinality); i++) {
            var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
            var serving = i > 0 && i == Math.max(kernel, cardinality) - 1 ? new Dropping(silent) : executor;
            var comms = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder(), serving);
            var gateway = new LocalServer(gatewayPrefix, member).router(ServerConnectionCache.newBuilder(), executor);
            comms.start();
            gateway.start();
            DynamicContext<Participant> context = DynamicContext.<Participant>newBuilder()
                                                                .setBias(3)
                                                                .setpByz(0.1)
                                                                .setCardinality(cardinality)
                                                                .build();
            var view = new View(context, member, "0", EventValidation.NONE, Verifiers.from(kerl), comms,
                                Parameters.newBuilder().build(), gateway, DigestAlgorithm.DEFAULT, null);
            members.add(member);
            views.add(view);
            closing.add(() -> {
                view.stop();
                comms.close(Duration.ofSeconds(1));
                gateway.close(Duration.ofSeconds(1));
            });
            var joined = new CountDownLatch(1);
            view.start(joined::countDown, gossip, seeds);
            joins.add(joined);
            if (i == 0) {
                assertTrue(joined.await(60, TimeUnit.SECONDS), "did not start");
                seeds = List.of(new Seed(member.getIdentifier().getIdentifier(), "0"));
                // the first member waits for as many others as its context has rings before it admits any of them
                kernel = context.getRingCount();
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

    private static void await(List<CountDownLatch> joins) throws InterruptedException {
        for (var joined : joins) {
            assertTrue(joined.await(90, TimeUnit.SECONDS), "did not join: " + joins.indexOf(joined));
        }
    }

    /** Runs the tasks of a server until it is told to be silent. The calls are then taken, and nothing comes of them */
    private static class Dropping extends ThreadPoolExecutor {
        private final AtomicBoolean silent;

        private Dropping(AtomicBoolean silent) {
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
