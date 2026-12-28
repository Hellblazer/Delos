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

import java.time.Duration;
import java.util.List;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A node joins a running group by restoring a checkpoint. The group has executed a transaction before the checkpoint and
 * another after it, so the node ends with the group's rows only if it restores the one and replays the other.
 * <p>
 * Which block a joining node takes as its anchor depends on what gossip delivers first. Here the test queues that block
 * and the ones above it itself, before the node starts. The node takes its anchor while starting, and the members
 * ignore its gossip until it is active in their context, so no other block can take the place of the chosen one.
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

    /** The checkpoint comes with a later view, and nothing is written until then */
    @Override
    protected Duration slowestPace() {
        return Duration.ofMillis(100);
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
        transact();
        var member = choams.get(members.getLast().getId());
        var executed = member.currentHeight();
        assertTrue(executed.compareTo(checkpoint) > 0);

        var choam = choams.get(testSubject.getId());
        for (var h = anchorHeight; h.compareTo(executed) <= 0; h = h.add(1)) {
            assertTrue(choam.blockChainState().addPending(
            new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, member.getBlockStore().getCertifiedBlock(h))));
        }
        choam.start();
        ((DynamicContext<Member>) choam.context().delegate()).activate(testSubject);
        routers.get(testSubject.getId()).start();

        assertTrue(Utils.waitForCondition(DEADLINE_MS, 100, choam::active),
                   "Test subject did not become active: " + choam.logState());

        // Reaches the group's height, and holds the same rows
        members.add(testSubject);
        post();
        assertEquals(List.of(checkpoint), subjectRestored, "restored checkpoint");
        assertEquals(LongStream.rangeClosed(checkpoint.longValue() + 1, subjectApplied.getLast().longValue())
                               .mapToObj(ULong::valueOf)
                               .toList(), subjectApplied, "heights applied after the restore");
        assertTrue(subjectApplied.contains(executed), "the transaction after the checkpoint was replayed");
    }
}
