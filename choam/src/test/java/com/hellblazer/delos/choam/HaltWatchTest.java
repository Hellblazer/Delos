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
import org.mockito.ArgumentCaptor;

import java.util.OptionalInt;
import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author hal.hildebrand
 */
public class HaltWatchTest {

    @Test
    public void recordsTheEpochItsEtherealHaltedAt() {
        var ethereal = mock(Ethereal.class);
        var watch = HaltWatch.of(ethereal, "test");
        var action = ArgumentCaptor.forClass(IntConsumer.class);
        verify(ethereal).whenHalted(action.capture());
        assertEquals(OptionalInt.empty(), watch.halted());

        when(ethereal.isHalted()).thenReturn(true);
        action.getValue().accept(3);

        assertEquals(OptionalInt.of(3), watch.halted());

        when(ethereal.isHalted()).thenReturn(false); // it got past it after all
        assertEquals(OptionalInt.empty(), watch.halted());
    }
}
