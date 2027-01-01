/*
 * Copyright (c) 2027, Hal Hildebrand.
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
import com.hellblazer.delos.fireflies.proto.CastVotes;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EventValidation;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * More observers of a view stop than it can change without, and start again with what they have said only after the others
 * have given up on them. The group has to go on.
 *
 * @author hal.hildebrand
 */
public class LateObserversTest {
    private static final Duration GOSSIP = Duration.ofMillis(5);

    /** A process */
    private record Started(View view, Runnable close) {
    }

    private final MemKERL              kerl          = new MemKERL(DigestAlgorithm.DEFAULT);
    private final String               prefix        = UUID.randomUUID().toString();
    private final String               gatewayPrefix = UUID.randomUUID().toString();
    private final ExecutorService      executor      = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<Digest, Kept>    stores        = new HashMap<>();
    private final Map<Digest, Started> running       = Collections.synchronizedMap(new LinkedHashMap<>());
    private final List<Digest>         votedOut      = Collections.synchronizedList(new ArrayList<>());
    private       StereotomyImpl       stereotomy;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
    }

    @AfterEach
    public void after() {
        List.copyOf(running.keySet()).forEach(this::stop);
        executor.shutdown();
    }

    /** The two that are left cannot change the view, and a view of two would never change again */
    @Test
    public void twoOfFourComeBackLate() throws Exception {
        comeBackLate(4, 2, 2);
    }

    /** The others vote for a view of three, and wait for a third vote */
    @Test
    public void twoOfFiveComeBackLate() throws Exception {
        comeBackLate(5, 2, 2);
    }

    @Test
    public void twoOfEightComeBackLate() throws Exception {
        comeBackLate(8, 2, 2);
    }

    /** With it there are enough to leave out the other one */
    @Test
    public void oneOfTwoThatAreLostComesBackLate() throws Exception {
        comeBackLate(4, 2, 1);
    }

    @Test
    public void oneOfTwoThatAreLostOfEightComesBackLate() throws Exception {
        comeBackLate(8, 2, 1);
    }

    private void comeBackLate(int size, int late, int returning) throws Exception {
        var members = new ArrayList<ControlledIdentifierMember>();
        for (int i = 0; i <= size; i++) {
            members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
        }
        assertTrue(start(members.getFirst(), List.of()).await(30, TimeUnit.SECONDS), "did not bootstrap");
        var seeds = List.of(seed(members.getFirst()));
        var joined = new ArrayList<CountDownLatch>();
        for (var member : members.subList(1, size)) {
            joined.add(start(member, seeds));
        }
        for (var latch : joined) {
            assertTrue(latch.await(60, TimeUnit.SECONDS), "did not form: " + sizes());
        }
        assertTrue(Utils.waitForCondition(30_000, () -> agree(size)), "did not form: " + sizes());

        var first = views().iterator().next();
        var observers = first.viewManagement.observers();
        var formed = first.currentView();
        var stopped = members.subList(0, size).stream().filter(m -> observers.contains(m.getId())).limit(late).toList();
        var ids = stopped.stream().map(ControlledIdentifierMember::getId).collect(Collectors.toSet());
        ids.forEach(this::stop);
        assertTrue(observers.size() - late < first.viewMajority(), "the others can change the view");
        assertTrue(Utils.waitForCondition(60_000, () -> views().stream().allMatch(v -> v.getShunnedMembers().equals(ids))),
                   "not given up on");
        // Those that vote have done so by then
        Thread.sleep(3_000);
        views().forEach(v -> assertEquals(formed, v.currentView()));
        if (size - late >= first.viewMajority()) {
            assertEquals(observers.size() - late,
                         views().stream().filter(v -> v.observation(v.getNode().getId()) != null).count(), "votes");
        }

        seeds = running.keySet().stream().limit(2)
                       .map(id -> members.stream().filter(m -> m.getId().equals(id)).findFirst().orElseThrow())
                       .map(LateObserversTest::seed).toList();
        var back = new ArrayList<CountDownLatch>();
        for (var member : stopped.subList(0, returning)) {
            back.add(start(member, seeds));
        }
        for (var latch : back) {
            assertTrue(latch.await(60, TimeUnit.SECONDS), "not back: " + sizes());
        }
        assertTrue(Utils.waitForCondition(60_000, () -> agree(size - late + returning)), "not one group: " + sizes());

        assertTrue(start(members.getLast(), seeds).await(60, TimeUnit.SECONDS), "the view does not change: " + sizes());
        assertTrue(Utils.waitForCondition(60_000, () -> agree(size - late + returning + 1)), "not one group: " + sizes());
        assertTrue(ids.containsAll(votedOut), "one that stayed was voted out");
    }

    private static Seed seed(ControlledIdentifierMember member) {
        return new Seed(member.getIdentifier().getIdentifier(), "0");
    }

    private CountDownLatch start(ControlledIdentifierMember member, List<Seed> seeds) {
        var comms = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder(), executor);
        var gateway = new LocalServer(gatewayPrefix, member).router(ServerConnectionCache.newBuilder(), executor);
        comms.start();
        gateway.start();
        DynamicContext<Participant> context = DynamicContext.<Participant>newBuilder().setBias(3).setpByz(0.1).setCardinality(4).build();
        var view = new View(context, member, "0", EventValidation.NONE, Verifiers.from(kerl), comms,
                            Parameters.newBuilder().build(), gateway, DigestAlgorithm.DEFAULT, null,
                            stores.computeIfAbsent(member.getId(), _ -> new Kept()));
        running.put(member.getId(), new Started(view, () -> {
            comms.close(Duration.ofSeconds(0));
            gateway.close(Duration.ofSeconds(0));
        }));
        // The votes of before still count, and can leave out one that is back. Then it joins anew, as an application does
        view.votedOut().thenRun(() -> {
            votedOut.add(member.getId());
            stop(member.getId());
            start(member, seeds);
        });
        var joined = new CountDownLatch(1);
        view.start(joined::countDown, GOSSIP, seeds);
        return joined;
    }

    private void stop(Digest id) {
        var started = running.remove(id);
        started.view.stop();
        started.close.run();
    }

    private Collection<View> views() {
        synchronized (running) {
            return running.values().stream().map(Started::view).toList();
        }
    }

    private boolean agree(int count) {
        return views().stream().allMatch(v -> v.getContext().size() == count && v.getContext().activeCount() == count
        && v.getShunnedMembers().equals(Set.of()))
        && views().stream().map(View::currentView).distinct().count() == 1;
    }

    private List<Integer> sizes() {
        return views().stream().map(v -> v.getContext().size()).toList();
    }

    private static class Kept implements VoteStore {
        private volatile CastVotes kept;

        @Override
        public Optional<CastVotes> load() {
            return Optional.ofNullable(kept);
        }

        @Override
        public void store(CastVotes votes) {
            kept = votes;
        }
    }
}
