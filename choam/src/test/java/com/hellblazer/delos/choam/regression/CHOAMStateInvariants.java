/*
 * Copyright (c) 2026, Delos Inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.regression;

import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.cryptography.Digest;
import org.joou.ULong;

import static org.junit.jupiter.api.Assertions.*;

/** Checks for running replicas after the cluster has activated. */
public final class CHOAMStateInvariants {
    private CHOAMStateInvariants() {}

    public record Snapshot(Digest member, Digest genesisHash, ULong headHeight) {
        public void assertFollows(Snapshot previous) {
            assertEquals(previous.member, member, "Snapshots must refer to the same member");
            assertEquals(previous.genesisHash, genesisHash, "Genesis changed on " + member);
            assertTrue(headHeight.compareTo(previous.headHeight) >= 0,
                       () -> "Head regressed on " + member + " from " + previous.headHeight + " to " + headHeight);
        }
    }

    public static Snapshot assertAllInvariants(CHOAM choam) {
        var member = choam.getId();
        assertTrue(choam.controlState().isStarted(), "Coordinator stopped on " + member);

        var chain = choam.blockChainState();
        var lock = chain.headLock.readLock();
        lock.lock();
        try {
            var genesis = chain.getGenesis();
            assertNotNull(genesis, "Missing genesis on " + member);
            assertEquals(ULong.MIN, genesis.height(), "Genesis height on " + member);
            assertTrue(genesis.block.hasGenesis(), "Missing genesis body on " + member);

            // Read the view first. Reconfiguration publishes it after accepting its block.
            var view = chain.getView();
            var head = chain.getHead();
            assertNotNull(view, "Missing view on " + member);
            assertNotNull(head, "Missing head on " + member);
            assertNotNull(view.height(), "Uninitialized view on " + member);
            assertNotNull(head.height(), "Uninitialized head on " + member);
            assertTrue(view.height().compareTo(head.height()) <= 0,
                       () -> "View " + view.height() + " exceeds head " + head.height() + " on " + member);

            int pending = chain.getPendingSize();
            int limit = choam.params().maxPendingBlocks();
            assertTrue(pending >= 0 && pending <= limit,
                       () -> "Pending blocks on " + member + ": " + pending + " outside [0, " + limit + "]");
            return new Snapshot(member, genesis.hash, head.height());
        } finally {
            lock.unlock();
        }
    }
}
