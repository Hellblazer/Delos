/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.View.Seed;
import com.hellblazer.delos.membership.RoundScheduler;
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
import org.slf4j.LoggerFactory;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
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

        // The bootstrap identifier by its definition: a HexBloom of two crowns (the Parameters default) seeded with the
        // context identifier, each crown wrapped and XORed together
        var origin = DigestAlgorithm.DEFAULT.getOrigin();
        var seed = first.getContext().getId().prefix(origin);
        var expected = origin.xor(seed.prefix(0)).xor(seed.prefix(1).prefix(1));

        assertEquals(expected, first.getCurrentViewId());
        assertEquals(first.getCurrentViewId(), views.get(1).getCurrentViewId(),
                     "every member of a context starts from the same identifier");
    }

    @Test
    public void registerRefusesANullKeyOrListener() {
        create(1);
        var view = views.getFirst();

        assertThrows(NullPointerException.class, () -> view.register(null, viewChange -> {
        }));
        assertThrows(NullPointerException.class, () -> view.register("key", null));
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
    public void nothingIsAnnouncedOnceTheViewIsStopped() throws Exception {
        create(1);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var calls = new AtomicInteger();
        view.register("after", viewChange -> calls.incrementAndGet());
        view.stop();
        var atStop = view.getCurrentViewId();

        // As a view change that was already finalizing when stop() ran does
        var deliveries = announce(view);

        join(deliveries);
        assertEquals(List.of(), deliveries);
        assertEquals(atStop, view.getCurrentViewId());
        assertEquals(0, calls.get());
    }

    @Test
    public void stopDuringBootstrapLeavesViewIdAndListenersAlone() throws Exception {
        var atStop = new ArrayList<Digest>();
        var late = new AtomicInteger();
        for (var i = 0; i < 50; i++) {
            create(1);
            var view = views.getLast();
            var stopped = new AtomicBoolean();
            view.register("test", viewChange -> {
                // One for the view announced before the stop may have been under way, and stop does not wait for it
                if (stopped.get() && !viewChange.diadem().equals(view.getCurrentViewId())) {
                    late.incrementAndGet();
                }
            });
            var joined = new CompletableFuture<Void>();
            view.start(joined, GOSSIP, Collections.emptyList());
            view.stop();
            stopped.set(true);
            atStop.add(view.getCurrentViewId());
            assertTrue(joined.isDone(), "whoever waits for the join is told, iteration " + i);
        }
        Thread.sleep(1_000); // the bootstraps that stop() overtook finish
        assertEquals(atStop, views.stream().map(View::getCurrentViewId).toList());
        assertEquals(0, late.get());
    }

    @Test
    public void startAfterStopIsRefused() throws Exception {
        create(1);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        view.stop();

        assertThrows(IllegalStateException.class, () -> view.start(() -> {
        }, GOSSIP, Collections.emptyList()));
        view.stop(); // stopping again is still a no-op
    }

    @Test
    public void stopBeforeStartLeavesTheViewStartable() throws Exception {
        create(1);
        var view = views.getFirst();
        view.stop();

        startAndAwaitFirstView(view);
    }

    @Test
    public void stopRacingAnInstallDoesNotTakeTheViewIdBack() throws Exception {
        create(2);
        var view = views.getFirst();
        var given = new CopyOnWriteArrayList<Digest>();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var readInside = new CompletableFuture<Digest>();
        view.register("busy", viewChange -> {
            given.add(viewChange.diadem());
            entered.countDown();
            await(release);
            readInside.complete(view.getCurrentViewId());
        });
        var bootstrap = view.getCurrentViewId();
        start(view);
        var installed = new AtomicReference<ViewManagement.InstallResult>();
        try {
            assertTrue(entered.await(60, TimeUnit.SECONDS));
            Thread installer;
            synchronized (view.announcements) {
                installer = installAndParkAtTheAnnouncement(view, views.get(1), installed);
                view.stop(); // runs to completion between the install and its announcement
            }
            assertTrue(installer.join(Duration.ofSeconds(60)), "install did not finish");
        } finally {
            release.countDown();
        }

        assertNotEquals(bootstrap, readInside.get(60, TimeUnit.SECONDS), "listener read the bootstrap id: " + given);
        assertNotEquals(bootstrap, view.getCurrentViewId(), "id after stop is the bootstrap id: " + given);
        var result = installed.get();
        assertNotEquals(bootstrap, result.currentView(), "pending joiners would be given the bootstrap view");
        assertEquals(result.currentView(), result.diadem().compactWrapped(),
                     "pending joiners would be given the bootstrap diadem");
    }

    @Test
    public void theAnnouncedViewIdIsTheOneInstalled() throws Exception {
        create(2);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var received = new LinkedBlockingQueue<ViewChange>();
        view.register("test", received::add);
        var installed = new AtomicReference<ViewManagement.InstallResult>();
        Thread installer;
        synchronized (view.announcements) {
            installer = installAndParkAtTheAnnouncement(view, views.get(1), installed);
            view.viewManagement.clear(); // what stop() does to the live identifier, on a View that stays started
        }
        assertTrue(installer.join(Duration.ofSeconds(60)), "install did not finish");

        var viewChange = received.poll(60, TimeUnit.SECONDS);
        assertNotNull(viewChange);
        assertNotEquals(view.currentView(), viewChange.diadem(), "announced the live identifier");
        assertEquals(viewChange.diadem(), view.getCurrentViewId());
        assertEquals(installed.get().currentView(), viewChange.diadem());
    }

    @Test
    public void stopDropsNotificationsStillQueued() throws Exception {
        create(1);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var calls = new AtomicInteger();
        view.register("late", viewChange -> {
            calls.incrementAndGet();
            entered.countDown();
            await(release);
        });
        var running = announce(view);
        try {
            assertTrue(entered.await(60, TimeUnit.SECONDS));
            var queued = announce(view);

            view.stop();
            release.countDown();
            join(running);
            join(queued);

            assertEquals(1, calls.get(), "only the notification already being delivered");
        } finally {
            release.countDown();
        }
    }

    @Test
    public void aListenerThatFallsBehindIsWarnedAboutOncePerCrossing() throws Exception {
        create(1);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var warnings = new CopyOnWriteArrayList<String>();
        var appender = new AppenderBase<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                // Only the slow listener's: the helper's no-op listener can fall behind too while 150 are queued at once
                if (event.getLevel() == Level.WARN && event.getFormattedMessage().contains("listener: slow is falling")) {
                    warnings.add(event.getFormattedMessage());
                }
            }
        };
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(View.class);
        appender.start();
        logger.addAppender(appender);
        var gate = new Semaphore(0);
        var received = new CopyOnWriteArrayList<Digest>();
        view.register("slow", viewChange -> {
            received.add(viewChange.diadem());
            gate.acquireUninterruptibly();
        });
        // Each announcement queues one notification for the slow listener, each with its own identifier
        var sent = new ArrayList<Digest>();
        var pending = new ArrayList<CompletableFuture<Void>>();
        Runnable send = () -> {
            var id = DigestAlgorithm.DEFAULT.digest("notification-" + sent.size());
            sent.add(id);
            pending.addAll(view.notifyListeners(id, List.of(), List.of()));
        };
        try {
            for (var i = 0; i < View.BACKLOG_WARNING; i++) {
                send.run();
            }
            assertEquals(List.of(), warnings, "at the threshold");
            send.run();
            assertEquals(1, warnings.size(), "past the threshold: " + warnings);
            for (var i = 0; i < 50; i++) {
                send.run();
            }
            assertEquals(1, warnings.size(), "once while it stays behind");

            gate.release(sent.size());
            join(pending);
            assertEquals(sent, List.copyOf(received), "nothing is dropped or coalesced");

            var drained = sent.size();
            for (var i = 0; i <= View.BACKLOG_WARNING; i++) {
                send.run();
            }
            assertEquals(2, warnings.size(), "once more for the second crossing");
            gate.release(sent.size() - drained);
            join(pending);
            assertEquals(sent, List.copyOf(received), "nothing is dropped or coalesced");
        } finally {
            gate.release(10_000);
            logger.detachAppender(appender);
        }
    }

    @Test
    public void viewIdIsPublishedBeforeTheNotificationIsQueued() throws Exception {
        create(1, UnaryOperator.identity(), Runnable::run, null); // delivery happens inside the queueing
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var seenInside = new CompletableFuture<Digest>();
        view.register("inline", viewChange -> seenInside.complete(view.getCurrentViewId()));
        var next = DigestAlgorithm.DEFAULT.digest("next");

        view.notifyListeners(next, List.of(), List.of());

        assertEquals(next, seenInside.getNow(null));
    }

    @Test
    public void theRecordedTimerIsTheOneScheduledWhenTwoThreadsSchedule() throws Exception {
        var created = new CopyOnWriteArrayList<RoundScheduler.Timer>();
        var paused = new AtomicReference<Thread>();
        var scheduled = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var roundTimers = new RoundScheduler("test", 1) {
            @Override
            public Timer schedule(String label, Runnable action, long delayRounds) {
                var timer = super.schedule(label, action, delayRounds);
                if (delayRounds == 1_000_000) {
                    created.add(timer);
                    if (Thread.currentThread() == paused.get()) {
                        scheduled.countDown();
                        await(release);
                    }
                }
                return timer;
            }
        };
        create(1, UnaryOperator.identity(), null, roundTimers);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var first = Thread.ofPlatform().unstarted(() -> view.scheduleViewChange(1_000_000));
        var second = Thread.ofPlatform().unstarted(() -> view.scheduleViewChange(1_000_000));
        paused.set(first);
        try {
            first.start();
            assertTrue(scheduled.await(60, TimeUnit.SECONDS));
            second.start();
            // Until the second has either recorded its timer or is held out by the first
            awaitFinishedOrBlockedIn(second, "compute");
        } finally {
            release.countDown();
        }
        assertTrue(first.join(Duration.ofSeconds(60)));
        assertTrue(second.join(Duration.ofSeconds(60)));

        assertEquals(2, created.size());
        assertSame(created.getLast(), view.timers.get("Scheduled View Change"));
    }

    @Test
    public void aDeliveryThatCannotBeStartedDoesNotStopTheQueue() throws Exception {
        var refuse = new AtomicBoolean();
        create(1, UnaryOperator.identity(), task -> {
            if (refuse.get()) {
                throw new RejectedExecutionException("no thread");
            }
            task.run();
        }, null);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var received = new CopyOnWriteArrayList<Digest>();
        view.register("test", viewChange -> received.add(viewChange.diadem()));
        var lost = DigestAlgorithm.DEFAULT.digest("lost");
        var next = DigestAlgorithm.DEFAULT.digest("next");

        refuse.set(true);
        join(view.notifyListeners(lost, List.of(), List.of()));
        refuse.set(false);
        join(view.notifyListeners(next, List.of(), List.of()));

        assertEquals(List.of(next), List.copyOf(received));
    }

    @Test
    public void installCompletesWhenTheNotificationCannotBeBuilt() throws Exception {
        var failing = new AtomicBoolean();
        create(2, context -> failingSnapshots(context, failing), null, null);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var received = new LinkedBlockingQueue<ViewChange>();
        view.register("test", received::add);

        failing.set(true);
        ViewManagement.InstallResult installed;
        try {
            installed = install(view, views.get(1));
        } finally {
            failing.set(false);
        }

        assertEquals(installed.currentView(), view.getCurrentViewId(), "the view is installed and announced");
        join(announce(view));
        assertNotNull(received.poll(60, TimeUnit.SECONDS), "later view changes are still delivered");
    }

    @Test
    public void viewIdIsAheadOfAListenerThatHasNotRunForItYet() throws Exception {
        create(2);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var given = new CopyOnWriteArrayList<Digest>();
        var done = new CountDownLatch(2);
        view.register("busy", viewChange -> {
            given.add(viewChange.diadem());
            entered.countDown();
            await(release);
            done.countDown();
        });
        var before = view.getCurrentViewId();
        announce(view);
        try {
            assertTrue(entered.await(60, TimeUnit.SECONDS));

            var installed = install(view, views.get(1));

            assertNotEquals(before, installed.currentView());
            assertEquals(installed.currentView(), view.getCurrentViewId());
            assertEquals(List.of(before), List.copyOf(given), "the listener has not run for the new view");
            release.countDown();
            assertTrue(done.await(60, TimeUnit.SECONDS));
            assertEquals(List.of(before, installed.currentView()), List.copyOf(given));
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
        join(announce(view));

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
        var calls = new AtomicInteger();
        java.util.function.Consumer<ViewChange> late = viewChange -> {
            calls.incrementAndGet();
            entered.countDown();
            await(release);
        };
        view.register("late", late);
        var running = announce(view);
        try {
            assertTrue(entered.await(60, TimeUnit.SECONDS));
            var queued = announce(view);

            view.deregister(late);
            release.countDown();
            join(running);
            join(queued);

            assertEquals(1, calls.get(), "only the notification already being delivered");
        } finally {
            release.countDown();
        }
    }

    @Test
    public void everyListenerSeesViewChangesInInstallOrder() throws Exception {
        create(1);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var installs = 2_000;
        var digests = IntStream.range(0, installs)
                               .mapToObj(i -> DigestAlgorithm.DEFAULT.digest("install-" + i))
                               .toList();
        var done = new CountDownLatch(3 * installs);
        var seen = new ArrayList<List<Integer>>();
        for (var key : List.of("a", "b", "c")) {
            var order = new CopyOnWriteArrayList<Integer>();
            seen.add(order);
            view.register(key, viewChange -> {
                order.add(digests.indexOf(viewChange.leaving().iterator().next()));
                done.countDown();
            });
        }

        digests.forEach(digest -> announce(view, List.of(digest)));

        assertTrue(done.await(60, TimeUnit.SECONDS), "undelivered: " + done.getCount());
        for (var order : seen) {
            var outOfOrder = IntStream.range(0, installs).filter(i -> order.get(i) != i).count();
            assertEquals(0, outOfOrder, "notifications delivered out of install order");
        }
    }

    @Test
    public void slowListenerDoesNotDelayAnother() throws Exception {
        create(1);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var release = new CountDownLatch(1);
        var fast = new CountDownLatch(10);
        view.register("slow", viewChange -> await(release));
        view.register("fast", viewChange -> fast.countDown());
        try {
            for (var i = 0; i < 10; i++) {
                announce(view);
            }
            assertTrue(fast.await(60, TimeUnit.SECONDS), "held back by the slow listener: " + fast.getCount());
        } finally {
            release.countDown();
        }
    }

    @Test
    public void listenerThatThrowsStillReceivesLaterViewChanges() throws Exception {
        create(1);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var thrower = new CountDownLatch(5);
        var steady = new CountDownLatch(5);
        view.register("thrower", viewChange -> {
            thrower.countDown();
            throw new IllegalStateException("listener failure");
        });
        view.register("steady", viewChange -> steady.countDown());

        for (var i = 0; i < 5; i++) {
            announce(view);
        }

        assertTrue(thrower.await(60, TimeUnit.SECONDS), "not delivered: " + thrower.getCount());
        assertTrue(steady.await(60, TimeUnit.SECONDS), "not delivered: " + steady.getCount());
    }

    @Test
    public void registeringTheSameListenerAgainKeepsItsQueue() throws Exception {
        create(1);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var delivered = new CountDownLatch(2);
        java.util.function.Consumer<ViewChange> listener = viewChange -> {
            entered.countDown();
            await(release);
            delivered.countDown();
        };
        view.register("same", listener);
        try {
            announce(view);
            assertTrue(entered.await(60, TimeUnit.SECONDS));
            announce(view);

            view.register("same", listener);
            release.countDown();

            assertTrue(delivered.await(60, TimeUnit.SECONDS), "not delivered: " + delivered.getCount());
        } finally {
            release.countDown();
        }
    }

    @Test
    public void eachViewChangeCarriesItsOwnInstallInInstallOrder() throws Exception {
        create(3);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var received = new LinkedBlockingQueue<ViewChange>();
        view.register("test", received::add);

        var second = install(view, views.get(1));
        var third = install(view, views.get(2));
        // The later install completes first
        view.viewManagement.completeInstall(third);
        view.viewManagement.completeInstall(second);

        var first = received.poll(60, TimeUnit.SECONDS);
        var next = received.poll(60, TimeUnit.SECONDS);
        assertNotNull(first);
        assertNotNull(next);
        assertNotEquals(second.currentView(), third.currentView());

        assertEquals(second.currentView(), first.diadem());
        assertEquals(List.of(views.get(1).getNodeId()), List.copyOf(first.joining()));
        assertEquals(2, first.context().allMembers().count());

        assertEquals(third.currentView(), next.diadem());
        assertEquals(List.of(views.get(2).getNodeId()), List.copyOf(next.joining()));
        assertEquals(3, next.context().allMembers().count());

        assertEquals(third.currentView(), view.getCurrentViewId());
    }

    @Test
    public void timersMayBeScheduledWhileStopCancelsThem() throws Exception {
        create(1);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var running = new AtomicBoolean(true);
        var churning = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        var churn = Thread.ofPlatform().start(() -> {
            try {
                while (running.get()) {
                    // Zero rounds: recorded by the View, never queued for firing
                    view.scheduleViewChange(0);
                    view.scheduleFinalizeViewChange(0);
                    view.removeTimer("Scheduled View Change");
                    view.removeTimer("Finalize View Change");
                    churning.countDown();
                }
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        try {
            assertTrue(churning.await(10, TimeUnit.SECONDS));
            for (var i = 0; i < 20_000; i++) {
                view.started.set(true); // so that the whole of stop() runs again over timers still being scheduled
                assertDoesNotThrow(view::stop);
            }
        } finally {
            running.set(false);
            churn.join(Duration.ofSeconds(10));
        }
        assertNull(failure.get());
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
        var notifications = new ArrayList<CompletableFuture<Void>>();
        // notifyListeners never throws: a failure to walk the registrations shows only as its ERROR
        var errors = new CopyOnWriteArrayList<String>();
        var appender = new AppenderBase<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (event.getLevel() == Level.ERROR) {
                    errors.add(event.getFormattedMessage() + " " + event.getThrowableProxy().getClassName());
                }
            }
        };
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(View.class);
        appender.start();
        logger.addAppender(appender);
        try {
            assertTrue(churning.await(10, TimeUnit.SECONDS));
            for (var i = 0; i < 100; i++) {
                notifications.addAll(announce(view));
            }
        } finally {
            running.set(false);
            churn.join(Duration.ofSeconds(10));
            logger.detachAppender(appender);
        }
        assertEquals(List.of(), errors);
        join(notifications);
    }

    @Test
    public void startCannotReviveAViewThatIsStopping() throws Exception {
        create(1);
        var view = views.getFirst();
        startAndAwaitFirstView(view);
        var stopper = Thread.ofPlatform().unstarted(view::stop);
        // Holding the monitor keeps stop() part way through; this thread may still enter start()
        synchronized (view.announcements) {
            stopper.start();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (stopper.getState() != Thread.State.BLOCKED) {
                assertTrue(System.nanoTime() < deadline, "stop() did not reach the monitor: " + stopper.getState());
                Thread.onSpinWait();
            }
            view.start(new CompletableFuture<>(), Duration.ofMillis(5), List.of());
        }
        assertTrue(stopper.join(Duration.ofSeconds(10)), "stop() did not finish");
        assertFalse(view.started.get(), "start() revived a View that was stopping");
    }

    /**
     * Install a view that the joiner is added to, without completing the installation
     */
    private ViewManagement.InstallResult install(View view, View joiner) {
        joiner.getNode().reset();
        var note = joiner.getNode().getNote();
        var installed = new AtomicReference<ViewManagement.InstallResult>();
        view.viewChange(() -> {
            view.viewManagement.addJoin(note);
            installed.set(view.viewManagement.installCore(
            new ViewManagement.Ballot(view.currentView(), List.of(), List.of(joiner.getNodeId()),
                                      DigestAlgorithm.DEFAULT)));
        });
        assertNotNull(installed.get(), "view was not installed");
        return installed.get();
    }

    private static List<CompletableFuture<Void>> announce(View view) {
        return announce(view, List.of());
    }

    private static List<CompletableFuture<Void>> announce(View view, List<Digest> leaving) {
        return view.notifyListeners(view.currentView(), List.of(), leaving);
    }

    /**
     * Install on another thread while the caller holds the announcement monitor, returning once the installer is waiting
     * for that monitor: the view is installed and not yet announced
     */
    private Thread installAndParkAtTheAnnouncement(View view, View joiner,
                                                   AtomicReference<ViewManagement.InstallResult> installed) {
        var installer = Thread.ofPlatform().start(() -> installed.set(install(view, joiner)));
        awaitFinishedOrBlockedIn(installer, "notifyListeners");
        assertEquals(Thread.State.BLOCKED, installer.getState(), "installer parked at the announcement");
        return installer;
    }

    private static void awaitFinishedOrBlockedIn(Thread thread, String method) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (thread.getState() != Thread.State.TERMINATED && !(thread.getState() == Thread.State.BLOCKED
        && Arrays.stream(thread.getStackTrace()).anyMatch(frame -> frame.getMethodName().startsWith(method)))) {
            assertTrue(System.nanoTime() < deadline, "neither finished nor blocked in " + method);
            Thread.onSpinWait();
        }
    }

    /**
     * The context, whose membership snapshot throws while failing is set
     */
    @SuppressWarnings("unchecked")
    private static DynamicContext<Participant> failingSnapshots(DynamicContext<Participant> context,
                                                                AtomicBoolean failing) {
        return (DynamicContext<Participant>) Proxy.newProxyInstance(DynamicContext.class.getClassLoader(),
                                                                    new Class<?>[] { DynamicContext.class },
                                                                    (_, method, args) -> {
                                                                        if (failing.get() && method.getName()
                                                                                                   .equals("asStatic")) {
                                                                            throw new IllegalStateException(
                                                                            "snapshot failed");
                                                                        }
                                                                        try {
                                                                            return method.invoke(context, args);
                                                                        } catch (InvocationTargetException e) {
                                                                            throw e.getCause();
                                                                        }
                                                                    });
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void join(List<CompletableFuture<Void>> deliveries) throws Exception {
        CompletableFuture.allOf(deliveries.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
    }

    private void create(int count) {
        create(count, UnaryOperator.identity(), null, null);
    }

    /**
     * @param wrap        applied to each view's context
     * @param delivery    the executor listeners are delivered on, or null for the View's own
     * @param roundTimers the scheduler of the round timers, or null for the View's own
     */
    private void create(int count, UnaryOperator<DynamicContext<Participant>> wrap, Executor delivery,
                        RoundScheduler roundTimers) {
        var parameters = Parameters.newBuilder().setMaxPending(20).setMaximumTxfr(5).build();
        var ctxBuilder = DynamicContext.<Participant>newBuilder()
                                       .setBias(3)
                                       .setpByz(0.1)
                                       .setCardinality(CARDINALITY);
        var prefix = UUID.randomUUID().toString();
        var gatewayPrefix = UUID.randomUUID().toString();
        for (var identity : identities.subList(0, count)) {
            var node = new ControlledIdentifierMember(identity);
            DynamicContext<Participant> context = wrap.apply(ctxBuilder.build());
            var comms = new LocalServer(prefix, node).router(ServerConnectionCache.newBuilder().setTarget(200));
            var gateway = new LocalServer(gatewayPrefix, node).router(ServerConnectionCache.newBuilder().setTarget(200));
            comms.start();
            gateway.start();
            routers.add(comms);
            routers.add(gateway);
            if (delivery == null && roundTimers == null) {
                views.add(new View(context, node, "0", EventValidation.NONE, Verifiers.from(kerl), comms, parameters,
                                   gateway, DigestAlgorithm.DEFAULT, null));
            } else {
                views.add(new View(context, node, "0", EventValidation.NONE, Verifiers.from(kerl), comms, parameters,
                                   gateway, DigestAlgorithm.DEFAULT, null, VoteStore.NONE,
                                   delivery != null ? delivery : task -> Thread.ofVirtual().start(task),
                                   roundTimers != null ? roundTimers
                                                       : new RoundScheduler("test", context.timeToLive())));
            }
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
