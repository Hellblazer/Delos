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

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A view that has lost a member, and so holds fewer members than it has rings, still admits members
 *
 * @author hal.hildebrand
 */
public class ViewShrinkTest {

    private final List<View>      views   = new ArrayList<>();
    private final List<Runnable>  closing = new ArrayList<>();
    private       ExecutorService executor;

    @AfterEach
    public void after() {
        views.forEach(View::stop);
        closing.forEach(Runnable::run);
        executor.shutdown();
    }

    @Test
    public void aViewSmallerThanItsRingsAdmitsMembers() throws Exception {
        aViewSmallerThanItsRingsAdmitsMembers(3);
    }

    @Test
    public void aViewSmallerThanItsRingsAdmitsMembersWithABiasOfFour() throws Exception {
        aViewSmallerThanItsRingsAdmitsMembers(4);
    }

    @Test
    public void aViewSmallerThanItsRingsAdmitsMembersWithABiasOfFive() throws Exception {
        aViewSmallerThanItsRingsAdmitsMembers(5);
    }

    private void aViewSmallerThanItsRingsAdmitsMembers(int bias) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 9, 9, 9 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var prefix = UUID.randomUUID().toString();
        var gatewayPrefix = UUID.randomUUID().toString();
        var rings = DynamicContext.<Participant>newBuilder().setBias(bias).setpByz(0.1).setCardinality(4).build()
                                  .getRingCount();
        var members = new ArrayList<ControlledIdentifierMember>();
        var stops = new ArrayList<Runnable>();
        for (int i = 0; i <= rings; i++) {
            var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
            members.add(member);
            var comms = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder(), executor);
            var gateway = new LocalServer(gatewayPrefix, member).router(ServerConnectionCache.newBuilder(), executor);
            comms.start();
            gateway.start();
            DynamicContext<Participant> context = DynamicContext.<Participant>newBuilder()
                                                                .setBias(bias)
                                                                .setpByz(0.1)
                                                                .setCardinality(4)
                                                                .build();
            var view = new View(context, member, "0", EventValidation.NONE, Verifiers.from(kerl), comms,
                                Parameters.newBuilder().build(), gateway, DigestAlgorithm.DEFAULT, null);
            views.add(view);
            Runnable close = () -> {
                comms.close(Duration.ofSeconds(0));
                gateway.close(Duration.ofSeconds(0));
            };
            stops.add(close);
            closing.add(close);
        }
        var gossip = Duration.ofMillis(5);
        var seeds = List.of(new Seed(members.getFirst().getIdentifier().getIdentifier(), "0"));

        var bootstrapped = new CountDownLatch(1);
        views.getFirst().start(bootstrapped::countDown, gossip, List.of());
        assertTrue(bootstrapped.await(30, TimeUnit.SECONDS), "did not bootstrap");

        var joined = new CountDownLatch(rings - 1);
        views.subList(1, rings).forEach(view -> view.start(joined::countDown, gossip, seeds));
        assertTrue(joined.await(60, TimeUnit.SECONDS), "did not form: " + sizes());
        var formed = views.subList(0, rings);
        assertTrue(Utils.waitForCondition(30_000, () -> formed.stream().allMatch(v -> holds(v, rings))),
                   "did not form: " + sizes());

        views.get(rings - 1).stop();
        stops.get(rings - 1).run();
        var remaining = views.subList(0, rings - 1);
        assertTrue(Utils.waitForCondition(60_000, () -> remaining.stream().allMatch(v -> holds(v, rings - 1))),
                   "the lost member was not removed: " + sizes());
        assertTrue(remaining.getFirst().getContext().size() < remaining.getFirst().getContext().getRingCount(),
                   "the view must be smaller than its ring count for this test to mean anything");

        var admitted = new CountDownLatch(1);
        views.get(rings).start(admitted::countDown, gossip, seeds);
        assertTrue(admitted.await(60, TimeUnit.SECONDS), "the new member was not admitted: " + sizes());
        var after = new ArrayList<>(remaining);
        after.add(views.get(rings));
        assertTrue(Utils.waitForCondition(30_000, () -> after.stream().allMatch(v -> holds(v, rings))),
                   "views did not agree: " + sizes());
        // A member announces the view after it has changed its members
        assertTrue(Utils.waitForCondition(30_000, () -> after.stream().map(View::getCurrentViewId).distinct().count() == 1),
                   "views differ");
    }

    private boolean holds(View view, int count) {
        return view.getContext().size() == count && view.getContext().activeCount() == count;
    }

    private List<Integer> sizes() {
        return views.stream().map(v -> v.getContext().size()).toList();
    }
}
