/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.fsm;

import com.chiralbehaviors.tron.Fsm;
import org.junit.jupiter.api.Test;

import static com.hellblazer.delos.choam.fsm.Combine.Mercantile.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * What a member does with the events that come while it makes a checkpoint
 *
 * @author hal.hildebrand
 */
public class CombineCheckpointTest {
    private final Combine                           context = mock(Combine.class);
    private final Fsm<Combine, Combine.Transitions> fsm     = Fsm.construct(context, Combine.Transitions.class,
                                                                            OPERATIONAL, true);
    private final Combine.Transitions               events  = fsm.getTransitions();

    /** Else it offers a key again that it has used in the view before */
    @Test
    public void aViewThatBeginsMeanwhileGetsNewKeys() {
        events.beginCheckpoint();
        assertEquals(CHECKPOINTING, fsm.getCurrentState());
        events.rotateViewKeys();

        verify(context).rotateViewKeys();
        assertEquals(CHECKPOINTING, fsm.getCurrentState());
    }

    @Test
    public void blocksWaitForTheEndOfTheCheckpoint() {
        events.beginCheckpoint();
        events.combine();
        verify(context, never()).combine();

        events.finishCheckpoint();
        assertEquals(OPERATIONAL, fsm.getCurrentState());
        verify(context).combine();
    }
}
