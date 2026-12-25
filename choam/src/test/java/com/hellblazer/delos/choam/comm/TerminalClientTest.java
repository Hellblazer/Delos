/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.comm;

import com.google.protobuf.Empty;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The calls of a terminal client end when the member called does not answer
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class TerminalClientTest {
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
        var service = new Answers(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try (var link = connect(service, Duration.ofMillis(250))) {
            for (Callable<?> call : calls(link)) {
                var failure = assertThrows(StatusRuntimeException.class, call::call);
                assertEquals(Status.Code.DEADLINE_EXCEEDED, failure.getStatus().getCode());
            }
        }
    }

    @Test
    public void everyCallHasADeadlineByDefault() throws Exception {
        var remaining = new CopyOnWriteArrayList<Long>();
        var service = new Answers(() -> {
            var deadline = Context.current().getDeadline();
            remaining.add(deadline == null ? Long.MAX_VALUE : deadline.timeRemaining(TimeUnit.MILLISECONDS));
        });
        try (var link = connect(service, null)) {
            var calls = calls(link);
            for (Callable<?> call : calls) {
                call.call();
            }
            assertEquals(calls.size(), remaining.size());
        }
        assertTrue(remaining.stream().allMatch(ms -> ms <= TerminalClient.DEFAULT_TIMEOUT.toMillis()),
                   () -> "Remaining: " + remaining);
    }

    private List<Callable<?>> calls(Terminal link) {
        return List.of(() -> link.fetch(CheckpointReplication.getDefaultInstance()),
                       () -> link.fetchBlocks(BlockReplication.getDefaultInstance()),
                       () -> link.fetchViewChain(BlockReplication.getDefaultInstance()),
                       () -> link.sync(Synchronize.getDefaultInstance()), () -> {
            try {
                return link.join(SignedViewMember.getDefaultInstance()).get();
            } catch (ExecutionException e) {
                throw (Exception) e.getCause();
            }
        });
    }

    /** @param timeout of the client, or null for a client made without one */
    private Terminal connect(Concierge service, Duration timeout) {
        var prefix = UUID.randomUUID().toString();
        router(prefix, called, service, timeout);
        return router(prefix, caller, service, timeout).connect(called);
    }

    private RouterImpl.CommonCommunications<Terminal, Concierge> router(String prefix, SigningMember member,
                                                                    Concierge service, Duration timeout) {
        var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(2), executor);
        routers.add(router);
        var client = timeout == null ? TerminalClient.getCreate(null) : TerminalClient.getCreate(null, timeout);
        var comm = router.create(member, CONTEXT, service, "terminal",
                                 r -> new TerminalServer(router.getClientIdentityProvider(), null, r), client,
                                 Terminal.getLocalLoopback(member, service));
        router.start();
        return comm;
    }

    /** Runs the action, then answers */
    private record Answers(Runnable action) implements Concierge {
        @Override
        public CheckpointSegments fetch(CheckpointReplication request, Digest from) {
            return answer(CheckpointSegments::getDefaultInstance);
        }

        @Override
        public Blocks fetchBlocks(BlockReplication request, Digest from) {
            return answer(Blocks::getDefaultInstance);
        }

        @Override
        public Blocks fetchViewChain(BlockReplication request, Digest from) {
            return answer(Blocks::getDefaultInstance);
        }

        @Override
        public FoundingAnswer found(FoundingQuery query, Digest from) {
            return answer(FoundingAnswer::getDefaultInstance);
        }

        @Override
        public Empty join(SignedViewMember nextView, Digest from) {
            return answer(Empty::getDefaultInstance);
        }

        @Override
        public Initial sync(Synchronize request, Digest from) {
            return answer(Initial::getDefaultInstance);
        }

        private <T> T answer(Supplier<T> answer) {
            action.run();
            return answer.get();
        }
    }
}
