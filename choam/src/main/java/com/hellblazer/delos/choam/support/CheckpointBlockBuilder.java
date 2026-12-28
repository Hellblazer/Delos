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
import com.hellblazer.delos.choam.fsm.Combine;
import com.hellblazer.delos.choam.fsm.Combine.Mercantile;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.Checkpoint;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.joou.ULong;
import org.slf4j.Logger;

import java.io.File;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static com.hellblazer.delos.choam.support.HashedBlock.buildHeader;

/**
 * Builds checkpoint blocks for CHOAM consensus. Creates checkpoint metadata from state snapshots
 * and assembles checkpoint blocks with proper headers and linkage.
 * <p>
 * Thread Safety: This class is thread-safe. All state access goes through holder classes that
 * provide their own synchronization guarantees.
 *
 * @author hal.hildebrand
 */
public class CheckpointBlockBuilder {
    private static final Duration WAIT = Duration.ofMillis(50); // between looks at whether it is the turn of a checkpoint

    private final Parameters.RuntimeParameters params;
    private final BlockChainStateHolder        blockChainState;
    private final CheckpointManager            checkpointManager;
    private final Combine.Transitions          transitions;
    private final Logger                       log;
    private final DigestAlgorithm              digestAlgorithm;

    /**
     * Constructs a CheckpointBlockBuilder with required dependencies.
     *
     * @param params            runtime parameters (member ID, checkpointer function)
     * @param blockChainState   holder for blockchain head/view state
     * @param checkpointManager manager for checkpoint state
     * @param transitions       FSM transitions for checkpoint lifecycle
     * @param log               logger instance
     * @param digestAlgorithm   digest algorithm for hashing blocks
     */
    public CheckpointBlockBuilder(Parameters.RuntimeParameters params, BlockChainStateHolder blockChainState,
                                  CheckpointManager checkpointManager, Combine.Transitions transitions, Logger log,
                                  DigestAlgorithm digestAlgorithm) {
        this.params = params;
        this.blockChainState = blockChainState;
        this.checkpointManager = checkpointManager;
        this.transitions = transitions;
        this.log = log;
        this.digestAlgorithm = digestAlgorithm;
    }

    /**
     * Creates a checkpoint block from the current state. Triggers the checkpointer to create a
     * state snapshot, builds checkpoint metadata, and assembles a checkpoint block with proper
     * header linkage.
     * <p>
     * A member makes one checkpoint at a time, and only while it is operational. Views go on while it makes one, so another
     * can be asked for meanwhile. That waits for its turn, on the thread that asks.
     *
     * @param wanted whether the checkpoint is still needed. It is not waited for any longer than that
     * @return the checkpoint block, or null if it is no longer wanted, or cannot be made and the member has failed
     */
    public Block createCheckpoint(BooleanSupplier wanted) {
        if (!begin(wanted)) {
            return null;
        }
        final Block block;
        try {
            block = build();
        } catch (RuntimeException | Error e) {
            log.error("Cannot create checkpoint on: {}", params.member().getId(), e);
            transitions.fail();
            return null;
        }
        if (block == null) {
            transitions.fail();
            return null;
        }
        transitions.finishCheckpoint();
        return block;
    }

    /** @return false if the checkpoint is not wanted any more, or the member has failed */
    private boolean begin(BooleanSupplier wanted) {
        var waited = false;
        var interrupted = false;
        try {
            while (wanted.getAsBoolean()) {
                var state = beginIfOperational();
                if (state == Mercantile.OPERATIONAL) {
                    return true;
                }
                if (state == Mercantile.PROTOCOL_FAILURE) {
                    return false;
                }
                if (!waited) {
                    waited = true;
                    log.info("Waiting to create a checkpoint while: {} on: {}", state, params.member().getId());
                }
                try {
                    Thread.sleep(WAIT);
                } catch (InterruptedException e) {
                    interrupted = true; // whoever wants the checkpoint says when it is not wanted any more
                }
            }
            return false;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** No transition between finding this member operational and leaving that state */
    private Combine.Transitions beginIfOperational() {
        var found = new AtomicReference<Combine.Transitions>();
        transitions.fsm().synchonizeOnState(() -> {
            found.set(transitions.fsm().getCurrentState());
            if (found.get() == Mercantile.OPERATIONAL) {
                transitions.beginCheckpoint();
            }
        });
        return found.get();
    }

    private Block build() {
        HashedBlock lb = blockChainState.getHead();
        File state = params.checkpointer().apply(lb.height());
        if (state == null) {
            log.error("Cannot create checkpoint on: {}", params.member().getId());
            return null;
        }
        final HashedBlock c = checkpointManager.currentCheckpoint();
        final ULong newHeight = lb.height().add(1);

        // Use consolidated checkpoint manager for creation and caching
        Checkpoint cp = checkpointManager.createCheckpointAndGet(newHeight, state);
        if (cp == null) {
            return null;
        }

        final HashedCertifiedBlock v = blockChainState.getView();
        final Block block = Block.newBuilder()
                                 .setHeader(
                                 buildHeader(digestAlgorithm, cp, lb.hash, newHeight, c.height(),
                                             c.hash, v.height(), v.hash))
                                 .setCheckpoint(cp)
                                 .build();

        HashedBlock hb = new HashedBlock(digestAlgorithm, block);
        log.info("Created checkpoint: {} height: {} on: {}", hb.hash, hb.height(), params.member().getId());
        return block;
    }
}
