/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.CheckpointManager;
import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.joou.ULong;
import org.slf4j.Logger;

import java.util.function.BiFunction;


/**
 * Restores CHOAM state from persistent storage. Rebuilds the blockchain state, checkpoint state,
 * and committee state from the last committed blocks in the block store.
 * <p>
 * Thread Safety: This class is thread-safe. All state modifications go through holder classes that
 * provide their own synchronization guarantees.
 *
 * @author hal.hildebrand
 */
public class StateRestorer {
    private final BlockStore                                      store;
    private final BlockChainStateHolder                           blockChainState;
    private final CheckpointManager                               checkpointManager;
    private final CommitteeStateHolder                            committeeState;
    private final Parameters.RuntimeParameters                    params;
    private final Logger                                          log;
    private final DigestAlgorithm                                 digestAlgorithm;
    private final BiFunction<Reconfigure, Logger, Committee>      committeeSynchronizerFactory;

    /**
     * Constructs a StateRestorer with required dependencies.
     *
     * @param store                          block storage
     * @param blockChainState                holder for blockchain head/view/genesis state
     * @param checkpointManager              manager for checkpoint state
     * @param committeeState                 holder for current committee
     * @param params                         runtime parameters (member ID, context)
     * @param log                            logger instance
     * @param digestAlgorithm                digest algorithm for hashing blocks
     * @param committeeSynchronizerFactory   factory to create CommitteeSynchronizer from reconfigure and validators
     */
    public StateRestorer(BlockStore store, BlockChainStateHolder blockChainState,
                         CheckpointManager checkpointManager, CommitteeStateHolder committeeState,
                         Parameters.RuntimeParameters params, Logger log, DigestAlgorithm digestAlgorithm,
                         BiFunction<Reconfigure, Logger, Committee> committeeSynchronizerFactory) {
        this.store = store;
        this.blockChainState = blockChainState;
        this.checkpointManager = checkpointManager;
        this.committeeState = committeeState;
        this.params = params;
        this.log = log;
        this.digestAlgorithm = digestAlgorithm;
        this.committeeSynchronizerFactory = committeeSynchronizerFactory;
    }

    /**
     * Rebuilds the genesis, head, view and committee state on the checkpoint this node has just restored. The caller
     * names that checkpoint because the store cannot: its last block is the anchor, and the members may have answered
     * with an earlier checkpoint than the one the anchor is, or names.
     *
     * @param restored the checkpoint whose state was restored
     * @throws IllegalStateException if the store lacks the genesis block or the view of the checkpoint
     */
    public void restore(HashedCertifiedBlock restored) throws IllegalStateException {
        var genesis = required(ULong.valueOf(0), "genesis", restored);
        var view = required(ULong.valueOf(restored.block.getHeader().getLastReconfig()), "view", restored);
        Reconfigure reconfigure = view.block.hasGenesis() ? view.block.getGenesis().getInitialView()
                                                          : view.block.getReconfigure();
        var committee = committeeSynchronizerFactory.apply(reconfigure, log);

        blockChainState.setGenesis(genesis);
        blockChainState.setHead(restored);
        blockChainState.setView(view);
        ((CheckpointManagerImpl) checkpointManager).updateCheckpoint(restored);
        committeeState.setCommittee(committee);
        log.info("Restored to: {} height: {} view: {} committee: {} on: {}", restored.hash, restored.height(),
                 new Digest(reconfigure.getId()), committee.getClass().getSimpleName(), params.member().getId());
    }

    private HashedCertifiedBlock required(ULong height, String role, HashedCertifiedBlock restored) {
        var block = store.getCertifiedBlock(height);
        if (block == null) {
            throw new IllegalStateException(
            "Cannot restore checkpoint: %s height: %s, missing its %s block: %s on: %s".formatted(restored.hash,
                                                                                                  restored.height(),
                                                                                                  role, height,
                                                                                                  params.member()
                                                                                                        .getId()));
        }
        return new HashedCertifiedBlock(digestAlgorithm, block);
    }
}
