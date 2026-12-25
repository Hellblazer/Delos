/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies.comm;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.View;
import com.hellblazer.delos.fireflies.comm.entrance.Entrance;
import com.hellblazer.delos.fireflies.comm.entrance.EntranceClient;
import com.hellblazer.delos.fireflies.comm.entrance.EntranceServer;
import com.hellblazer.delos.fireflies.comm.gossip.FfClient;
import com.hellblazer.delos.fireflies.comm.gossip.FfServer;
import com.hellblazer.delos.fireflies.comm.gossip.Fireflies;
import com.hellblazer.delos.fireflies.proto.*;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.Mockito;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The calls of the Fireflies clients end when the member called does not answer
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class FirefliesClientsTest {
    private static final Digest CONTEXT = DigestAlgorithm.DEFAULT.getOrigin();

    private final List<Router>    routers = new ArrayList<>();
    private final CountDownLatch  release = new CountDownLatch(1);
    private       SigningMember   caller;
    private       SigningMember   called;
    private       ExecutorService executor;

    @BeforeEach
    public void before() throws Exception {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        caller = new ControlledIdentifierMember(stereotomy.newIdentifier());
        called = new ControlledIdentifierMember(stereotomy.newIdentifier());
    }

    @AfterEach
    public void after() {
        release.countDown();
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
        executor.shutdownNow();
    }

    @Test
    public void callsToAMemberThatNeverAnswersEnd() throws Exception {
        var service = service(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        var timeout = Duration.ofMillis(250);
        try (var gossip = gossip(service, timeout); var entrance = entrance(service, timeout)) {
            for (Callable<?> call : calls(gossip, entrance)) {
                var failure = assertThrows(StatusRuntimeException.class, call::call);
                assertEquals(Status.Code.DEADLINE_EXCEEDED, failure.getStatus().getCode());
            }
        }
    }

    @Test
    public void everyCallHasADeadlineByDefault() throws Exception {
        var remaining = new CopyOnWriteArrayList<Long>();
        var service = service(() -> {
            var deadline = Context.current().getDeadline();
            remaining.add(deadline == null ? Long.MAX_VALUE : deadline.timeRemaining(TimeUnit.MILLISECONDS));
        });
        try (var gossip = gossip(service, null); var entrance = entrance(service, null)) {
            var calls = calls(gossip, entrance);
            for (Callable<?> call : calls) {
                call.call();
            }
            gossip.enjoin(Join.getDefaultInstance()); // does not wait for the answer
            assertTrue(Utils.waitForCondition(10_000, () -> remaining.size() == calls.size() + 1));
        }
        assertTrue(remaining.stream().allMatch(ms -> ms <= EntranceClient.DEFAULT_SEED_TIMEOUT.toMillis()),
                   () -> "Remaining: " + remaining);
    }

    private List<Callable<?>> calls(Fireflies gossip, Entrance entrance) {
        return List.of(() -> gossip.gossip(SayWhat.getDefaultInstance()), () -> {
            gossip.update(State.getDefaultInstance());
            return null;
        }, () -> {
            try {
                return gossip.ping(Ping.getDefaultInstance(), Duration.ofSeconds(1)).get();
            } catch (ExecutionException e) {
                throw (Exception) e.getCause();
            }
        }, () -> entrance.seed(Registration.getDefaultInstance()));
    }

    /** Runs the action, then answers */
    private static View.Service service(Runnable action) {
        return Mockito.mock(View.Service.class, invocation -> {
            var type = invocation.getMethod().getReturnType();
            switch (invocation.getMethod().getName()) {
            case "rumors", "update", "ping", "enjoin", "seed" -> action.run();
            default -> {
                return Mockito.RETURNS_DEFAULTS.answer(invocation);
            }
            }
            return type == Gossip.class ? Gossip.getDefaultInstance()
                                        : type == Redirect.class ? Redirect.getDefaultInstance() : null;
        });
    }

    /** @param timeout of the client, or null for a client made without one */
    private Fireflies gossip(View.Service service, Duration timeout) {
        var prefix = UUID.randomUUID().toString();
        RouterImpl.CommonCommunications<Fireflies, View.Service> comm = null;
        for (var member : List.of(called, caller)) {
            var router = router(prefix, member);
            comm = router.create(member, CONTEXT, service, "gossip",
                                 r -> new FfServer(router.getClientIdentityProvider(), r, null),
                                 timeout == null ? FfClient.getCreate(null) : FfClient.getCreate(null, timeout),
                                 Mockito.mock(Fireflies.class));
        }
        return comm.connect(called);
    }

    /** @param timeout of the client, or null for a client made without one */
    private Entrance entrance(View.Service service, Duration timeout) {
        var prefix = UUID.randomUUID().toString();
        RouterImpl.CommonCommunications<Entrance, View.Service> comm = null;
        for (var member : List.of(called, caller)) {
            var router = router(prefix, member);
            comm = router.create(member, CONTEXT, service, "entrance",
                                 r -> new EntranceServer(router.getClientIdentityProvider(), r, null),
                                 timeout == null ? EntranceClient.getCreate(null)
                                                 : EntranceClient.getCreate(null, timeout),
                                 Mockito.mock(Entrance.class));
        }
        return comm.connect(called);
    }

    private Router router(String prefix, SigningMember member) {
        var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(2), executor);
        routers.add(router);
        router.start();
        return router;
    }
}
