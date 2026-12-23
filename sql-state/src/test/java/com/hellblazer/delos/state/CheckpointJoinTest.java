/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A node joins a running group by restoring a checkpoint. Every member has accepted the checkpoint before the node
 * starts, and the checkpoint is later than the transaction the group executed, so the node can only have the effect of
 * that transaction from the checkpoint.
 * <p>
 * Which block a joining node takes as its anchor depends on what gossip delivers first. Here the test queues that block
 * itself, before the node starts. The node takes its anchor while starting, and the members ignore its gossip until it
 * is active in their context, so no other block can take the place of the chosen one.
 *
 * @author hal.hildebrand
 */
public class CheckpointJoinTest extends AbstractLifecycleTest {

    private static final int DEADLINE_MS = 60_000;

    /** The anchor is a block after the checkpoint */
    @Test
    public void anchoredAfterCheckpoint() throws Exception {
        pre();
        var checkpoint = awaitCheckpoint();
        joinAt(checkpoint, checkpoint.add(1));
    }

    /** The anchor is the checkpoint block, the oldest block that gossip still held when the node started */
    @Test
    public void anchoredOnCheckpoint() throws Exception {
        pre();
        var checkpoint = awaitCheckpoint();
        joinAt(checkpoint, checkpoint);
    }

    @Override
    protected int checkpointBlockSize() {
        return 3;
    }

    @Override
    protected byte disc() {
        return 1;
    }

    /** Wait for every member to accept the same checkpoint, later than the transactions executed so far */
    private ULong awaitCheckpoint() {
        var executed = choams.get(members.getLast().getId()).currentHeight();
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> {
            var heights = members.stream()
                                 .map(m -> choams.get(m.getId()).getCheckpointManager().currentCheckpoint().height())
                                 .distinct()
                                 .toList();
            return heights.size() == 1 && heights.getFirst().compareTo(executed) > 0;
        }), "No checkpoint accepted after: " + executed);
        return choams.get(members.getFirst().getId()).getCheckpointManager().currentCheckpoint().height();
    }

    private void joinAt(ULong checkpoint, ULong anchorHeight) throws Exception {
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> members.stream()
                                                                       .map(m -> choams.get(m.getId()).currentHeight())
                                                                       .allMatch(h -> h.compareTo(anchorHeight) >= 0)),
                   "Group did not reach: " + anchorHeight);
        var anchor = new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, choams.get(members.getFirst().getId())
                                                                             .getBlockStore()
                                                                             .getCertifiedBlock(anchorHeight));
        var choam = choams.get(testSubject.getId());
        assertTrue(choam.blockChainState().addPending(anchor));
        choam.start();
        ((DynamicContext<Member>) choam.context().delegate()).activate(testSubject);
        routers.get(testSubject.getId()).start();

        assertTrue(Utils.waitForCondition(DEADLINE_MS, 100, choam::active),
                   "Test subject did not become active: " + choam.logState());
        assertEquals(checkpoint, subjectRestored.get(), "restored checkpoint");
        assertEquals(checkpoint.add(1), subjectFirstBlock.get(), "first block processed after the restore");

        // Reaches the group's height, and holds the same rows
        members.add(testSubject);
        post();
    }
}
