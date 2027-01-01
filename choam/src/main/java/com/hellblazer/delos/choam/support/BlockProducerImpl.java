/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.BlockProducer;
import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.CheckpointManager;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.fsm.Combine;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.cryptography.Digest;
import org.joou.ULong;
import org.slf4j.Logger;

import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static com.hellblazer.delos.choam.support.HashedBlock.buildHeader;

/**
 * Implements block production for CHOAM consensus. Creates genesis, reconfiguration, checkpoint,
 * and execution blocks, and publishes them via gossip to the committee.
 * <p>
 * Thread Safety: This class is thread-safe. Gossip publication is handled by the combine
 * epidemic gossip layer which provides its own synchronization.
 *
 * @author hal.hildebrand
 */
public class BlockProducerImpl implements BlockProducer {
    private final Parameters                                     params;
    private final HashedCertifiedBlock                           view;
    private final CheckpointManager                              checkpointManager;
    private final com.hellblazer.delos.choam.membership.MembershipProvider combine;
    private final Combine.Transitions                            transitions;
    private final Logger                                         log;
    private final Function<BooleanSupplier, Block>               checkpoints;
    private final BlockStore                                     store;

    /**
     * Constructs a BlockProducerImpl with required dependencies.
     *
     * @param params              full parameters (includes runtime + genesis data)
     * @param view                the block that began the view of the committee. The blocks name this one, whatever view the
     *                            member is in meanwhile: one that catches up can be in the next view before the producer
     *                            of this one has stopped, and all members have to make the same blocks. Only the
     *                            checkpoint the view begins with comes from elsewhere, see checkpoints
     * @param checkpointManager   manager for checkpoint state
     * @param combine             membership provider for block publication via gossip
     * @param transitions         FSM transitions for error handling
     * @param log                 logger instance
     * @param checkpoints         makes the checkpoint blocks, see {@link BlockProducer#checkpoint(BooleanSupplier)}
     * @param store               the blocks of this member's chain
     */
    public BlockProducerImpl(Parameters params, HashedCertifiedBlock view,
                             CheckpointManager checkpointManager,
                             com.hellblazer.delos.choam.membership.MembershipProvider combine,
                             Combine.Transitions transitions, Logger log,
                             Function<BooleanSupplier, Block> checkpoints, BlockStore store) {
        this.params = params;
        this.view = view;
        this.checkpointManager = checkpointManager;
        this.combine = combine;
        this.transitions = transitions;
        this.log = log;
        this.checkpoints = checkpoints;
        this.store = store;
    }

    @Override
    public CertifiedBlock certified(ULong height, Digest hash) {
        return hash.equals(store.hash(height)) ? store.getCertifiedBlock(height) : null;
    }

    @Override
    public Block checkpoint(BooleanSupplier wanted) {
        return checkpoints.apply(wanted);
    }

    @Override
    public void onFailure() {
        transitions.fail();
    }

    @Override
    public Block produce(ULong height, Digest prev, Assemble assemble, HashedBlock checkpoint) {
        return Block.newBuilder()
                    .setHeader(
                    buildHeader(params.digestAlgorithm(), assemble, prev, height, checkpoint.height(),
                                checkpoint.hash, view.height(), view.hash))
                    .setAssemble(assemble)
                    .build();
    }

    @Override
    public Block produce(ULong height, Digest prev, Executions executions, HashedBlock checkpoint) {
        var block = Block.newBuilder()
                         .setHeader(
                         buildHeader(params.digestAlgorithm(), executions, prev, height, checkpoint.height(),
                                     checkpoint.hash, view.height(), view.hash))
                         .setExecutions(executions)
                         .build();
        log.trace("Produce block: {} height: {} on: {}", block.getBodyCase(), block.getHeader().getHeight(),
                  params.member().getId());
        return block;
    }

    @Override
    public void publish(Digest hash, CertifiedBlock cb, boolean beacon) {
        if (beacon) {
            log.trace("Publishing beacon: {} hash: {} height: {} certifications: {} on: {}",
                      cb.getBlock().getBodyCase(), hash, ULong.valueOf(cb.getBlock().getHeader().getHeight()),
                      cb.getCertificationsCount(), params.member().getId());
        } else {
            log.info("Publishing: {} hash: {} height: {} certifications: {} on: {}",
                     cb.getBlock().getBodyCase(), hash, ULong.valueOf(cb.getBlock().getHeader().getHeight()),
                     cb.getCertificationsCount(), params.member().getId());
        }
        combine.publish(cb, !beacon);
    }

    @Override
    public Block reconfigure(Map<Digest, Join> joining, Digest nextViewId, Digest draw,
                             HashedBlock previous, HashedBlock checkpoint) {
        var block = CHOAM.reconfigure(nextViewId, joining, draw, previous, view, params, checkpoint);
        log.trace("Produced block: {} height: {} on: {}", block.getBodyCase(), block.getHeader().getHeight(),
                  params.member().getId());
        return block;
    }
}
