/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.View.Participant;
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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A member that is stopped while the members of the view have not answered its request to join
 *
 * @author hal.hildebrand
 */
public class StoppedJoinerTest {
    private static final int      CARDINALITY = 5;
    private static final Duration GOSSIP      = Duration.ofMillis(10);

    private final List<ControlledIdentifierMember> members = new ArrayList<>();
    private final List<Router>                     routers = new ArrayList<>();
    private final List<View>                       views   = new ArrayList<>();
    private       ExecutorService                  executor;

    @AfterEach
    public void after() {
        views.forEach(View::stop);
        routers.forEach(r -> r.close(Duration.ofSeconds(1)));
        executor.shutdown();
    }

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 7, 7, 7 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var prefix = UUID.randomUUID().toString();
        for (int i = 0; i < CARDINALITY; i++) {
            members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
            routers.add(new LocalServer(prefix, members.getLast()).router(ServerConnectionCache.newBuilder()
                                                                                              .setTarget(10),
                                                                          executor));
            routers.getLast().start();
            var context = DynamicContext.<Participant>newBuilder().setBias(3).setpByz(0.1).setCardinality(CARDINALITY);
            views.add(new View(context.build(), members.getLast(), "0", EventValidation.NONE, Verifiers.from(kerl),
                               routers.getLast(), Parameters.newBuilder().build(), DigestAlgorithm.DEFAULT, null));
        }
    }

    /** By then its keys may be erased and its stores closed */
    @Test
    public void anAnswerAfterTheEndChangesNothing() throws Exception {
        var founded = new CountDownLatch(1);
        views.getFirst().start(founded::countDown, GOSSIP, List.of());
        assertTrue(founded.await(30, TimeUnit.SECONDS));
        var seeds = List.of(new View.Seed(members.getFirst().getIdentifier().getIdentifier(), "0"));
        views.stream().skip(1).forEach(v -> v.start(new CompletableFuture<>(), GOSSIP, seeds));

        var stopped = views.getLast();
        assertTrue(Utils.waitForCondition(30_000, 1, () -> !stopped.unanswered.isEmpty()));
        stopped.stop();
        assertTrue(stopped.awaitTermination(Duration.ofSeconds(5)));
        var last = stopped.currentView();

        var others = views.subList(0, CARDINALITY - 1);
        assertTrue(Utils.waitForCondition(60_000, () -> others.stream()
                                                              .allMatch(v -> v.getContext().activeCount()
                                                              >= CARDINALITY - 1)), "the others have no view");
        Thread.sleep(1_000);
        assertEquals(last, stopped.currentView());
        assertTrue(stopped.getContext().activeCount() <= 1);
    }
}
