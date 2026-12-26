/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.demo.simulation;

import com.hellblazer.delos.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.hellblazer.delos.demo.simulation.reporting.ReportGenerator;
import com.hellblazer.delos.demo.simulation.reporting.SimulationContext;
import com.hellblazer.delos.demo.simulation.reporting.SimulationEvent;
import com.hellblazer.delos.demo.simulation.reporting.SimulationEvent.SimulationEventType;
import com.hellblazer.delos.demo.simulation.verification.ChainWatch;
import com.hellblazer.delos.demo.simulation.verification.ComposeNodes;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Main orchestrator for the Delos simulation.
 * <p>
 * Responsibilities:
 * <ul>
 *   <li>Start and stop Docker Compose cluster</li>
 *   <li>Monitor cluster health and readiness</li>
 *   <li>Manage phase transitions throughout simulation</li>
 *   <li>Schedule verification tasks</li>
 *   <li>Graceful shutdown on SIGTERM</li>
 *   <li>Aggregate and persist results</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
public class SimulationOrchestrator {
    private static final Logger log = LoggerFactory.getLogger(SimulationOrchestrator.class);

    /* A chain that gets transactions all the time goes on within seconds. A member that joins or restarts takes longer */
    private static final Duration CHAIN_MAY_REST = Duration.ofMinutes(5);

    /* A chain goes on within seconds, so this is for a node that is slow to answer at the very end */
    private static final Duration LAST_CHECK = Duration.ofMinutes(1);
    /* To ask a hundred nodes can take longer than that */
    private static final int      LAST_TRIES = 3;

    /* The nodes start one after the other, on a host that has few processors for them */
    private static final Duration CLUSTER_FORMS = Duration.ofMinutes(15);

    private final SimulationConfig config;
    private final Instant startTime;
    private final AtomicBoolean running;
    private final ScheduledExecutorService scheduler;
    private final List<Runnable> verificationTasks;
    private volatile SimulationPhase currentPhase;
    private volatile Process dockerComposeProcess;
    private final ChainWatch chain;
    private final List<SimulationEvent> events = new CopyOnWriteArrayList<>();
    private final Set<String> failures = ConcurrentHashMap.newKeySet();
    private final AtomicInteger checksPassed = new AtomicInteger();
    private final AtomicInteger checksFailed = new AtomicInteger();

    public SimulationOrchestrator(SimulationConfig config) {
        this.config = config;
        this.config.validate();
        this.startTime = Instant.now();
        this.running = new AtomicBoolean(false);
        this.scheduler = Executors.newScheduledThreadPool(4);
        this.verificationTasks = new CopyOnWriteArrayList<>();
        this.currentPhase = SimulationPhase.BOOTSTRAP;
        this.chain = new ChainWatch(new ComposeNodes(config.composeFile()), config.nodeCount(), CHAIN_MAY_REST);

        setupShutdownHook();
        ensureDirectoriesExist();
    }

    /**
     * Start the simulation.
     */
    public void start() {
        if (!running.compareAndSet(false, true)) {
            log.warn("Simulation already running");
            return;
        }

        log.info("=== Starting {} Delos Simulation ===", config.duration());
        event(SimulationEventType.SIMULATION_STARTED, config.toString());
        log.info("Configuration: {}", config);
        log.info("Start time: {}", startTime);

        try {
            // Start Docker Compose cluster
            startDockerCluster();

            // Wait for cluster to be healthy
            waitForClusterHealth();

            // Schedule phase monitoring
            schedulePhaseMonitoring();

            // Schedule health checks
            scheduleHealthChecks();

            log.info("=== Simulation started successfully ===");
        } catch (Exception e) {
            log.error("Failed to start simulation", e);
            fail("Did not start: " + e.getMessage());
            stop();
            throw new RuntimeException("Simulation startup failed", e);
        }
    }

    /**
     * Stop the simulation gracefully. It has stopped when this returns, whoever stops it.
     */
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) {
            log.warn("Simulation not running");
            return;
        }

        log.info("=== Stopping simulation ===");

        try {
            // Shutdown scheduler
            scheduler.shutdown();
            if (!scheduler.awaitTermination(30, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }

            if (failures.isEmpty()) {
                lastCheck();
            }
            if (checksPassed.get() == 0) {
                fail("The chains were never found to be right");
            }
            // The logs go with the containers
            collectLogs();
            writeReports();

            // Stop Docker Compose
            stopDockerCluster();

            log.info("=== Simulation stopped ===");
        } catch (Exception e) {
            log.error("Error during shutdown", e);
            fail("Did not stop: " + e);
        }
    }

    /**
     * Wait for the simulation to complete.
     */
    public void awaitCompletion() {
        var endTime = startTime.plus(config.duration());
        log.info("Simulation will run until: {}", endTime);

        while (running.get()) {
            var now = Instant.now();
            if (!failures.isEmpty()) {
                log.error("Simulation failed: {}", failures);
                stop();
                break;
            }
            if (now.isAfter(endTime)) {
                log.info("Simulation duration completed");
                stop();
                break;
            }

            try {
                Thread.sleep(Duration.ofSeconds(10).toMillis());
            } catch (InterruptedException e) {
                log.info("Simulation interrupted");
                stop();
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /**
     * What went wrong, empty if nothing did.
     */
    public Set<String> getFailures() {
        return Set.copyOf(failures);
    }

    private void fail(String failure) {
        if (failures.add(failure)) {
            log.error("Failed: {}", failure);
            event(SimulationEventType.VERIFICATION_FAILED, failure);
        }
    }

    private void event(SimulationEventType type, String message) {
        events.add(SimulationEvent.of(type, Instant.now(), message));
    }

    private void collectLogs() {
        var file = config.getLogsDir().resolve("docker-compose.log");
        try {
            var process = new ProcessBuilder("docker", "compose", "-f", config.composeFile(), "logs", "--no-color",
                                             "--timestamps").redirectErrorStream(true)
                                                            .redirectOutput(file.toFile())
                                                            .start();
            if (process.waitFor() != 0) {
                fail("Could not collect the logs of the cluster");
                return;
            }
            log.info("Logs of the cluster are in: {}", file);
            try (var lines = Files.lines(file)) {
                ComposeNodes.errors(lines).forEach(this::fail);
            }
        } catch (IOException e) {
            fail("Could not collect the logs of the cluster: " + e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void writeReports() throws IOException {
        event(failures.isEmpty() ? SimulationEventType.SIMULATION_COMPLETED : SimulationEventType.SIMULATION_FAILED,
              "Heights: " + chain.heights());
        var heights = new HashMap<String, Double>();
        chain.heights().forEach((node, height) -> heights.put("height " + node, height.doubleValue()));
        var report = new ReportGenerator(SimulationContext.builder()
                                                          .config(config)
                                                          .startTime(startTime)
                                                          .endTime(Instant.now())
                                                          .events(List.copyOf(events))
                                                          .finalMetrics(heights)
                                                          .healthChecksPassed(checksPassed.get())
                                                          .healthChecksFailed(checksFailed.get())
                                                          .verificationsPassed(checksPassed.get())
                                                          .verificationsFailed(failures.size())
                                                          .build());
        report.writeHtmlReport(config.getReportsDir().resolve("simulation-report.html"));
        report.writeJsonReport(config.getReportsDir().resolve("simulation-report.json"));
        report.writeMarkdownReport(config.getReportsDir().resolve("simulation-report.md"));
        log.info("Chain heights: {} reports are in: {}", chain.heights(), config.getReportsDir());
    }

    /**
     * Get the current simulation phase.
     */
    public SimulationPhase getCurrentPhase() {
        return currentPhase;
    }

    /**
     * Get the elapsed time since simulation start.
     */
    public Duration getElapsedTime() {
        return Duration.between(startTime, Instant.now());
    }

    /**
     * Add a verification task to be executed periodically.
     */
    public void addVerificationTask(Runnable task) {
        verificationTasks.add(task);
    }

    /**
     * Start the Docker Compose cluster.
     */
    private void startDockerCluster() throws IOException, InterruptedException {
        log.info("Starting Docker Compose cluster with {} nodes", config.nodeCount());

        // nodeCount includes 1 bootstrap + 3 kernel nodes, so scale only the member nodes
        var memberCount = config.nodeCount() - 4;

        var pb = new ProcessBuilder(
            "docker", "compose",
            "-f", config.composeFile(),
            "up", "-d",
            "--scale", "node=" + memberCount
        );
        pb.redirectErrorStream(true);

        var process = pb.start();
        logProcessOutput(process, "DOCKER-UP");

        var exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new RuntimeException("Docker Compose up failed with exit code: " + exitCode);
        }

        log.info("Docker Compose cluster started");
    }

    /**
     * Stop the Docker Compose cluster.
     */
    private void stopDockerCluster() {
        if (dockerComposeProcess != null && dockerComposeProcess.isAlive()) {
            dockerComposeProcess.destroy();
        }

        log.info("Stopping Docker Compose cluster");

        try {
            var pb = new ProcessBuilder(
                "docker", "compose",
                "-f", config.composeFile(),
                "down"
            );
            pb.redirectErrorStream(true);

            var process = pb.start();
            logProcessOutput(process, "DOCKER-DOWN");

            var exitCode = process.waitFor();
            if (exitCode != 0) {
                log.warn("Docker Compose down exited with code: {}", exitCode);
            } else {
                log.info("Docker Compose cluster stopped");
            }
        } catch (Exception e) {
            log.error("Error stopping Docker Compose", e);
        }
    }

    /**
     * Wait until every node has the chain.
     */
    private void waitForClusterHealth() {
        log.info("Waiting for cluster to become healthy...");

        var healthy = Utils.waitForCondition(
            (int) CLUSTER_FORMS.toMillis(),
            (int) Duration.ofSeconds(5).toMillis(),
            this::checkClusterHealth
        );

        if (!healthy) {
            throw new RuntimeException("Not every node has a chain after " + CLUSTER_FORMS + ": " + chain.heights());
        }

        log.info("Cluster is healthy");
    }

    // Different chains are never right, so they are not waited for
    private boolean checkClusterHealth() {
        chain.check(Instant.now()).stream().filter(wrong -> wrong.startsWith("Different")).forEach(this::fail);
        if (!failures.isEmpty()) {
            throw new IllegalStateException(failures.toString());
        }
        log.info("Chain heights: {}", chain.heights());
        return chain.ready();
    }

    /**
     * Schedule periodic phase monitoring.
     */
    private void schedulePhaseMonitoring() {
        scheduler.scheduleAtFixedRate(
            Utils.wrapped(this::checkPhaseTransition, log),
            10, 10, TimeUnit.SECONDS
        );
    }

    /**
     * Check if phase transition is needed.
     */
    private void checkPhaseTransition() {
        var elapsed = getElapsedTime();
        var newPhase = SimulationPhase.fromElapsedTime(elapsed, config.duration());

        if (newPhase == null) {
            return; // whoever awaits the completion stops the simulation, and does not end before that is done
        }

        if (newPhase != currentPhase) {
            log.info("=== Phase Transition: {} -> {} ===", currentPhase, newPhase);
            log.info("Elapsed time: {}", elapsed);
            currentPhase = newPhase;
        }
    }

    /**
     * Schedule periodic health checks.
     */
    private void scheduleHealthChecks() {
        scheduler.scheduleAtFixedRate(
            Utils.wrapped(this::performHealthCheck, log),
            config.healthCheckInterval().toSeconds(),
            config.healthCheckInterval().toSeconds(),
            TimeUnit.SECONDS
        );
    }

    /**
     * Perform a health check.
     */
    private void performHealthCheck() {
        if (!running.get()) {
            return;
        }
        var wrong = chain.check(Instant.now());
        if (wrong.isEmpty() && !chain.compared()) {
            log.warn("Too few nodes answered to compare their chains, heights: {}", chain.heights());
        } else if (wrong.isEmpty()) {
            checksPassed.incrementAndGet();
            log.info("Phase: {} elapsed: {} chain heights: {}", currentPhase, getElapsedTime(), chain.heights());
        } else {
            checksFailed.incrementAndGet();
            wrong.forEach(this::fail);
        }
    }

    // One that was lost since the last check, or stopped less than CHAIN_MAY_REST ago, has not been found before
    private void lastCheck() throws InterruptedException {
        var before = chain.heights();
        var end = Instant.now().plus(LAST_CHECK);
        for (int i = 1; ; i++) {
            var wrong = chain.check(Instant.now());
            if (!wrong.isEmpty()) {
                wrong.forEach(this::fail); // one that has halted, or has another chain, does not get better
                return;
            }
            var missing = chain.missing(before);
            if (missing.isEmpty()) {
                return;
            }
            if (i >= LAST_TRIES && Instant.now().isAfter(end)) {
                missing.forEach(this::fail);
                return;
            }
            Thread.sleep(1000);
        }
    }

    /**
     * Setup JVM shutdown hook for graceful termination.
     */
    private void setupShutdownHook() {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutdown hook triggered");
            stop();
        }));
    }

    /**
     * Ensure all required directories exist.
     */
    private void ensureDirectoriesExist() {
        try {
            Files.createDirectories(config.getLogsDir());
            Files.createDirectories(config.getHeapDumpsDir());
            Files.createDirectories(config.getCheckpointsDir());
            Files.createDirectories(config.getMetricsDir());
            Files.createDirectories(config.getReportsDir());
            log.debug("Result directories created");
        } catch (IOException e) {
            throw new RuntimeException("Failed to create result directories", e);
        }
    }

    /**
     * Log process output.
     */
    private void logProcessOutput(Process process, String prefix) {
        CompletableFuture.runAsync(() -> {
            try (var reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    log.info("[{}] {}", prefix, line);
                }
            } catch (IOException e) {
                log.error("Error reading process output", e);
            }
        });
    }

    /**
     * Main entry point for simulation.
     * <p>
     * Accepts system properties:
     * <ul>
     *   <li>-Dsimulation.duration.hours=168</li>
     *   <li>-Dsimulation.duration.minutes, instead of the hours</li>
     *   <li>-Dsimulation.nodeCount=100</li>
     *   <li>-Dsimulation.resultsDir=simulation-results</li>
     *   <li>-Dsimulation.enableHeapDumps=true</li>
     *   <li>-Dsimulation.prometheusUrl=http://localhost:9090</li>
     *   <li>-Dsimulation.composeFile=compose-simulation.yaml</li>
     * </ul>
     */
    public static void main(String[] args) {
        log.info("=== Delos Simulation ===");

        // Read configuration from system properties with defaults
        var builder = SimulationConfig.builder();

        var durationHours = Integer.getInteger("simulation.duration.hours", 168);
        var durationMinutes = Integer.getInteger("simulation.duration.minutes");
        builder.duration(durationMinutes == null ? Duration.ofHours(durationHours) : Duration.ofMinutes(durationMinutes));

        var nodeCount = Integer.getInteger("simulation.nodeCount", 100);
        builder.nodeCount(nodeCount);

        var enableHeapDumps = Boolean.getBoolean("simulation.enableHeapDumps");
        builder.enableHeapDumps(enableHeapDumps);

        var prometheusUrl = System.getProperty("simulation.prometheusUrl", "http://localhost:9090");
        builder.prometheusUrl(prometheusUrl);

        var composeFile = System.getProperty("simulation.composeFile", "compose-simulation.yaml");
        builder.composeFile(composeFile);

        builder.resultsDir(Path.of(System.getProperty("simulation.resultsDir", "simulation-results")));

        var config = builder.build();
        log.info("Configuration: duration={}, nodeCount={}, heapDumps={}, prometheus={}",
                 config.duration(), nodeCount, enableHeapDumps, prometheusUrl);

        var orchestrator = new SimulationOrchestrator(config);

        try {
            orchestrator.start();
            orchestrator.awaitCompletion();
            if (!orchestrator.getFailures().isEmpty()) {
                System.exit(1);
            }
        } catch (Exception e) {
            log.error("Simulation failed", e);
            System.exit(1);
        }

        log.info("=== Simulation completed successfully ===");
        System.exit(0);
    }
}
