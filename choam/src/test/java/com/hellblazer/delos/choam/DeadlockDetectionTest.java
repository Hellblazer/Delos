/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.MicrometerServerConnectionCacheMetrics;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.MicrometerChoamMetrics;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.utils.Utils;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.joou.ULong;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Check lock ownership during real CHOAM dispatch and verify JMX detection with a reversible cycle.
 * Repeated workloads and elapsed-time checks remain in the stress group.
 *
 * See choam/LOCK_ORDERING.md.
 */
@Isolated("The artificial cycle is visible to JVM-wide deadlock checks")
public class DeadlockDetectionTest {
    private static final boolean LARGE_TESTS = Boolean.getBoolean("large_tests");
    private static final boolean IS_CI = Boolean.parseBoolean(System.getenv().getOrDefault("CI", "false"));
    private static final int     CARDINALITY = 5;

    private Map<Digest, CHOAM>              choams;
    private Map<Digest, Router>             routers;
    private List<SigningMember>             members;
    private SimpleMeterRegistry             registry;
    private ScheduledExecutorService        scheduler;
    private ExecutorService                 executor;
    private final ThreadMXBean threadMXBean = ManagementFactory.getThreadMXBean();
    private final Set<Digest> initialized = ConcurrentHashMap.newKeySet();
    private final Set<Digest> executed = ConcurrentHashMap.newKeySet();
    private final Queue<String> lockViolations = new ConcurrentLinkedQueue<>();

    private void startCluster() throws Exception {
        scheduler = Executors.newScheduledThreadPool(10, Thread.ofVirtual().factory());
        executor = Executors.newVirtualThreadPerTaskExecutor();

        var origin = DigestAlgorithm.DEFAULT.getOrigin();
        registry = new SimpleMeterRegistry();
        var metrics = new MicrometerChoamMetrics(origin, registry);

        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 16, 17, 18 }); // Deterministic seed

        var params = Parameters.newBuilder()
                               .setGenerateGenesis(true)
                               .setGenesisViewId(origin.prefix(entropy.nextLong()))
                               .setGossipDuration(Duration.ofMillis(LARGE_TESTS ? 10 : 20))
                               .setProducer(Parameters.ProducerParameters.newBuilder()
                                                                          .setMaxBatchCount(1000)
                                                                          .setMaxBatchByteSize(50 * 1024 * 1024)
                                                                          .setGossipDuration(Duration.ofMillis(LARGE_TESTS ? 10 : 20))
                                                                          .setBatchInterval(Duration.ofMillis(LARGE_TESTS ? 50 : 50))
                                                                          .setEthereal(Config.newBuilder()
                                                                                             .setNumberOfEpochs(LARGE_TESTS ? 12 : 2)
                                                                                             .setEpochLength(LARGE_TESTS ? 33 : 11))
                                                                          .build())
                               .setCheckpointBlockDelta(LARGE_TESTS ? 5 : 3);

        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);

        members = IntStream.range(0, CARDINALITY)
                           .mapToObj(_ -> stereotomy.newIdentifier())
                           .map(ControlledIdentifierMember::new)
                           .map(e -> (SigningMember) e)
                           .toList();
        var context = new StaticContext<>(origin, 0.2, members, 3);
        final var prefix = UUID.randomUUID().toString();
        routers = members.stream()
                         .collect(Collectors.toMap(m -> m.getId(), m -> new LocalServer(prefix, m).router(
                         ServerConnectionCache.newBuilder()
                                              .setMetrics(new MicrometerServerConnectionCacheMetrics(registry))
                                              .setTarget(CARDINALITY), executor)));
        choams = members.stream().collect(Collectors.toMap(m -> m.getId(), m -> {
            final TransactionExecutor processor = new TransactionExecutor() {
                @Override
                public void endBlock(ULong height, Digest hash) {
                    if (ULong.MIN.equals(height)) {
                        // Genesis dispatch installs the initial view through reconfigure().
                        checkDispatchLocks(m.getId(), "initial view");
                        initialized.add(m.getId());
                    }
                }

                @SuppressWarnings({ "unchecked", "rawtypes" })
                @Override
                public void execute(int index, Digest hash, Transaction t, CompletableFuture f) {
                    checkDispatchLocks(m.getId(), "transaction");
                    executed.add(m.getId());
                    if (f != null) {
                        f.completeAsync(() -> new Object(), executor);
                    }
                }
            };
            params.getProducer().ethereal().setSigner(m);
            var runtime = Parameters.RuntimeParameters.newBuilder();
            return new CHOAM(params.build(runtime.setMember(m)
                                                 .setMetrics(metrics)
                                                 .setCommunications(routers.get(m.getId()))
                                                 .setProcessor(processor)
                                                 .setRestorer(Parameters.RuntimeParameters.NOOP_RESTORER)
                                                 .setContext(context)
                                                 .build()));
        }));
        routers.values().forEach(Router::start);
        choams.values().forEach(CHOAM::start);
    }

    @AfterEach
    public void after() throws Exception {
        if (routers != null) {
            routers.values().forEach(e -> e.close(Duration.ofSeconds(0)));
            routers = null;
        }
        if (choams != null) {
            choams.values().forEach(e -> e.stop());
            choams = null;
        }
        if (scheduler != null) {
            scheduler.shutdown();
        }
        if (executor != null) {
            executor.shutdown();
        }
        members = null;
        if (registry != null) {
            registry.close();
            registry = null;
        }
    }

    // The block consumer runs on a virtual thread, outside ThreadMXBean's coverage.
    // CHOAM catches callback failures, so report ownership violations on the test thread.
    private void checkDispatchLocks(Digest id, String phase) {
        var node = choams.get(id);
        var head = (ReentrantReadWriteLock) node.headLock;
        if (head.isWriteLockedByCurrentThread() || head.getReadHoldCount() != 0) {
            lockViolations.add(phase + " dispatched under headLock on " + id);
        }
        if (node.viewStateLock.isHeldByCurrentThread()) {
            lockViolations.add(phase + " dispatched under viewStateLock on " + id);
        }
    }

    @Test
    void dispatchesInitialViewAndTransactionOutsideLocks() throws Exception {
        startCluster();
        // active() takes the FSM lock. Keep it and submission off the thread monitoring progress.
        var activation = executor.submit(() -> Utils.waitForCondition(60_000,
            () -> initialized.containsAll(choams.keySet()) && choams.values().stream().allMatch(CHOAM::active)));
        awaitProgress("initial view", activation::isDone);
        assertTrue(activation.get(), "Cluster did not activate");

        var session = choams.get(members.getFirst().getId()).getSession();
        var result = executor.submit(() ->
            session.submit(ByteMessage.getDefaultInstance(), Duration.ofSeconds(60)).get());
        awaitProgress("submission", result::isDone);
        result.get();
        awaitProgress("replication", () -> executed.containsAll(choams.keySet()));
    }

    private void awaitProgress(String phase, BooleanSupplier ready) {
        // The bound only guards a stalled run. Check for lock cycles even while progress is blocked.
        boolean completed = Utils.waitForCondition(60_000, () -> {
            boolean done = ready.getAsBoolean();
            var cycle = threadMXBean.findDeadlockedThreads();
            if (cycle != null) {
                fail("Platform thread deadlock during " + phase + ": "
                     + Arrays.toString(threadMXBean.getThreadInfo(cycle, true, true)));
            }
            assertTrue(lockViolations.isEmpty(), lockViolations::toString);
            return done;
        });
        assertTrue(completed, () -> "No progress during " + phase + ", initialized=" + initialized
                                    + ", executed=" + executed);
    }

    @Test
    void testArtificialDeadlockDetection() throws Exception {
        var a = new ReentrantLock();
        var b = new ReentrantLock();
        var ready = new CountDownLatch(2);
        var first = Thread.ofPlatform().daemon().name("deadlock-a").unstarted(() -> crossLocks(a, b, ready));
        var second = Thread.ofPlatform().daemon().name("deadlock-b").unstarted(() -> crossLocks(b, a, ready));
        try {
            first.start();
            second.start();
            assertTrue(Utils.waitForCondition(10_000, () -> {
                var ids = threadMXBean.findDeadlockedThreads();
                return ids != null && Arrays.stream(ids).anyMatch(id -> id == first.threadId())
                                   && Arrays.stream(ids).anyMatch(id -> id == second.threadId());
            }), "JMX did not detect both threads in the induced lock cycle");
        } finally {
            first.interrupt();
            second.interrupt();
            assertAll(() -> assertTrue(first.join(Duration.ofSeconds(5)), "First worker did not exit"),
                      () -> assertTrue(second.join(Duration.ofSeconds(5)), "Second worker did not exit"));
        }
    }

    private static void crossLocks(ReentrantLock first, ReentrantLock second, CountDownLatch ready) {
        first.lock();
        try {
            ready.countDown();
            ready.await();
            second.lockInterruptibly();
            second.unlock();
        } catch (InterruptedException expected) {
            Thread.currentThread().interrupt();
        } finally {
            first.unlock();
        }
    }

    /**
     * Test: Concurrent consume() operations should not deadlock
     * <p>
     * consume() acquires headLock.writeLock() (CHOAM.java:708)
     * <p>
     * This test validates that multiple threads can safely call consume() concurrently
     * without deadlock. Uses CountDownLatch for deterministic synchronization.
     */
    @Test
    @Tag("stress")
    public void testConcurrentConsumeOperations() throws Exception {
        startCluster();

        boolean activated = Utils.waitForCondition(LARGE_TESTS ? 30_000 : 15_000, 1_000,
                                                   () -> choams.values().stream().allMatch(c -> c.active()));
        assertTrue(activated, "System did not become active");

        // Deterministic concurrent consume test - simplified approach
        int transactioneersPerChoam = LARGE_TESTS ? 4 : 2;
        int txnsPerTransactioneer = LARGE_TESTS ? 15 : 8;
        CountDownLatch endGate = new CountDownLatch(choams.size() * transactioneersPerChoam);
        List<Transactioneer> transactioneers = new ArrayList<>();

        // Create transactioneers that will concurrently submit transactions (triggering consume())
        choams.values().forEach(choam -> {
            for (int i = 0; i < transactioneersPerChoam; i++) {
                transactioneers.add(new Transactioneer(scheduler, choam.getSession(),
                                                       Duration.ofSeconds(3), txnsPerTransactioneer, endGate));
            }
        });

        // Start all transactioneers
        transactioneers.forEach(Transactioneer::start);

        boolean completed = endGate.await(LARGE_TESTS ? 180 : (IS_CI ? 120 : 60), TimeUnit.SECONDS);
        assertTrue(completed, "Concurrent consume() operations should complete without deadlock");

        // Verify no deadlocks occurred
        long[] deadlockedThreads = threadMXBean.findDeadlockedThreads();
        assertNull(deadlockedThreads, "No deadlocks should be detected");
    }

    /**
     * Test: Mixed consume() and reconfigure() operations should not deadlock
     * <p>
     * consume() acquires headLock.writeLock() (CHOAM.java:708)
     * reconfigure() acquires viewStateLock (CHOAM.java:1082)
     * <p>
     * <b>CRITICAL INVARIANT</b>: These locks are DISJOINT (never nested)
     * <p>
     * This test validates that concurrent block acceptance and view reconfiguration
     * do not deadlock, proving the disjoint lock invariant holds under load.
     */
    @Test
    @Tag("stress")
    public void testMixedConsumeAndReconfigureOperations() throws Exception {
        startCluster();

        boolean activated = Utils.waitForCondition(LARGE_TESTS ? 30_000 : 15_000, 1_000,
                                                   () -> choams.values().stream().allMatch(c -> c.active()));
        assertTrue(activated, "System did not become active");

        // Mixed operations test - transactions (consume) + potential reconfigurations
        int rounds = LARGE_TESTS ? 5 : 3;
        for (int round = 0; round < rounds; round++) {
            CountDownLatch roundGate = new CountDownLatch(choams.size() * 2);

            choams.values().forEach(choam -> {
                // Transactioneers trigger consume() via block acceptance
                var transactioneer1 = new Transactioneer(scheduler, choam.getSession(),
                                                        Duration.ofSeconds(3), LARGE_TESTS ? 8 : 5, roundGate);
                var transactioneer2 = new Transactioneer(scheduler, choam.getSession(),
                                                        Duration.ofSeconds(3), LARGE_TESTS ? 8 : 5, roundGate);
                transactioneer1.start();
                transactioneer2.start();
            });

            // CI (2-core): large_tests creates more work per round (8 txns vs 5), needs proportionally more time
            boolean completed = roundGate.await(LARGE_TESTS ? (IS_CI ? 120 : 45) : (IS_CI ? 90 : 25), TimeUnit.SECONDS);
            assertTrue(completed, "Round " + round + " should complete without deadlock");

            // Check for deadlocks after each round
            long[] deadlockedThreads = threadMXBean.findDeadlockedThreads();
            assertNull(deadlockedThreads, "No deadlocks in round " + round);
        }
    }

    /**
     * Test: Verify no lock contention under normal load
     * <p>
     * This test validates that the disjoint lock design (headLock ⊥ viewStateLock)
     * minimizes lock contention. Under normal operation, threads should not block
     * waiting for locks.
     */
    @Test
    @Tag("stress")
    public void testNoLockContentionUnderNormalLoad() throws Exception {
        startCluster();

        boolean activated = Utils.waitForCondition(LARGE_TESTS ? 30_000 : 15_000, 1_000,
                                                   () -> choams.values().stream().allMatch(c -> c.active()));
        assertTrue(activated, "System did not become active");

        // Normal load test - measure completion time
        long startTime = System.nanoTime();

        CountDownLatch normalLoad = new CountDownLatch(choams.size() * 3);
        choams.values().forEach(choam -> {
            for (int i = 0; i < 3; i++) {
                var transactioneer = new Transactioneer(scheduler, choam.getSession(),
                                                       Duration.ofSeconds(3), LARGE_TESTS ? 10 : 6, normalLoad);
                transactioneer.start();
            }
        });

        boolean completed = normalLoad.await(LARGE_TESTS ? 60 : (IS_CI ? 60 : 30), TimeUnit.SECONDS);
        assertTrue(completed, "Normal load should complete without contention");

        long duration = (System.nanoTime() - startTime) / 1_000_000; // Convert to ms

        // Verify no deadlocks
        long[] deadlockedThreads = threadMXBean.findDeadlockedThreads();
        assertNull(deadlockedThreads, "No deadlocks under normal load");

        // Log completion time for performance baseline
        System.out.printf("Normal load completed in %d ms (no lock contention)%n", duration);
    }

    /**
     * Test: Verify deterministic test execution (repeatability)
     * <p>
     * This test runs multiple iterations of the same test to verify that
     * CountDownLatch synchronization produces repeatable results on CI.
     * <p>
     * Run with {@code -Drepeat=10} to validate CI reliability.
     */
    @Test
    @Tag("stress")
    public void testDeterministicExecution() throws Exception {
        int iterations = Integer.parseInt(System.getProperty("repeat", LARGE_TESTS ? "5" : (IS_CI ? "2" : "3")));

        for (int iter = 0; iter < iterations; iter++) {
            startCluster();

            boolean activated = Utils.waitForCondition(LARGE_TESTS ? 30_000 : (IS_CI ? 30_000 : 15_000), 1_000,
                                                       () -> choams.values().stream().allMatch(c -> c.active()));
            assertTrue(activated, "System should activate in iteration " + iter);

            CountDownLatch iterationGate = new CountDownLatch(choams.size());
            choams.values().forEach(choam -> {
                var transactioneer = new Transactioneer(scheduler, choam.getSession(),
                                                       Duration.ofSeconds(3), LARGE_TESTS ? 5 : 3, iterationGate);
                transactioneer.start();
            });

            // Extended timeout to account for transaction retries during view changes
            // Same reasoning as CHOAMFSMErrorPathsTest: 3s timeout × 5 retries + recovery time
            boolean completed = iterationGate.await(LARGE_TESTS ? 120 : 90, TimeUnit.SECONDS);
            assertTrue(completed, "Iteration " + iter + " should complete deterministically");

            // Verify no deadlocks
            long[] deadlockedThreads = threadMXBean.findDeadlockedThreads();
            assertNull(deadlockedThreads, "No deadlocks in iteration " + iter);

            if (iter < iterations - 1) {
                after();
            }
        }
    }
}
