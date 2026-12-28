/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.CheckpointManager;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.cryptography.Digest;
import org.joou.ULong;
import org.slf4j.Logger;

import java.util.ArrayDeque;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Dispatches block processing based on block body type. Coordinates the execution of different
 * block types (genesis, reconfigure, assemble, executions, checkpoint) by delegating to
 * appropriate handlers.
 * <p>
 * Thread Safety: This class is thread-safe. All state access goes through holder classes that
 * provide their own synchronization guarantees. Callbacks are assumed to be thread-safe.
 *
 * @author hal.hildebrand
 */
public class BlockDispatcher {
    private final CommitteeStateHolder                committeeState;
    private final BlockChainStateHolder               blockChainState;
    private final Parameters.RuntimeParameters        params;
    private final CheckpointManager                   checkpointManager;
    private final BlockStore                          store;
    private final Logger                              log;
    private final Runnable                            cancelSynchronizationCallback;
    private final Runnable                            cancelBootstrapCallback;
    private final BiConsumer<HashedBlock, List<Transaction>> genesisInitializationCallback;
    private final BiConsumer<Digest, Reconfigure>     reconfigureCallback;
    private final Consumer<List<Transaction>>         executeCallback;
    private final Runnable                            failureCallback;

    /**
     * Constructs a BlockDispatcher with required dependencies and callbacks.
     *
     * @param committeeState                  holder for current committee
     * @param blockChainState                 holder for blockchain head/view state
     * @param params                          runtime parameters (member ID, processor)
     * @param checkpointManager               manager for checkpoint state
     * @param store                           block storage for garbage collection
     * @param log                             logger instance
     * @param cancelSynchronizationCallback   callback to cancel synchronization
     * @param cancelBootstrapCallback         callback to cancel bootstrap
     * @param genesisInitializationCallback   callback to initialize genesis block
     * @param reconfigureCallback             callback to reconfigure view
     * @param executeCallback                 callback to execute transactions
     * @param failureCallback                 callback to stop the member, whose processor cannot go on
     */
    public BlockDispatcher(CommitteeStateHolder committeeState, BlockChainStateHolder blockChainState,
                           Parameters.RuntimeParameters params, CheckpointManager checkpointManager,
                           BlockStore store, Logger log, Runnable cancelSynchronizationCallback,
                           Runnable cancelBootstrapCallback,
                           BiConsumer<HashedBlock, List<Transaction>> genesisInitializationCallback,
                           BiConsumer<Digest, Reconfigure> reconfigureCallback,
                           Consumer<List<Transaction>> executeCallback, Runnable failureCallback) {
        this.committeeState = committeeState;
        this.blockChainState = blockChainState;
        this.params = params;
        this.checkpointManager = checkpointManager;
        this.store = store;
        this.log = log;
        this.cancelSynchronizationCallback = cancelSynchronizationCallback;
        this.cancelBootstrapCallback = cancelBootstrapCallback;
        this.genesisInitializationCallback = genesisInitializationCallback;
        this.reconfigureCallback = reconfigureCallback;
        this.executeCallback = executeCallback;
        this.failureCallback = failureCallback;
    }

    /** A processor that cannot begin or end a block has not the state of the chain, and must be given no other block */
    private void begin(HashedCertifiedBlock h) {
        try {
            params.processor().beginBlock(h.height(), h.hash);
        } catch (Throwable t) {
            log.error("Cannot begin block: {} hash: {} height: {} on: {}", h.block.getBodyCase(), h.hash, h.height(),
                      params.member().getId(), t);
            failureCallback.run();
            throw t;
        }
    }

    private void end(HashedCertifiedBlock h) {
        try {
            params.processor().endBlock(h.height(), h.hash);
        } catch (Throwable t) {
            log.error("Cannot end block: {} hash: {} height: {} on: {}", h.block.getBodyCase(), h.hash, h.height(),
                      params.member().getId(), t);
            failureCallback.run();
            throw t;
        }
    }

    /**
     * Processes the current head block by dispatching to the appropriate handler based on block type.
     * Coordinates begin/end block callbacks with the state processor.
     */
    public void processBlock() {
        final var c = committeeState.getCommittee();
        final HashedCertifiedBlock h = blockChainState.getHead();
        log.info("Begin block: {} hash: {} height: {} committee: {} on: {}", h.block.getBodyCase(), h.hash, h.height(),
                 c.getClass().getSimpleName(), params.member().getId());
        switch (h.block.getBodyCase()) {
        case RECONFIGURE: {
            begin(h);
            reconfigureCallback.accept(h.hash, h.block.getReconfigure());
            break;
        }
        case GENESIS: {
            cancelSynchronizationCallback.run();
            cancelBootstrapCallback.run();
            genesisInitializationCallback.accept(h, h.block.getGenesis().getInitializeList());
            reconfigureCallback.accept(h.hash, h.block.getGenesis().getInitialView());
            break;
        }
        case ASSEMBLE: {
            begin(h);
            c.assemble(h.block.getAssemble());
            break;
        }
        case EXECUTIONS: {
            begin(h);
            executeCallback.accept(h.block.getExecutions().getExecutionsList());
            break;
        }
        case CHECKPOINT: {
            // before the block begins, as its state is that after the block before it
            ((CheckpointManagerImpl) checkpointManager).hold(h);
            begin(h);
            var preceding = checkpointManager.currentCheckpoint();
            ((CheckpointManagerImpl) checkpointManager).updateCheckpoint(h);
            collectBelow(preceding);
        }
        default:
            break;
        }
        end(h);
        log.info("End block: {} hash: {} height: {} on: {}", h.block.getBodyCase(), h.hash, h.height(),
                 params.member().getId());
    }

    /**
     * Collect the blocks between the preceding checkpoint and the one before it. The blocks above the preceding
     * checkpoint are retained: a joining node whose anchor is below the new checkpoint is given the preceding one to
     * bootstrap from ({@link RecoveryCoordinator#buildSyncState}), and needs every block from there up to its anchor.
     * <p>
     * A member that has not the state of the preceding checkpoint keeps them: it could not execute the chain again without.
     * They are collected with those of the first checkpoint it has the state of.
     */
    private void collectBelow(HashedCertifiedBlock preceding) {
        if (preceding.height().equals(ULong.valueOf(0))) {
            return; // genesis, nothing below it
        }
        if (!((CheckpointManagerImpl) checkpointManager).holds(preceding)) {
            log.warn("Keeping the blocks below checkpoint: {} height: {}, as its state is not here, on: {}",
                     preceding.hash, preceding.height(), params.member().getId());
            return;
        }
        // The lowest first: a member that is stopped before it is through finds the rest the next time
        var ranges = new ArrayDeque<ULong[]>();
        for (HashedBlock above = preceding; above != null && above.block.hasCheckpoint(); ) {
            var below = ULong.valueOf(above.block.getHeader().getLastCheckpoint());
            ranges.push(new ULong[] { above.height(), below });
            // The block next below a checkpoint is that of its view, which is always kept
            if (below.compareTo(ULong.valueOf(2)) < 0 || !store.containsBlock(below.subtract(2))) {
                break; // what is below that one is collected
            }
            above = store.getBlock(below);
        }
        ranges.forEach(range -> store.gcFrom(range[0], range[1]));
    }
}
