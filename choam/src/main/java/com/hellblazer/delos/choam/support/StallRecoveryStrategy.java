/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.CHOAM;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;

/**
 * Strategy interface for recovering from CHOAM consensus stalls.
 * <p>
 * Each {@link StallCause} maps to a specific recovery strategy:
 * <ul>
 *   <li>{@link StallCause#PARTITION} → {@link ReconnectRecovery}</li>
 *   <li>{@link StallCause#CONSENSUS_SLOW} → {@link ResyncRecovery}</li>
 *   <li>{@link StallCause#BYZANTINE} → {@link ViewChangeRecovery}</li>
 * </ul>
 * </p>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // In CHOAM.handleStallDetected(). A strategy may count its failures, so there is one for each cause and node.
 * var cause = diagnostics.diagnose(event);
 * recoveries.computeIfAbsent(cause, StallRecoveryStrategy::forCause).recover(this, event, cause);
 * }</pre>
 *
 * @see StallCause
 * @see StallDiagnostics
 * @author hal.hildebrand
 */
public interface StallRecoveryStrategy {

    /**
     * Factory method to get the appropriate recovery strategy for a stall cause.
     *
     * @param cause The diagnosed stall cause
     * @return The recovery strategy for this cause
     */
    static StallRecoveryStrategy forCause(StallCause cause) {
        return switch (cause) {
            case PARTITION -> new ReconnectRecovery();
            case CONSENSUS_SLOW -> new ResyncRecovery();
            case BYZANTINE -> new ViewChangeRecovery();
        };
    }

    /**
     * Executes the recovery strategy.
     * <p>
     * Implementations must be idempotent - multiple calls for the same stall
     * should not cause issues. Recovery may be asynchronous.
     * </p>
     *
     * @param choam The CHOAM instance experiencing the stall
     * @param event The stall detection event
     * @param cause The diagnosed root cause
     */
    void recover(CHOAM choam, StallDetectedEvent event, StallCause cause);

    /**
     * Recovery strategy for network partition stalls.
     * <p>
     * <b>Diagnosis</b>: gossip reaches no more members than can be faulty
     * </p>
     * <p>
     * <b>Not implemented</b>: {@link CHOAM#recover} synchronizes a node that has no state, and refuses one that has. A
     * member that has processed a block is therefore not recovered by this strategy, which logs the refusal as an error.
     * Recovery would need to detect that the partition has healed, and to fetch the blocks missed.
     * </p>
     */
    class ReconnectRecovery implements StallRecoveryStrategy {
        private static final Logger log = LoggerFactory.getLogger(ReconnectRecovery.class);

        @Override
        public void recover(CHOAM choam, StallDetectedEvent event, StallCause cause) {
            try {
                choam.recover(choam.blockChainState().getHead());
                log.info("Partition recovery: synchronizing on: {}", choam.logState());
            } catch (Exception e) {
                log.error("Partition recovery failed, stall at height: {} is unresolved: {} on: {}",
                          event.lastProcessedHeight(), e.getMessage(), choam.logState());
            }
        }
    }

    /**
     * Recovery strategy for consensus slowdown stalls.
     * <p>
     * <b>Diagnosis</b>: no other cause was found. The consensus participation rate is not measured yet.
     * </p>
     * <p>
     * <b>Not implemented</b>: {@link CHOAM#recover} synchronizes a node that has no state, and refuses one that has. A
     * member that has processed a block is therefore not recovered by this strategy, which logs the refusal as an error
     * and counts it as a failure. Recovery would need to fetch the blocks missed.
     * </p>
     * <p>
     * <b>Circuit Breaker</b>: opens after 3 consecutive failures of this instance, for 5 minutes. While it is open,
     * recovery is not attempted.
     * </p>
     */
    class ResyncRecovery implements StallRecoveryStrategy {
        private static final Logger        log            = LoggerFactory.getLogger(ResyncRecovery.class);
        private final        CircuitBreaker circuitBreaker = new CircuitBreaker(3, Duration.ofMinutes(5));

        @Override
        public void recover(CHOAM choam, StallDetectedEvent event, StallCause cause) {
            try {
                circuitBreaker.execute(() -> {
                    choam.recover(choam.blockChainState().getHead());
                    log.info("Resync recovery: synchronizing on: {}", choam.logState());
                    return null;
                });
            } catch (CircuitBreaker.CircuitBreakerOpenException e) {
                log.error("Resync recovery aborted: circuit breaker OPEN ({} consecutive failures) on: {}",
                          circuitBreaker.getConsecutiveFailures(), choam.logState());
            } catch (Exception e) {
                log.error("Resync recovery failed, stall at height: {} is unresolved: {} on: {}",
                          event.lastProcessedHeight(), e.getMessage(), choam.logState());
            }
        }

        /**
         * Gets the circuit breaker state (for testing/monitoring).
         *
         * @return Current circuit breaker state
         */
        public CircuitBreaker.State getCircuitState() {
            return circuitBreaker.getState();
        }

        /**
         * Resets the circuit breaker (for testing).
         */
        public void resetCircuit() {
            circuitBreaker.reset();
        }
    }

    /**
     * Recovery strategy for Byzantine behavior stalls.
     * <p>
     * <b>Diagnosis</b>: Byzantine indicators exceed thresholds:
     * <ul>
     *   <li>Signature failure rate > 5% (5 minute window), OR</li>
     *   <li>Timing anomaly rate > 10% (5 minute window)</li>
     * </ul>
     * Nothing records these rates yet, so this strategy is never selected.
     * </p>
     * <p>
     * <b>Not implemented</b>: it logs the incident, and that the stall is unresolved. What follows is the design.
     * </p>
     * <p>
     * <b>Strategy</b>:
     * <ol>
     *   <li>Identify Byzantine member via ByzantineDetectionMapper violation patterns</li>
     *   <li>Propose view change to exclude Byzantine node from committee</li>
     *   <li>Wait for consensus on view change (requires 2f+1 agreement)</li>
     *   <li>Reconfigure committee without malicious member</li>
     *   <li>Log Byzantine incident with forensic evidence for analysis</li>
     *   <li>Resume consensus participation in new view</li>
     * </ol>
     * </p>
     * <p>
     * <b>Implementation Requirements</b>:
     * <ul>
     *   <li>Byzantine Identification: Analyze ByzantineDetectionMapper violation history</li>
     *   <li>Forensic Logging: Capture violation evidence (signatures, timing data, state snapshots)</li>
     *   <li>View Change Protocol: Integrate with Ethereal/CHOAM view change mechanism</li>
     *   <li>Committee Reconfiguration: Build reconfiguration block excluding Byzantine member</li>
     *   <li>Consensus Resume: Ensure consensus restarts in new view</li>
     * </ul>
     * </p>
     * <p>
     * <b>SLA</b>: View change completes within 30s
     * </p>
     */
    class ViewChangeRecovery implements StallRecoveryStrategy {
        private static final Logger log = LoggerFactory.getLogger(ViewChangeRecovery.class);

        @Override
        public void recover(CHOAM choam, StallDetectedEvent event, StallCause cause) {
            log.warn("Initiating Byzantine recovery: analyzing violations and preparing view change on: {}",
                     choam.logState());

            // Step 1: Analyze Byzantine violations to identify suspect member(s)
            // For now, log the detection - full implementation requires Byzantine violation correlation
            log.error("Byzantine behavior detected during stall at height {} on: {}",
                      event.lastProcessedHeight(), choam.logState());

            // Step 2: Log forensic evidence
            logByzantineIncident(choam, event);

            // Step 3: Attempt view change (requires Ethereal/CHOAM integration)
            // TODO: Full implementation requires:
            // 1. Identify Byzantine member from violation patterns:
            //    - Correlate signature failures with specific member
            //    - Track timing anomalies per member
            //    - Analyze equivocation sources
            //    - Use ByzantineDetectionMapper.getRecentViolations() for pattern analysis
            //
            // 2. Propose view change excluding Byzantine member:
            //    - Create ViewChange record with leaving=[byzantineMember]
            //    - Invoke CHOAM reconfigure mechanism
            //    - Requires integration with Committee view change protocol
            //
            // 3. Wait for view change consensus (2f+1 agreement):
            //    - Monitor view change progress
            //    - Handle view change rejection (Byzantine may block if f > 1)
            //    - Timeout and fallback if view change stalls
            //
            // 4. Verify new view excludes Byzantine member:
            //    - Check committee composition after view change
            //    - Ensure Byzantine member not in active set
            //
            // 5. Resume consensus in new view:
            //    - Verify consensus progresses
            //    - Monitor for continued stall (may indicate multiple Byzantine nodes)

            log.error("ViewChangeRecovery requires Ethereal/Committee integration - Byzantine stall unresolved on: {}",
                      choam.logState());
        }

        /**
         * Logs Byzantine incident with forensic evidence for post-mortem analysis.
         *
         * @param choam The CHOAM instance
         * @param event The stall event
         */
        private void logByzantineIncident(CHOAM choam, StallDetectedEvent event) {
            log.error("""
                      BYZANTINE INCIDENT DETECTED
                      ===========================
                      Node:            {}
                      Stall Height:    {}
                      Stall Duration:  {}
                      Empty Polls:     {}
                      Context:         {}

                      FORENSIC EVIDENCE REQUIRED:
                      - Signature failure logs from ByzantineDetectionMapper
                      - Timing anomaly patterns
                      - State transition violations
                      - Network partition status
                      - Committee membership at stall time

                      ACTION REQUIRED:
                      1. Extract violation history from ByzantineDetectionMapper
                      2. Correlate violations with specific member(s)
                      3. Initiate view change to exclude Byzantine member
                      4. Archive forensic evidence for security analysis
                      ===========================
                      """,
                      choam.params().member().getId(),
                      event.lastProcessedHeight(),
                      event.stallDuration(),
                      event.emptyPollCount(),
                      event.context().getId());
        }
    }

    /**
     * No-op recovery strategy for testing.
     * <p>
     * Used by tests to verify recovery invocation without side effects.
     * </p>
     */
    class NoOpRecovery implements StallRecoveryStrategy {
        private static final Logger log = LoggerFactory.getLogger(NoOpRecovery.class);
        private int                 callCount = 0;

        @Override
        public void recover(CHOAM choam, StallDetectedEvent event, StallCause cause) {
            callCount++;
            log.debug("NoOpRecovery invoked (count: {}) for cause: {} on: {}",
                      callCount, cause, choam != null ? choam.logState() : "null");
        }

        public int getCallCount() {
            return callCount;
        }

        public void reset() {
            callCount = 0;
        }
    }
}
