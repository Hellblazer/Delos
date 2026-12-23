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
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.View.Seed;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * View change listener registration, and the current view identifier that listeners and callers see.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
public class ViewListenerTest {

    private static final int                                                  CARDINALITY = 12;
    private static final Duration                                             GOSSIP      = Duration.ofMillis(5);
    private static       List<ControlledIdentifier<SelfAddressingIdentifier>> identities;
    private static       KERL.AppendKERL                                      kerl;

    private final List<Router> routers = new ArrayList<>();
    private final List<View>   views   = new ArrayList<>();

    @BeforeAll
    public static void beforeClass() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        identities = IntStream.range(0, CARDINALITY)
                              .<ControlledIdentifier<SelfAddressingIdentifier>>mapToObj(i -> stereotomy.newIdentifier())
                              .toList();
    }

    @AfterEach
    public void after() {
        views.forEach(View::stop);
        views.clear();
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
        routers.clear();
    }

    @Test
    public void viewIdBeforeTheFirstViewIsTheBootstrapIdentifier() {
        create(2);
        var first = views.get(0);

        assertNotNull(first.getCurrentViewId());
        assertEquals(first.currentView(), first.getCurrentViewId());
        assertEquals(first.getCurrentViewId(), views.get(1).getCurrentViewId(),
                     "every member of a context starts from the same identifier");
    }

    @Test
    public void listenerRegisteredBeforeStartReceivesTheFirstView() throws Exception {
        create(1);
        var view = views.getFirst();
        var bootstrap = view.getCurrentViewId();
        var received = new CompletableFuture<ViewChange>();
        var seenByListener = new CompletableFuture<Digest>();
        view.register("test", viewChange -> {
            seenByListener.complete(view.getCurrentViewId());
            received.complete(viewChange);
        });

        start(view);
        var viewChange = received.get(60, TimeUnit.SECONDS);

        assertNotEquals(bootstrap, viewChange.diadem());
        assertEquals(viewChange.diadem(), seenByListener.get(), "identifier read from inside the callback");
        assertEquals(viewChange.diadem(), view.getCurrentViewId());
        assertEquals(List.of(view.getNodeId()), List.copyOf(viewChange.joining()));
    }

    @Test
    public void viewIdIsTheLastOneAnnouncedEvenAfterStop() throws Exception {
        create(1);
        var view = views.getFirst();
        var received = new CompletableFuture<ViewChange>();
        view.register("test", received::complete);
        start(view);
        var announced = received.get(60, TimeUnit.SECONDS).diadem();

        view.stop();

        assertEquals(announced, view.getCurrentViewId(), "no listener has been given anything newer");
    }

    @Test
    public void newViewIdIsVisibleBeforeEveryListenerHasRun() throws Exception {
        create(1);
        var view = views.getFirst();
        var bootstrap = view.getCurrentViewId();
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var delivered = new ConcurrentLinkedQueue<Digest>();
        for (var key : List.of("first", "second")) {
            view.register(key, viewChange -> {
                calls.incrementAndGet();
                delivered.add(viewChange.diadem());
                entered.countDown();
                await(release);
            });
        }
        try {
            start(view);
            assertTrue(entered.await(60, TimeUnit.SECONDS));

            // Listeners are serialized, so while one of them blocks the other has not run
            assertEquals(1, calls.get());
            assertNotEquals(bootstrap, view.getCurrentViewId());
            assertEquals(delivered.peek(), view.getCurrentViewId());
        } finally {
            release.countDown();
        }
    }

    @Test
    public void viewIdMatchesWhatListenersWereGivenAcrossViewChanges() throws Exception {
        create(CARDINALITY);
        var history = new ArrayList<List<Digest>>();
        for (var view : views) {
            var given = new CopyOnWriteArrayList<Digest>();
            history.add(given);
            view.register("test", viewChange -> given.add(viewChange.diadem()));
        }
        var kernel = views.getFirst();
        start(kernel);
        var seeds = List.of(new Seed((SelfAddressingIdentifier) identities.getFirst().getIdentifier(), "0"));
        var joined = new CountDownLatch(views.size() - 1);
        views.subList(1, views.size()).forEach(v -> v.start(joined::countDown, GOSSIP, seeds));
        assertTrue(joined.await(60, TimeUnit.SECONDS), "views did not join, remaining: " + joined.getCount());

        var converged = Utils.waitForCondition(60_000, 100, () -> {
            var expected = kernel.getCurrentViewId();
            return IntStream.range(0, views.size()).allMatch(i -> {
                var view = views.get(i);
                var given = history.get(i);
                return view.getContext().activeCount() == CARDINALITY && !given.isEmpty() && expected.equals(
                view.getCurrentViewId()) && expected.equals(given.getLast());
            });
        });

        assertTrue(converged, "views did not converge: " + views.stream().map(View::getCurrentViewId).toList()
        + " given: " + history);
        assertTrue(new HashSet<>(history.getFirst()).size() >= 2,
                   "expected more than one view change: " + history.getFirst());
    }

    @Test
    public void deregisteredListenerIsNotCalled() throws Exception {
        create(1);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var removedCalls = new AtomicInteger();
        var keptCalls = new AtomicInteger();
        java.util.function.Consumer<ViewChange> removed = viewChange -> removedCalls.incrementAndGet();
        view.register("removed", removed);
        view.register("kept", viewChange -> keptCalls.incrementAndGet());

        view.deregister(removed);
        join(view.notifyListeners(List.of(), List.of()));

        assertEquals(0, removedCalls.get());
        assertEquals(1, keptCalls.get());
    }

    @Test
    public void notificationStillQueuedIsDroppedOnceTheListenerIsDeregistered() throws Exception {
        create(1);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        view.register("gate", viewChange -> {
            entered.countDown();
            await(release);
        });
        var held = view.notifyListeners(List.of(), List.of());
        try {
            assertTrue(entered.await(60, TimeUnit.SECONDS));
            var calls = new AtomicInteger();
            java.util.function.Consumer<ViewChange> late = viewChange -> calls.incrementAndGet();
            view.register("late", late);
            var queued = view.notifyListeners(List.of(), List.of());

            view.deregister(late);
            release.countDown();
            join(held);
            join(queued);

            assertEquals(0, calls.get());
        } finally {
            release.countDown();
        }
    }

    @Test
    public void registrationMayRaceNotification() throws Exception {
        create(1);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        for (var i = 0; i < 200; i++) {
            view.register("listener-" + i, viewChange -> {
            });
        }
        var running = new AtomicBoolean(true);
        var churning = new CountDownLatch(1);
        var churn = Thread.ofPlatform().start(() -> {
            java.util.function.Consumer<ViewChange> transientListener = viewChange -> {
            };
            for (var i = 0; running.get(); i++) {
                view.register("churn-" + (i % 64), transientListener);
                if (i % 64 == 63) {
                    view.deregister(transientListener);
                }
                churning.countDown();
            }
        });
        var notifications = new ArrayList<Thread>();
        try {
            assertTrue(churning.await(10, TimeUnit.SECONDS));
            for (var i = 0; i < 100; i++) {
                notifications.addAll(assertDoesNotThrow(() -> view.notifyListeners(List.of(), List.of())));
            }
        } finally {
            running.set(false);
            churn.join(Duration.ofSeconds(10));
        }
        join(notifications);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void join(List<Thread> threads) throws InterruptedException {
        for (var thread : threads) {
            assertTrue(thread.join(Duration.ofSeconds(60)), "notification did not complete");
        }
    }

    private void create(int count) {
        var parameters = Parameters.newBuilder().setMaxPending(20).setMaximumTxfr(5).build();
        var ctxBuilder = DynamicContext.<Participant>newBuilder()
                                       .setBias(2)
                                       .setpByz(0.1)
                                       .setCardinality(CARDINALITY);
        var prefix = UUID.randomUUID().toString();
        var gatewayPrefix = UUID.randomUUID().toString();
        for (var identity : identities.subList(0, count)) {
            var node = new ControlledIdentifierMember(identity);
            DynamicContext<Participant> context = ctxBuilder.build();
            var comms = new LocalServer(prefix, node).router(ServerConnectionCache.newBuilder().setTarget(200));
            var gateway = new LocalServer(gatewayPrefix, node).router(ServerConnectionCache.newBuilder().setTarget(200));
            comms.start();
            gateway.start();
            routers.add(comms);
            routers.add(gateway);
            views.add(new View(context, node, "0", EventValidation.NONE, Verifiers.from(kerl), comms, parameters,
                               gateway, DigestAlgorithm.DEFAULT, null));
        }
    }

    /**
     * Start a view with no seeds, which bootstraps it, and wait until it has joined
     */
    private void start(View view) throws InterruptedException {
        var joined = new CountDownLatch(1);
        view.start(joined::countDown, GOSSIP, Collections.emptyList());
        assertTrue(joined.await(60, TimeUnit.SECONDS), "view did not bootstrap");
    }

    private void startAndAwaitFirstView(View view) throws Exception {
        var first = new CompletableFuture<ViewChange>();
        java.util.function.Consumer<ViewChange> listener = first::complete;
        view.register("first-view", listener);
        start(view);
        first.get(60, TimeUnit.SECONDS);
        // Re-register as a no-op, so later notifications run only the listeners of the test
        view.register("first-view", viewChange -> {
        });
    }
}
