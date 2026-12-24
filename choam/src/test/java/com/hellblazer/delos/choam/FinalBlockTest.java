/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.ethereal.Ethereal;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * @author hal.hildebrand
 */
public class FinalBlockTest {

    /**
     * The consensus marks the end of every epoch from the start, so that the mark is there however early the last one is
     * produced, and only the end of the epoch which was found to be the last is the final block
     */
    @Test
    public void onlyTheEndOfTheLastEpochIsTheFinalBlock() {
        var ethereal = mock(Ethereal.class);

        var finalBlock = FinalBlock.of(ethereal);

        verify(ethereal).completeIt(0);
        assertFalse(finalBlock.isFinal(true));
        finalBlock.lastEpochBegins();
        assertTrue(finalBlock.isEnding());
        assertFalse(finalBlock.isFinal(false));
        assertTrue(finalBlock.isFinal(true));
    }
}
