/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.membership.messaging.beg;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class LateTest {

    @Test
    public void oneThatIsLateAgainIsWaitedForLessOften() {
        var late = BoundedEpidemicGossip.Late.NEVER;
        assertThat(late.isLate()).isFalse();
        for (int owed : new int[] { 1, 2, 4, 8 }) {
            late = late.again();
            for (int i = 0; i < owed; i++) {
                assertThat(late.isLate()).isTrue();
                late = late.inTime();
            }
            assertThat(late.isLate()).isFalse();
        }
    }

    @Test
    public void whatIsLongPastIsForgotten() {
        var late = BoundedEpidemicGossip.Late.NEVER.again().again().again();
        assertThat(late.owed()).isEqualTo(4);
        for (int i = 0; i < 4 + 3 * 513; i++) {
            late = late.inTime();
        }
        assertThat(late).isEqualTo(BoundedEpidemicGossip.Late.NEVER);
        assertThat(late.again().owed()).isEqualTo(1);
    }
}
