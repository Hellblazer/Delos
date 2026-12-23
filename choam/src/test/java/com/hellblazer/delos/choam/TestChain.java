/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.BlockStore;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.List;
import java.util.function.Function;

/**
 * @author hal.hildebrand
 */
public class TestChain {

    private final BlockStore                            store;
    private final Reconfigure                           view;
    private final Function<Header, List<Certification>> certify;
    private       HashedCertifiedBlock anchor;
    private       HashedCertifiedBlock checkpoint;
    private       HashedCertifiedBlock genesis;
    private       HashedCertifiedBlock lastBlock;
    private       HashedCertifiedBlock lastView;
    private       HashedCertifiedBlock synchronizeCheckpoint;
    private       HashedCertifiedBlock synchronizeView;

    public TestChain(BlockStore store) {
        this(store, Reconfigure.getDefaultInstance(), _ -> List.of());
    }

    /**
     * A chain whose view blocks seat the supplied view and whose blocks carry the supplied certifications, so that a
     * node which synchronizes from it can validate and apply it
     */
    public TestChain(BlockStore store, Reconfigure view, Function<Header, List<Certification>> certify) {
        this.store = store;
        this.view = view;
        this.certify = certify;
    }

    /** A checkpoint of the supplied state, in segments of the supplied size */
    public TestChain checkpoint(File state, int segmentSize) {
        checkpoint = lastBlock = checkpointBlock(state, segmentSize);
        return this;
    }

    public TestChain anchor() {
        anchor = lastBlock;
        LoggerFactory.getLogger(TestChain.class).debug("Anchor: {}", lastBlock.hash);
        return this;
    }

    public TestChain checkpoint() {
        checkpoint = lastBlock = checkpointBlock();
        return this;
    }

    public TestChain genesis() {
        genesis = certified(Block.newBuilder()
                                 .setHeader(Header.newBuilder()
                                                  .setHeight(0)
                                                  .setLastCheckpoint(-1)
                                                  .setLastReconfig(-1))
                                 .setGenesis(Genesis.newBuilder().setInitialView(view))
                                 .build());
        store.put(genesis);
        lastBlock = lastView = checkpoint = genesis;
        return this;
    }

    public HashedCertifiedBlock getAnchor() {
        return anchor;
    }

    public HashedCertifiedBlock getGenesis() {
        return genesis;
    }

    public HashedCertifiedBlock getLastBlock() {
        return lastBlock;
    }

    public HashedCertifiedBlock getSynchronizeCheckpoint() {
        return synchronizeCheckpoint;
    }

    public HashedCertifiedBlock getSynchronizeView() {
        return synchronizeView;
    }

    public TestChain synchronizeCheckpoint() {
        synchronizeCheckpoint = checkpoint = lastBlock = checkpointBlock();
        return this;
    }

    public TestChain synchronizeView() {
        synchronizeView = lastView = lastBlock = reconfigureBlock();
        return this;
    }

    public TestChain userBlocks(int count) {
        for (int i = 0; i < count; i++) {
            lastBlock = userBlock();
        }
        return this;
    }

    public TestChain viewChange() {
        lastView = lastBlock = reconfigureBlock();
        return this;
    }

    private HashedCertifiedBlock certified(Block block) {
        return new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder()
                                                                               .setBlock(block)
                                                                               .addAllCertifications(
                                                                               certify.apply(block.getHeader()))
                                                                               .build());
    }

    private Header.Builder header() {
        return Header.newBuilder()
                     .setLastCheckpoint(checkpoint.height().longValue())
                     .setLastCheckpointHash(checkpoint.hash.toDigeste())
                     .setLastReconfig(lastView.height().longValue())
                     .setLastReconfigHash(lastView.hash.toDigeste())
                     .setHeight(lastBlock.height().add(1).longValue())
                     .setPrevious(lastBlock.hash.toDigeste());
    }

    private HashedCertifiedBlock append(Block block) {
        lastBlock = certified(block);
        store.put(lastBlock);
        return lastBlock;
    }

    private HashedCertifiedBlock checkpointBlock() {
        return checkpointBlock(null, 1);
    }

    private HashedCertifiedBlock checkpointBlock(File state, int segmentSize) {
        append(Block.newBuilder()
                    .setHeader(header())
                    .setCheckpoint(CHOAM.checkpoint(DigestAlgorithm.DEFAULT, state, segmentSize, checkpoint.hash, 2,
                                                    DigestAlgorithm.DEFAULT.getOrigin()))
                    .build());
        LoggerFactory.getLogger(TestChain.class).debug("Checkpoint: {}", lastBlock.hash);
        return lastBlock;
    }

    private HashedCertifiedBlock reconfigureBlock() {
        append(Block.newBuilder().setHeader(header()).setReconfigure(view).build());
        LoggerFactory.getLogger(TestChain.class).debug("Reconfigure: {}", lastBlock.hash);
        return lastBlock;
    }

    private HashedCertifiedBlock userBlock() {
        append(Block.newBuilder().setHeader(header()).setExecutions(Executions.getDefaultInstance()).build());
        LoggerFactory.getLogger(TestChain.class).debug("Executions: {}", lastBlock.hash);
        return lastBlock;
    }
}
