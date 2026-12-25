/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */

package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.fsm.Combine;
import org.slf4j.Logger;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * FSM Combiner for CHOAM consensus - handles block combination and synchronization
 *
 * @author hal.hildebrand
 */
public class CombinerFSM implements Combine {
    private final CHOAM  choam;
    private final Logger log;
    // whether the members are being asked for their chain
    private final AtomicBoolean asking         = new AtomicBoolean();
    // whether it has been logged that this member will not take a genesis
    private final AtomicBoolean refusedGenesis = new AtomicBoolean();

    public CombinerFSM(CHOAM choam, Logger log) {
        this.choam = choam;
        this.log = log;
    }

    /**
     * Synchronize from the lowest block that has come by gossip, once there are as many as a majority has members. The
     * number is of blocks: gossip does not say which members they came from, and one can send any number. It shows no
     * more than that the group is making blocks. Without it, {@link #awaitSynchronization()} takes the first block there
     * is some rounds later. Whether the block is genuine is found out in the course of synchronizing.
     */
    @Override
    public void anchor() {
        if (asking.get()) {
            return; // the answers say how to go on
        }
        HashedCertifiedBlock anchor = nextAnchor();
        if (anchor == null || heardGenesis(anchor)) {
            return;
        }
        var pendingView = choam.getPendingViews().last();
        var pending = pendingView == null ? null : pendingView.context();
        if (pending != null && choam.blockChainState().getPendingSize() >= pending.majority()) {
            log.info("Synchronizing from anchor: {} cardinality: {} on: {}", anchor.hash, choam.blockChainState().getPendingSize(),
                     choam.params().member().getId());
            choam.transitionsBootstrap(anchor);
        } else {
            // Re-queue the anchor block so it is not lost; more blocks may arrive later
            choam.blockChainState().addPending(anchor);
        }
    }

    @Override
    public void awaitRegeneration() {
        if (!choam.controlState().isStarted()) {
            return;
        }
        final HashedCertifiedBlock g = choam.blockChainState().getGenesis();
        if (g != null) {
            return;
        }
        HashedCertifiedBlock anchor = nextAnchor();
        if (anchor != null) {
            log.info("Synchronizing from anchor: {} on: {}", anchor.hash, choam.params().member().getId());
            choam.transitionsBootstrap(anchor);
            return;
        }
        log.info("No anchor to synchronize, waiting: {} cycles on: {}", choam.params().synchronizationCycles(),
                 choam.params().member().getId());
        choam.roundScheduler().schedule(AWAIT_REGEN, () -> {
            choam.cancelSynchronization();
            awaitRegeneration();
        }, choam.params().regenerationCycles());
    }

    @Override
    public void awaitSynchronization() {
        if (!choam.controlState().isStarted() || choam.startFromFounding() || asking.get()) {
            return;
        }
        HashedCertifiedBlock anchor = nextAnchor();
        if (anchor != null && heardGenesis(anchor)) {
            return;
        }
        if (anchor != null) {
            log.info("Synchronizing from anchor: {} on: {}", anchor.hash, choam.params().member().getId());
            choam.transitionsBootstrap(anchor);
            return;
        }
        choam.roundScheduler().schedule(AWAIT_SYNC, () -> {
            log.trace("Synchronization failed on: {}", choam.params().member().getId());
            synchronizationFailed();
        }, choam.params().synchronizationCycles());
    }

    @Override
    public void cancelTimer(String timer) {
        choam.roundScheduler().cancel(timer);
    }

    @Override
    public void combine() {
        log.trace("Starting block processor for: {} on: {}", choam.context().getId(), choam.params().member().getId());
        choam.blockProcessor().start();
    }

    @Override
    public void fail() {
        log.info("Failed!  Shutting down on: {}", choam.params().member().getId());
        choam.stop();
        choam.params().onFailure().complete(null);
    }

    @Override
    public void resume() {
        choam.resumeCommittee();
    }

    @Override
    public void recover(HashedCertifiedBlock anchor) {
        choam.requireRecoverable(anchor); // before the committee is replaced
        choam.committeeState().setCommittee(new GenesisFormation(choam, null, log));
        log.info("Anchor discovered: {} hash: {} height: {} committee: {} on: {}", anchor.block.getBodyCase(),
                 anchor.hash, anchor.height(), choam.committeeState().getCommittee().getClass().getSimpleName(), choam.params().member().getId());
        choam.recover(anchor);
    }

    @Override
    public void regenerate() {
        choam.committeeState().getCommittee().regenerate();
    }

    @Override
    public void rotateViewKeys() {
        choam.rotateViewKeys();
    }

    /**
     * Ask the members for their chain. If there is one, and they have made no checkpoint yet, this member goes on from
     * its genesis. If they have, it joins from that. If there is none this member waits for a block, and asks again when
     * it has waited as long as before.
     */
    private void askForChain() {
        if (!asking.compareAndSet(false, true)) {
            return;
        }
        choam.askForChain().whenComplete((reports, t) -> {
            asking.set(false);
            if (!choam.controlState().isStarted() || choam.getCurrentState() != Combine.Mercantile.RECOVERING) {
                return;
            }
            var genesis = t != null ? null : reports.genesis().orElse(null);
            var member = choam.params().member().getId();
            if (genesis == null) {
                if (choam.asyncOperationState().getBootstrapRestarts() > 0) {
                    // An attempt to join a chain has been abandoned. The group may make no more blocks for a long time,
                    // so try again without waiting for one
                    choam.transitionsBootstrap(choam.lastHeard());
                    return;
                }
                log.info("No chain, or too few members answer: waiting for a block on: {}", member, t);
                awaitSynchronization();
            } else if (reports.isPastGenesis()) {
                log.info("Synchronizing from the chain of genesis: {} on: {}", genesis.hash, member);
                choam.transitionsBootstrap(genesis);
            } else if (reports.answered() + 1 >= Committee.quorumOf(choam.context().size())) {
                choam.startFrom(genesis);
            } else {
                log.info("Too few members answer: {} to tell how far the chain of genesis: {} is on: {}",
                         reports.answered(), genesis.hash, member);
                awaitSynchronization();
            }
        });
    }

    /**
     * A genesis that has come by gossip can be a forgery, or long past, so it is no block to join from. A founder finds
     * out about it with the others. Any other member asks for the chain at once.
     */
    private boolean heardGenesis(HashedCertifiedBlock block) {
        if (!block.block.hasGenesis()) {
            return false;
        }
        if (choam.isFounding()) {
            choam.heard(block);
        }
        askForChain();
        return true;
    }

    /**
     * The lowest pending block, null if there is none, or if this member has restored its chain. It then goes on from that,
     * and what has come is left for when it does
     */
    private HashedCertifiedBlock nextAnchor() {
        return choam.blockChainState().getHead().height() != null ? null : choam.blockChainState().pollPending();
    }

    private void synchronizationFailed() {
        choam.cancelSynchronization();
        if (choam.storedChain().exists()) {
            if (choam.resume()) {
                return;
            }
            if (refusedGenesis.compareAndSet(false, true)) {
                log.error(
                "The block store holds a chain, height: {}. Not taking a genesis, waiting for its committee on: {}",
                choam.currentHeight(), choam.params().member().getId());
            }
            awaitSynchronization();
            return;
        }
        askForChain();
    }
}
