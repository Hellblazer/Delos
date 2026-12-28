/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.TransactionExecutor;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.HexBloom;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.MockMember;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;

import static com.hellblazer.delos.cryptography.QualifiedBase64.publicKey;

/**
 * The chain a member finds in its own block store when it starts.
 * <p>
 * A block is stored before it is executed, so the store can be ahead of the executor by the time a member stops or is
 * killed. {@link #restore()} executes what the executor lacks and leaves the member at the last block it has, with the
 * genesis, view and checkpoint of that block. It does not make the member part of a committee.
 *
 * @author hal.hildebrand
 */
public class StoredChain {
    /**
     * The {@link TransactionExecutor.Executed#transaction()} of an executor whose state cannot be gone on with, such as
     * one that was not closed cleanly. The chain is executed again, from the last checkpoint or the genesis, but only if
     * the store has every block from there to its last one. Otherwise {@link #restore()} refuses before it has asked
     * anything of the executor, which keeps the state it has.
     */
    public static final int REBUILD = Integer.MIN_VALUE;

    private static final Logger log = LoggerFactory.getLogger(StoredChain.class);

    private final BlockChainStateHolder blockChainState;
    private final CheckpointManagerImpl checkpointManager;
    private final DigestAlgorithm       digestAlgorithm;
    private final Digest                member;
    private final TransactionExecutor   processor;
    private final BlockStore            store;

    public StoredChain(BlockStore store, TransactionExecutor processor, CheckpointManagerImpl checkpointManager,
                       BlockChainStateHolder blockChainState, DigestAlgorithm digestAlgorithm, Digest member) {
        this.store = store;
        this.processor = processor;
        this.checkpointManager = checkpointManager;
        this.blockChainState = blockChainState;
        this.digestAlgorithm = digestAlgorithm;
        this.member = member;
    }

    /**
     * Whether the store holds any block. A member that has one belongs to an existing chain and must not form a genesis,
     * even when the store does not suffice to restore from.
     */
    public boolean exists() {
        return store.getLastBlock() != null;
    }

    /**
     * Whether the block is one this member already has, or one of another chain at a height this member already has. Such
     * a block is nothing to synchronize from.
     */
    public boolean isPast(HashedCertifiedBlock block) {
        var head = blockChainState.getHead();
        if (head == null || head.height() == null || block.height().compareTo(head.height()) > 0) {
            return false;
        }
        var hash = store.hash(block.height());
        if (hash != null && !hash.equals(block.hash)) {
            log.error("Refusing block of another chain: {} hash: {} height: {}, stored: {} on: {}",
                      block.block.getBodyCase(), block.hash, block.height(), hash, member);
        }
        return true;
    }

    /**
     * Restore this member to the last block it has. What a join had fetched when the member stopped is not validated, and
     * is discarded.
     *
     * @return false if there is no chain to restore: the store is empty, or a join that did not complete left blocks
     * without their genesis
     * @throws IllegalStateException if there is a chain, and the store and the executor do not agree on it or do not
     *                               suffice to restore it
     */
    public boolean restore() throws IllegalStateException {
        var executed = processor.lastExecuted();
        if (executed == null && store.isJoining()) {
            // the state is handed over after the join has ended, so there is nothing here that was applied
            log.warn("Stopped while joining, discarding what was fetched on: {}", member);
            store.clear();
            store.setJoining(false);
        }
        if (!exists()) {
            if (executed != null) {
                throw failure("the state is of block: %s height: %s, and the block store is empty", executed.block(),
                              executed.height());
            }
            return false;
        }
        var genesis = block(ULong.valueOf(0));
        if (genesis == null) {
            if (executed != null) {
                throw failure("the state is of block: %s height: %s, and the block store has no genesis",
                              executed.block(), executed.height());
            }
            log.warn("The block store has blocks to height: {} without a genesis, not restoring on: {}",
                     store.getLastBlock().height(), member);
            return false;
        }

        var head = executed == null ? rebuild(genesis, false)
                                    : executed.transaction() == REBUILD ? rebuild(genesis, true) : resume(executed);
        var view = genesis.hash.equals(head.hash) || head.block.hasReconfigure() ? head : required(
        ULong.valueOf(head.block.getHeader().getLastReconfig()), "view");
        for (var next = block(head.height().add(1)); next != null; next = block(head.height().add(1))) {
            verify(next, head, view);
            execute(next);
            head = next;
            if (head.block.hasReconfigure()) {
                view = head;
            }
        }

        var checkpoint = genesis.hash.equals(head.hash) || head.block.hasCheckpoint() ? head : required(
        ULong.valueOf(head.block.getHeader().getLastCheckpoint()), "checkpoint");
        blockChainState.setGenesis(genesis);
        blockChainState.setView(view);
        blockChainState.setHead(head);
        checkpointManager.updateCheckpoint(checkpoint);
        // Members that join are given the state of the last one. If it is not here, this member needs the one before it
        for (var c = checkpoint; c != null && c.block.hasCheckpoint(); c = block(
        ULong.valueOf(c.block.getHeader().getLastCheckpoint()))) {
            var state = stored(c);
            if (state != null) {
                checkpointManager.cacheCheckpoint(c.height(), state);
                store.removeCheckpointsBefore(c.height()); // each is the whole state, and nothing starts from them
                break;
            }
        }
        log.info("Restored from store: {} hash: {} height: {} genesis: {} view: {} checkpoint: {} on: {}",
                 head.block.getBodyCase(), head.hash, head.height(), genesis.hash, view.height(), checkpoint.height(),
                 member);
        return true;
    }

    private HashedCertifiedBlock block(ULong height) {
        var block = store.getCertifiedBlock(height);
        if (block == null) {
            return null;
        }
        // The hash and the certifications are of the header only
        if (!HashedBlock.hasOwnBody(block.getBlock(), digestAlgorithm)) {
            throw failure("the block at height: %s has a body which is not its own", height);
        }
        return new HashedCertifiedBlock(digestAlgorithm, block);
    }

    private void execute(HashedCertifiedBlock next) {
        log.info("Executing stored block: {} hash: {} height: {} on: {}", next.block.getBodyCase(), next.hash,
                 next.height(), member);
        processor.beginBlock(next.height(), next.hash);
        var transactions = next.block.getExecutions().getExecutionsList();
        for (int i = 0; i < transactions.size(); i++) {
            var transaction = transactions.get(i);
            var hash = BlockBuilders.hashOf(transaction, digestAlgorithm);
            try {
                processor.execute(i, hash, transaction, null);
            } catch (Throwable t) {
                // as when the block was accepted: a failed transaction does not stop the block
                log.error("Exception processing transaction: {} block: {} height: {} on: {}", hash, next.hash,
                          next.height(), member, t);
            }
        }
        processor.endBlock(next.height(), next.hash);
    }

    private IllegalStateException failure(String reason, Object... arguments) {
        return new IllegalStateException(
        "Cannot restore from the stores of: %s: ".formatted(member) + reason.formatted(arguments));
    }

    /**
     * The executor has no state, or one to replace: start it at the last checkpoint this member has the state of, or at
     * the genesis
     */
    private HashedCertifiedBlock rebuild(HashedCertifiedBlock genesis, boolean replaces) {
        var last = store.getLastBlock();
        var checkpoint = last.block.hasCheckpoint() ? last : block(
        ULong.valueOf(last.block.getHeader().getLastCheckpoint()));
        while (checkpoint != null && checkpoint.block.hasCheckpoint()) {
            var state = stored(checkpoint);
            if (state != null) {
                if (replaces) {
                    requireBlocks(checkpoint, last);
                } else {
                    warnOfMissing(checkpoint, last);
                }
                log.info("Executing the chain from checkpoint: {} height: {} on: {}", checkpoint.hash,
                         checkpoint.height(), member);
                checkpointManager.restoreFromCheckpoint(checkpoint, state);
                return checkpoint;
            }
            checkpoint = block(ULong.valueOf(checkpoint.block.getHeader().getLastCheckpoint()));
        }
        if (genesis.hash.equals(last.hash) || store.containsBlock(ULong.valueOf(1))) {
            if (replaces) {
                requireBlocks(genesis, last);
            } else {
                warnOfMissing(genesis, last);
            }
            log.info("Executing the chain from genesis: {} on: {}", genesis.hash, member);
            processor.genesis(genesis.hash, genesis.block.getGenesis().getInitializeList());
            return genesis;
        }
        throw failure("there is no state to go on with, and neither the state of a checkpoint nor the blocks from the genesis");
    }

    /**
     * The view of the start, and every block after it: without them the chain cannot be executed again to where it was
     */
    private void requireBlocks(HashedCertifiedBlock start, HashedCertifiedBlock last) {
        if (!start.block.hasGenesis() && !start.block.hasReconfigure()) {
            required(ULong.valueOf(start.block.getHeader().getLastReconfig()), "view");
        }
        var missing = firstMissing(start, last);
        if (missing != null) {
            throw failure(
            "the state cannot be gone on with, and the chain cannot be executed again: the block at height: %s is missing",
            missing);
        }
    }

    /** A join that was cut short leaves such a gap. The member starts below it, and gets the rest from the others */
    private void warnOfMissing(HashedCertifiedBlock start, HashedCertifiedBlock last) {
        var missing = firstMissing(start, last);
        if (missing != null) {
            log.warn("The block at height: {} is missing, the last stored is at: {}. Starting below the gap on: {}",
                     missing, last.height(), member);
        }
    }

    private ULong firstMissing(HashedCertifiedBlock start, HashedCertifiedBlock last) {
        for (var height = start.height().add(1); height.compareTo(last.height()) <= 0; height = height.add(1)) {
            if (!store.containsBlock(height)) {
                return height;
            }
        }
        return null;
    }

    private HashedCertifiedBlock required(ULong height, String role) {
        var block = block(height);
        if (block == null) {
            throw failure("the %s block is missing, height: %s", role, height);
        }
        return block;
    }

    /** The last block that is executed in full */
    private HashedCertifiedBlock resume(TransactionExecutor.Executed executed) {
        var block = block(executed.height());
        if (block == null || !block.hash.equals(executed.block())) {
            throw failure("the state is of block: %s height: %s, and the block store has: %s", executed.block(),
                          executed.height(), block == null ? "none" : block.hash);
        }
        var transactions = block.block.hasGenesis() ? block.block.getGenesis().getInitializeCount()
                                                    : block.block.getExecutions().getExecutionsCount();
        if (executed.transaction() == transactions - 1) {
            return block;
        }
        if (executed.transaction() < 0 && !block.block.hasGenesis()) {
            return required(executed.height().subtract(1), "previous");
        }
        // What the transactions already executed drew from the random sequence of the block is lost
        throw failure(
        "the state has: %s of the: %s transactions of block: %s height: %s. Start with no state to execute the stored chain again",
        executed.transaction() + 1, transactions, block.hash, block.height());
    }

    /** The state of the checkpoint, null if this member does not have all of it */
    private CheckpointState stored(HashedCertifiedBlock checkpoint) {
        if (!checkpoint.block.hasCheckpoint()) {
            return null;
        }
        var body = checkpoint.block.getCheckpoint();
        var segments = store.createCheckpoint(checkpoint.height());
        if (segments.size() != body.getCount()) {
            return null;
        }
        var state = new CheckpointState(body, segments);
        return state.validate(HexBloom.from(body.getCrown()),
                              Digest.from(checkpoint.block.getHeader().getLastCheckpointHash())) ? state : null;
    }

    /**
     * An incomplete join leaves blocks that this member has not checked. The members of the view are known here only by
     * what the view block says of them: the membership view is not established when a member starts.
     */
    private void verify(HashedCertifiedBlock next, HashedCertifiedBlock previous, HashedCertifiedBlock view) {
        if (!previous.hash.equals(next.getPrevious())) {
            throw failure("block: %s height: %s does not follow: %s", next.hash, next.height(), previous.hash);
        }
        Reconfigure reconfigure = view.block.hasGenesis() ? view.block.getGenesis().getInitialView()
                                                          : view.block.getReconfigure();
        var valid = certifications(next, reconfigure, member);
        var tolerance = Committee.toleranceOf(reconfigure.getJoinsCount());
        if (valid <= tolerance) {
            throw failure("block: %s height: %s has: %s valid certifications, more than: %s required", next.hash,
                          next.height(), valid, tolerance);
        }
    }

    /** @return how many members of the committee have certified the block. More than its tolerance are needed */
    public static int certifications(HashedCertifiedBlock block, Reconfigure reconfigure, Digest member) {
        var validators = new HashMap<Member, Verifier>();
        for (var join : reconfigure.getJoinsList()) {
            var validator = join.getMember().getVm();
            if (validator.hasConsensusKey()) {
                validators.put(new MockMember(Digest.from(validator.getId())),
                               new DefaultVerifier(publicKey(validator.getConsensusKey())));
            }
        }
        // Counted as when the block was accepted: it can have been stored with certifications that are malformed
        return new BatchVerificationHelper().verifyCertifications(
        block.block.getHeader().toByteString().toByteArray(), block.certifiedBlock.getCertificationsList(), validators,
        member);
    }
}
