/*
 * Copyright (c) 2026, Delos Inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.regression;

import com.hellblazer.delos.choam.regression.CHOAMStateInvariants.Snapshot;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;

class CHOAMRegressionTest {
    private final Digest member = DigestAlgorithm.DEFAULT.getOrigin();
    private final Digest genesis = member.prefix(1);
    private final Snapshot initial = new Snapshot(member, genesis, ULong.valueOf(5));

    @Test
    void rejectsHeadRegression() {
        var rolledBack = new Snapshot(member, genesis, ULong.valueOf(4));
        assertThrows(AssertionError.class, () -> rolledBack.assertFollows(initial));
    }

    @Test
    void rejectsReplacedGenesisEvenWhenHeadAdvances() {
        var replaced = new Snapshot(member, member.prefix(2), ULong.valueOf(6));
        assertThrows(AssertionError.class, () -> replaced.assertFollows(initial));
    }

    @Test
    void acceptsUnchangedAndAdvancingHeads() {
        initial.assertFollows(initial);
        new Snapshot(member, genesis, ULong.valueOf(6)).assertFollows(initial);
    }
}
