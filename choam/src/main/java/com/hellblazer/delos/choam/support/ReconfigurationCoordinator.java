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
     * Take up the view that this block begins. The block is the head of the chain by now, and is not applied again: a member
     * that does not get as far as its new committee would stay between the two views, so it fails.
     *
     * @param hash        view identifier hash
     * @param reconfigure reconfiguration proto
     */
    public void reconfigure(Digest hash, Reconfigure reconfigure) {
        // Reported only. The members have agreed on this block, and a member that does not execute it can execute no later
        // one. The heap in use also counts what has yet to be collected.
        isMemoryPressureHigh();

        try {
            if (!enter(hash, reconfigure)) {
                log.info("Stopped while taking up view: {} on: {}", hash, params.runtime().member().getId());
                return;
            }
        } catch (Throwable t) {
            log.error("Cannot take up view: {} on: {}", hash, params.runtime().member().getId(), t);
            transitions.fail();
            return;
        }

        // This member is in the view. What fails from here on leaves it there
        try {
            // What was submitted in the view before and not executed. That is to go to the new committee
            session.carryOver();
        } catch (Throwable t) {
            log.error("Cannot submit again what is of the view before: {} on: {}", hash, params.runtime().member().getId(),
                      t);
        }
        if (controlState.endJoinWithCAS()) {
            log.trace("Halting ongoing join on: {}", params.runtime().member().getId());
        }
    }

    /** @return false if this member has been stopped, or has failed, before it had its new committee */
    private boolean enter(Digest hash, Reconfigure reconfigure) {
        List<Runnable> steps;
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

            // Told under the lock, and carried out outside of it, as they take other locks
            steps = stepsInto(hash, reconfigure);
        } finally {
            viewStateLock.unlock();
        }
        for (var step : steps) {
            if (!controlState.isStarted()) {
                return false; // nobody would stop a committee made now
            }
            step.run();
        }
        return true;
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
        callbacks.installed();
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

    /** What takes this member from the view it is in to the next, in this order */
    private List<Runnable> stepsInto(Digest hash, Reconfigure reconfigure) {
        var member = params.runtime().member();
        // as they are now: the steps replace them
        final Committee oldCommittee = committeeState.getCommittee();
        final HashedCertifiedBlock h = blockChainState.getHead();
        final var currentView = (NextView) viewStateHolder.getNext();
        var validators = validatorsOf(reconfigure, params.runtime().context(), member.getId(), log);

        return List.of(() -> {
            log.trace("Rotating view keys on: {}", member.getId());
            transitions.rotateViewKeys();
        }, () -> {
            log.trace("Updating view state on: {}", member.getId());
            blockChainState.setView(h);
            session.enter(h);
        }, () -> {
            // The new committee is made, with its producer, and put in place before the old one is stopped, so that there is
            // always one that answers
            log.trace("Transitioning committee on: {}", member.getId());
            Committee newCommittee;
            if (validators.containsKey(member)) {
                // validatorsOf has established that a quorum of the committee's seats have keys
                if (!Dag.validate(reconfigure.getJoinsCount())) {
                    throw new IllegalStateException(
                    "No committee of: %s seats, keys: %s".formatted(reconfigure.getJoinsCount(), validators.size()));
                }
                newCommittee = callbacks.createAssociate(h, validators, currentView);
            } else {
                newCommittee = callbacks.createClient(validators, reconfigure.getJoinsCount(),
                                                      viewStateHolder.getNextViewId());
            }
            committeeState.setCommittee(newCommittee);
            callbacks.installed();
            if (oldCommittee == null) {
                log.debug("No old committee to complete (recovery scenario) on: {}", member.getId());
            } else {
                try {
                    oldCommittee.complete();
                } catch (Throwable e) {
                    log.error("Failed to complete old committee on: {}", member.getId(), e);
                    // Continue - new committee is already active and handling transactions
                }
            }
            // Not if the new committee could not be made: what is kept of the old one is then still needed
            callbacks.entered(hash);
            log.info("Reconfigured to view: {} committee: {} validators: {} on: {}", hash,
                     newCommittee.getClass().getSimpleName(), validators.entrySet()
                                                                        .stream()
                                                                        .map(e -> String.format("id: %s key: %s",
                                                                                                e.getKey().getId(),
                                                                                                params.digestAlgorithm()
                                                                                                      .digest(
                                                                                                      e.toString())))
                                                                        .toList(), member.getId());
        });
    }
}
