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
import com.hellblazer.delos.archipelago.RouterImpl;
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
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * More members join at once than the observers have places for
 *
 * @author hal.hildebrand
 */
public class FewPlacesTest {
    private static final Duration GOSSIP  = Duration.ofMillis(20);
    private static final int      JOINERS = 36;
    private static final int      KERNEL  = 4;
    private static final int      PLACES  = 8;

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final List<Router>    routers  = new ArrayList<>();
    private final List<View>      views    = new ArrayList<>();
    private final AtomicInteger   joined   = new AtomicInteger();

    @AfterEach
    public void after() {
        views.forEach(View::stop);
        routers.forEach(r -> r.close(Duration.ofSeconds(1)));
        executor.shutdown();
    }

    /** Each is let in by the one observer that has a place for it, and then asks the others too */
    @Test
    public void allGetIn() throws Exception {
        allGetIn(-1);
    }

    /** The answers of the others are enough, and they do not wait for that one */
    @Test
    public void allGetInAlthoughOneNeverAnswers() throws Exception {
        allGetIn(1);
    }

    private void allGetIn(int silent) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        var parameters = Parameters.newBuilder()
                                   .setMaxPending(PLACES)
                                   .setSeedingTimout(Duration.ofSeconds(15)) // for a call that is not answered
                                   .build();
        var prefix = UUID.randomUUID().toString();
        var seeds = new ArrayList<Seed>();
        for (int i = 0; i < KERNEL + JOINERS; i++) {
            var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
            var context = (DynamicContext<Participant>) DynamicContext.<Participant>newBuilder()
                                        .setBias(3)
                                        .setpByz(0.02)
                                        .setCardinality(KERNEL + JOINERS)
                                        .build();
            views.add(new View(context, member, "0", EventValidation.NONE, Verifiers.from(kerl), router(prefix, member, false),
                               parameters, router("gateway" + prefix, member, i == silent), DigestAlgorithm.DEFAULT, null));
            if (i < KERNEL) {
                seeds.add(new Seed(member.getIdentifier().getIdentifier(), "0"));
            }
        }
        views.getFirst().start(joined::incrementAndGet, GOSSIP, List.of());
        assertTrue(Utils.waitForCondition(30_000, 20, () -> joined.get() == 1));
        views.subList(1, KERNEL).forEach(v -> v.start(joined::incrementAndGet, GOSSIP, List.of(seeds.getFirst())));
        assertTrue(Utils.waitForCondition(60_000, 20, () -> joined.get() == KERNEL
        && views.subList(0, KERNEL).stream().allMatch(v -> v.getContext().activeCount() == KERNEL)));

        views.subList(KERNEL, views.size()).forEach(v -> v.start(joined::incrementAndGet, GOSSIP, seeds));

        Utils.waitForCondition(120_000, 100, () -> joined.get() == views.size()
        && views.stream().map(View::currentView).distinct().count() == 1);
        assertEquals(views.size(), joined.get());
        assertEquals(1, views.stream().map(View::currentView).distinct().count());
    }

    private Router router(String prefix, ControlledIdentifierMember member, boolean silent) {
        var keepsWaiting = new ServerInterceptor() {
            @Override
            public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                               ServerCallHandler<Q, R> next) {
                return silent && joined.get() >= KERNEL && call.getMethodDescriptor().getBareMethodName().equals("join")
                       ? new ServerCall.Listener<>() {
                } : next.startCall(call, headers);
            }
        };
        var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(200),
                                                            RouterImpl::defaultServerLimit, null, List.of(keepsWaiting), null,
                                                            executor);
        router.start();
        routers.add(router);
        return router;
    }
}
