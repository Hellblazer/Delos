/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.cryptography.Digest;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/**
 * Removes the blocks that a member no longer needs after a checkpoint. There can be thousands of them, and on a slow disk
 * that takes seconds, so it is not for the thread that executes the blocks.
 *
 * @author hal.hildebrand
 */
public class OldBlocks {
    private static final Logger log = LoggerFactory.getLogger(OldBlocks.class);

    private final CheckpointManagerImpl checkpointManager;
    private final Executor              executor;
    private final BooleanSupplier       goOn;
    private final Digest                member;
    private final BlockStore            store;
    private       HashedCertifiedBlock  next;    // guarded by this. Only the newest counts, as all below it go
    private       boolean               running; // guarded by this

    /**
     * @param executor - runs the removal, one at a time
     * @param goOn     - whether to go on, asked before each step. The rest is removed after a later checkpoint
     */
    public OldBlocks(BlockStore store, CheckpointManagerImpl checkpointManager, Executor executor, BooleanSupplier goOn,
                     Digest member) {
        this.store = store;
        this.checkpointManager = checkpointManager;
        this.executor = executor;
        this.goOn = goOn;
        this.member = member;
    }

    /**
     * Collect the blocks between the preceding checkpoint and the one before it. The blocks above the preceding
     * checkpoint are retained: a joining node whose anchor is below the new checkpoint is given the preceding one to
     * bootstrap from ({@link RecoveryCoordinator#buildSyncState}), and needs every block from there up to its anchor.
     * <p>
     * A member that has not the state of the preceding checkpoint keeps them: it could not execute the chain again without.
     * They are collected with those of the first checkpoint it has the state of.
     */
    void collectBelow(HashedCertifiedBlock preceding) {
        if (preceding.height().equals(ULong.valueOf(0))) {
            return; // genesis, nothing below it
        }
        if (!checkpointManager.holds(preceding)) {
            log.warn("Keeping the blocks below checkpoint: {} height: {}, as its state is not here, on: {}",
                     preceding.hash, preceding.height(), member);
            return;
        }
        synchronized (this) {
            next = preceding;
            if (running) {
                return;
            }
            running = true;
        }
        try {
            executor.execute(this::run);
        } catch (RuntimeException | Error e) {
            synchronized (this) {
                running = false;
            }
            log.error("Cannot remove the blocks below: {} on: {}", preceding.height(), member, e);
        }
    }

    private void run() {
        while (true) {
            final HashedCertifiedBlock below;
            synchronized (this) {
                below = next;
                next = null;
                if (below == null) {
                    running = false;
                    return;
                }
            }
            try {
                remove(below);
            } catch (RuntimeException | Error e) { // the member can go on with them, and tries again after the next
                log.error("Cannot remove the blocks below: {} on: {}", below.height(), member, e);
            }
        }
    }

    private void remove(HashedCertifiedBlock preceding) {
        // The lowest first: a member that is stopped before it is through finds the rest the next time
        var ranges = new ArrayDeque<ULong[]>();
        for (HashedBlock above = preceding; above != null && above.block.hasCheckpoint(); ) {
            var below = ULong.valueOf(above.block.getHeader().getLastCheckpoint());
            ranges.push(new ULong[] { above.height(), below });
            // The block next below a checkpoint is that of its view, which is always kept. The one below that is the last
            // that is removed, and its hash goes after it
            if (below.compareTo(ULong.valueOf(2)) < 0 || !isLeft(below.subtract(2))) {
                break; // what is below that one is collected
            }
            above = store.getBlock(below);
        }
        for (var range : ranges) {
            if (!store.gcFrom(range[0], range[1], goOn)) {
                log.info("Stopped before all blocks below: {} were removed, on: {}", preceding.height(), member);
                return;
            }
        }
    }

    private boolean isLeft(ULong height) {
        return store.containsBlock(height) || store.hash(height) != null;
    }
}
