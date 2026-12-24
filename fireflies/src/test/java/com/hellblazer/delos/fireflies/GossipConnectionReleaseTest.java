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
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A view gives back the connection of every gossip, so that the cache can close it when it is idle
 *
 * @author hal.hildebrand
 */
public class GossipConnectionReleaseTest {

    @Test
    public void connectionsAreReleased() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var prefix = UUID.randomUUID().toString();
        var gatewayPrefix = UUID.randomUUID().toString();
        var borrowed = new AtomicInteger();
        var released = new AtomicInteger();
        var closing = new ArrayList<Runnable>();
        try {
            var views = new ArrayList<View>();
            List<Seed> seeds = List.of();
            // the first member waits for as many others as its context has rings before it admits any of them
            var joins = new ArrayList<CountDownLatch>();
            int members = 1;
            for (int i = 0; i < members; i++) {
                var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
                var comms = new LocalServer(prefix, member).router(
                ServerConnectionCache.newBuilder().setMetrics(counting(borrowed, released)), executor);
                var gateway = new LocalServer(gatewayPrefix, member).router(ServerConnectionCache.newBuilder(),
                                                                            executor);
                comms.start();
                gateway.start();
                DynamicContext<Participant> context = DynamicContext.<Participant>newBuilder()
                                                                    .setBias(3)
                                                                    .setpByz(0.1)
                                                                    .setCardinality(4)
                                                                    .build();
                var view = new View(context, member, "0", EventValidation.NONE, Verifiers.from(kerl), comms,
                                    Parameters.newBuilder().build(), gateway, DigestAlgorithm.DEFAULT, null);
                views.add(view);
                members = context.getRingCount();
                closing.add(() -> {
                    view.stop();
                    comms.close(Duration.ofSeconds(1));
                    gateway.close(Duration.ofSeconds(1));
                });
                var joined = new CountDownLatch(1);
                view.start(joined::countDown, Duration.ofMillis(10), seeds);
                joins.add(joined);
                if (i == 0) {
                    assertTrue(joined.await(60, TimeUnit.SECONDS), "did not start");
                    seeds = List.of(new Seed(member.getIdentifier().getIdentifier(), "0"));
                }
            }
            for (var joined : joins) {
                assertTrue(joined.await(60, TimeUnit.SECONDS), "did not join: " + joins.indexOf(joined));
            }
            assertTrue(Utils.waitForCondition(30_000, () -> borrowed.get() > 20),
                       "a connection that is not released is borrowed once: " + borrowed.get());
            views.forEach(View::stop);
            assertTrue(Utils.waitForCondition(10_000, () -> borrowed.get() == released.get()),
                       "borrowed: " + borrowed + " released: " + released);
        } finally {
            closing.forEach(Runnable::run);
            executor.shutdown();
        }
    }

    /** Counts the connections that were taken into use, and those that nobody uses any longer */
    private static ServerConnectionCache.ServerConnectionCacheMetrics counting(AtomicInteger borrowed,
                                                                               AtomicInteger released) {
        var type = ServerConnectionCache.ServerConnectionCacheMetrics.class;
        return (ServerConnectionCache.ServerConnectionCacheMetrics) java.lang.reflect.Proxy.newProxyInstance(
        type.getClassLoader(), new Class<?>[] { type }, (proxy, method, args) -> {
            switch (method.getName()) {
            case "recordBorrow" -> borrowed.incrementAndGet();
            case "recordRelease" -> released.incrementAndGet();
            }
            return null;
        });
    }
}
