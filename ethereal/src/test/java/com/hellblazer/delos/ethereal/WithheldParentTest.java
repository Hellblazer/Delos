/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.Update;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A unit whose parent has not arrived is kept for as long as its epoch lasts. No unit is dropped for having waited.
 *
 * @author hal.hildebrand
 */
public class WithheldParentTest {

    /** A running node, with a timeout and check interval set as short as they are accepted */
    @Test
    @Timeout(60)
    public void aWaitingUnitIsKeptHoweverLongItsParentsTake() throws Exception {
        var members = TestMembers.four();
        var config = Config.newBuilder()
                           .setnProc((short) 4)
                           .setPid((short) 0)
                           .setSigner((Signer) members.get(0))
                           .setUnitTimeoutMillis(1000)
                           .setTimeoutCheckIntervalMillis(100)
                           .build();
        var ethereal = new Ethereal(config, 1024 * 1024, mock(DataSource.class), (_, _) -> {
        }, _ -> {
        }, "withheld", members.toArray(Verifier[]::new));
        ethereal.start();
        try {
            var child = TestMembers.childOfUnsentUnits(members);
            ethereal.processor()
                    .updateFrom(Update.newBuilder()
                                      .addMissings(Missing.newBuilder().setEpoch(0).addUnits(child.toPreUnit_s()))
                                      .build());
            var adder = TestMembers.adder(ethereal, 0);
            assertTrue(adder.getWaiting().containsKey(child.hash()), "setup: the unit is not waiting");

            Thread.sleep(2500); // past the old timeout and many checks

            assertTrue(adder.getWaiting().containsKey(child.hash()), "the waiting unit is gone");
        } finally {
            ethereal.stop();
        }
    }
}
