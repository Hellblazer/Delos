/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.*;
import com.hellblazer.delos.choam.fsm.Combine;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.Dag;
import com.hellblazer.delos.membership.Member;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import static com.hellblazer.delos.choam.Committee.validatorsOf;

/**
 * Coordinates view reconfiguration for CHOAM consensus.
 * Handles committee transitions, view state updates, and memory pressure checks.
 * <p>
 * Extracted from CHOAM.java (Phase 3.3) using explicit dependency injection
 * pattern consistent with Phase 2 extractions.
 * </p>
 * <p>
 * Thread Safety: Acquires viewStateLock during view state updates. All StateHolder
 * access is thread-safe by delegation. The lock is passed as an explicit parameter
 * to limit its accessibility (addressing S4 risk from plan-auditor).
 * </p>
 *
 * @author hal.hildebrand
 */
public class ReconfigurationCoordinator {
    private static final Logger log = LoggerFactory.getLogger(ReconfigurationCoordinator.class);

    private final ViewStateHolder          viewStateHolder;
    private final ReentrantLock            viewStateLock;
    private final CommitteeStateHolder     committeeState;
    private final BlockChainStateHolder    blockChainState;
    private final ControlStateHolder       controlState;
    private final Session                  session;
    private final Parameters               params;
    private final ReconfigurationCallbacks callbacks;
    private final Combine.Transitions      transitions;

    /**
     * Construct a ReconfigurationCoordinator.
     *
     * @param viewStateHolder view state management
     * @param viewStateLock   lock for view state updates (explicit parameter for safety)
     * @param committeeState  committee state management
     * @param blockChainState blockchain state management
     * @param controlState    control state management (for join protocol)
     * @param session         view session management
     * @param params          CHOAM parameters
     * @param transitions     FSM transitions
     * @param callbacks       committee construction callbacks
     */
    public ReconfigurationCoordinator(ViewStateHolder viewStateHolder, ReentrantLock viewStateLock,
                                      CommitteeStateHolder committeeState, BlockChainStateHolder blockChainState,
                                      ControlStateHolder controlState, Session session, Parameters params,
                                      Combine.Transitions transitions, ReconfigurationCallbacks callbacks) {
        this.viewStateHolder = viewStateHolder;
        this.viewStateLock = viewStateLock;
        this.committeeState = committeeState;
        this.blockChainState = blockChainState;
        this.controlState = controlState;
        this.session = session;
        this.params = params;
        this.transitions = transitions;
        this.callbacks = callbacks;
    }

    /**
     * Execute view reconfiguration with atomic committee transition.
     *
     * @param hash        view identifier hash
     * @param reconfigure reconfiguration proto
     */
    public void reconfigure(Digest hash, Reconfigure reconfigure) {
        // Reported only. The members have agreed on this block, and a member that does not execute it can execute no later
        // one. The heap in use also counts what has yet to be collected.
        isMemoryPressureHigh();

        // Phase 1 (locked): Collect callbacks for deterministic computation
        List<Runnable> callbacks;
        viewStateLock.lock();
        try {
            log.info("Setting next view id: {} on: {}", hash, params.runtime().member().getId());
            viewStateHolder.setNextViewId(hash);

            // Update pending views
            var advanced = viewStateHolder.advancePendingViews();
            var pv = advanced.last();
            if (pv != null) {
                params.runtime().context().setContext(pv.context());
            }

            // Collect callbacks for execution outside lock
            callbacks = collectReconfigureCallbacks(hash, reconfigure);
        } finally {
            viewStateLock.unlock();
        }

        // Phase 2 (unlocked): Execute collected callbacks
        // This allows callbacks to acquire other locks without reentrancy risks
        log.debug("Executing reconfigure callbacks on: {}", params.runtime().member().getId());
        for (int i = 0; i < callbacks.size(); i++) {
            try {
                callbacks.get(i).run();
            } catch (Throwable t) {
                if (t instanceof Error) {
                    log.error("Fatal error in callback {} during reconfigure on: {}: {}", i, params.runtime().member().getId(),
                              t.getMessage(), t);
                    throw t; // Fail-fast on Error types (OOM, StackOverflow, etc.)
                }
                log.error("Callback {} execution failed during reconfigure on: {}", i, params.runtime().member().getId(), t);
                // Note: Callbacks themselves call transitions methods (rotateViewKeys, etc.).
                // If a callback fails, the FSM state is already updated by the callback's internal
                // transition calls. Adding an unconditional fail() here would double-report failures.
                // Continue with remaining callbacks for diagnostics and cleanup.
            }
        }
    }

    /**
     * Take up the view this member was in when it stopped. The chain is restored, and there is no committee yet.
     *
     * @param view the block that began the view
     */
    public void resume(HashedCertifiedBlock view) {
        var reconfigure = view.block.hasGenesis() ? view.block.getGenesis().getInitialView()
                                                  : view.block.getReconfigure();
        viewStateLock.lock();
        try {
            viewStateHolder.setNextViewId(view.hash);
        } finally {
            viewStateLock.unlock();
        }
        session.setView(view);
        var validators = validatorsOf(reconfigure, params.runtime().context(), params.runtime().member().getId(), log);
        var committee = validators.containsKey(params.runtime().member()) ? callbacks.createAssociate(view, validators,
                                                                                                      (NextView) viewStateHolder.getNext())
                                                                          : callbacks.createClient(validators,
                                                                                                   reconfigure.getJoinsCount(),
                                                                                                   view.hash);
        committeeState.setCommittee(committee);
        callbacks.entered(view.hash);
        log.info("Resumed view: {} height: {} committee: {} on: {}", view.hash, view.height(),
                 committee.getClass().getSimpleName(), params.runtime().member().getId());
    }

    /**
     * Whether little of the heap is free, which is logged.
     * Uses MemoryMXBean to check heap usage against configured threshold.
     *
     * @return true if heap usage exceeds (1.0 - minFreeMemoryRatio), false otherwise
     */
    public boolean isMemoryPressureHigh() {
        var heapUsage = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        var usedRatio = (double) heapUsage.getUsed() / heapUsage.getMax();
        var threshold = 1.0 - params.minFreeMemoryRatio();

        if (usedRatio > threshold) {
            log.warn("Memory pressure detected: {}% heap used (threshold: {}%) on: {}",
                     String.format("%.1f", usedRatio * 100), String.format("%.1f", threshold * 100),
                     params.runtime().member().getId());
            return true;
        }
        return false;
    }

    /**
     * Collect reconfiguration callbacks for atomic committee transition.
     * Callbacks are executed outside the viewStateLock to avoid reentrancy issues.
     *
     * @param hash        view identifier hash
     * @param reconfigure reconfiguration proto
     * @return list of callbacks to execute
     */
    private List<Runnable> collectReconfigureCallbacks(Digest hash, Reconfigure reconfigure) {
        List<Runnable> callbackList = new ArrayList<>();

        // Capture old committee reference for later cleanup
        // NOTE: oldCommittee captured here - remains valid even if current is modified
        final Committee oldCommittee = committeeState.getCommittee();

        // Determine which committee type to create and the associated setup
        var validators = validatorsOf(reconfigure, params.runtime().context(), params.runtime().member().getId(), log);
        final HashedCertifiedBlock h = blockChainState.getHead();
        final var currentView = viewStateHolder.getNext();

        // Callback 1: Rotate view keys
        callbackList.add(() -> {
            log.trace("Rotating view keys on: {}", params.runtime().member().getId());
            transitions.rotateViewKeys();
        });

        // Callback 2: Update view state and session
        callbackList.add(() -> {
            log.trace("Updating view state on: {}", params.runtime().member().getId());
            blockChainState.setView(h);
            session.enter(h);
        });

        // Callback 3: Atomic committee transition (create new, swap, stop old)
        // CRITICAL: This callback must be atomic to avoid race conditions:
        // 1. Create new committee (starts producer)
        // 2. Atomically swap current reference
        // 3. Immediately stop old committee
        // This ensures no window where current points to a stopped producer (NO_COMMITTEE),
        // while minimizing the window where both producers are running.
        callbackList.add(() -> {
            log.trace("Transitioning committee on: {}", params.runtime().member().getId());
            Committee newCommittee = null;

            // Step 1: Create new committee (may throw, old committee remains active if this fails)
            try {
                if (validators.containsKey(params.runtime().member())) {
                    // validatorsOf has established that a quorum of the committee's seats have keys
                    if (Dag.validate(reconfigure.getJoinsCount())) {
                        newCommittee = callbacks.createAssociate(h, validators, (NextView) currentView);
                    } else {
                        log.warn("Reconfiguration to associate failed: {} committee: {} in view: {} on:{}",
                                 validators.size(), hash, committeeState.getCommittee().getClass().getSimpleName(),
                                 params.runtime().member().getId());
                        transitions.fail();
                        return; // Keep old committee active
                    }
                } else {
                    newCommittee = callbacks.createClient(validators, reconfigure.getJoinsCount(),
                                                          viewStateHolder.getNextViewId());
                }
            } catch (Throwable e) {
                log.error("Failed to create new committee on: {}", params.runtime().member().getId(), e);
                transitions.fail();
                return; // Keep old committee active
            }

            // Step 2: Atomic swap - new committee now handles all transactions
            committeeState.setCommittee(newCommittee);

            // Step 3: Stop old committee immediately after swap
            // Note: oldCommittee can be null during recovery/startup
            if (oldCommittee != null) {
                try {
                    oldCommittee.complete();
                } catch (Throwable e) {
                    log.error("Failed to complete old committee on: {}", params.runtime().member().getId(), e);
                    // Continue - new committee is already active and handling transactions
                }
            } else {
                log.debug("No old committee to complete (recovery scenario) on: {}", params.runtime().member().getId());
            }
            // Not if the new committee could not be made: what is kept of the old one is then still needed
            this.callbacks.entered(hash);
        });

        // Callback 4: Cancel the transactions of the view before. Their senders may submit them again, and that is to go to
        // the new committee
        callbackList.add(session::cancelEarlier);

        // Callback 5: Log completion
        callbackList.add(() -> {
            if (controlState.endJoinWithCAS()) {
                log.trace("Halting ongoing join on: {}", params.runtime().member().getId());
            }
            log.info("Reconfigured to view: {} committee: {} validators: {} on: {}",
                     hash, committeeState.getCommittee().getClass().getSimpleName(),
                     validators.entrySet().stream()
                                .map(e -> String.format("id: %s key: %s",
                                                        e.getKey().getId(),
                                                        params.digestAlgorithm()
                                                              .digest(e.toString())))
                                .toList(),
                     params.runtime().member().getId());
        });

        return callbackList;
    }
}
