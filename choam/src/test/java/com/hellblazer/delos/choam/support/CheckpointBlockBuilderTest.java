/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.chiralbehaviors.tron.Fsm;
import com.hellblazer.delos.choam.CheckpointManager;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.fsm.Combine;
import com.hellblazer.delos.choam.fsm.Combine.Mercantile;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.impl.SigningMemberImpl;
import com.hellblazer.delos.utils.Utils;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock.NullBlock;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.*;

/**
 * A member that cannot make a checkpoint fails. It must not stay in the middle of one, where it does nothing any more
 *
 * @author hal.hildebrand
 */
public class CheckpointBlockBuilderTest {

    @Test
    public void aCheckpointerThatThrowsFailsTheMember() {
        failsWith(_ -> {
            throw new IllegalStateException("no disk");
        });
    }

    @Test
    public void aCheckpointerWithoutStateFailsTheMember() {
        failsWith(_ -> null);
    }

    private void failsWith(Function<ULong, File> checkpointer) {
        var context = mock(Combine.class);
        var fsm = Fsm.construct(context, Combine.Transitions.class, Mercantile.OPERATIONAL, true);
        SigningMember member = new SigningMemberImpl(Utils.getMember(0), ULong.MIN);
        var params = RuntimeParameters.newBuilder()
                                      .setMember(member)
                                      .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                      .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                      .setCheckpointer(checkpointer)
                                      .build();
        var state = new BlockChainStateHolder(DigestAlgorithm.DEFAULT, 10);
        state.setHead(new NullBlock(DigestAlgorithm.DEFAULT));
        var builder = new CheckpointBlockBuilder(params, state, mock(CheckpointManager.class), fsm.getTransitions(),
                                                 LoggerFactory.getLogger(getClass()), DigestAlgorithm.DEFAULT);

        assertNull(builder.createCheckpoint(() -> true));

        assertEquals(Mercantile.PROTOCOL_FAILURE, fsm.getCurrentState());
        verify(context).fail();
    }
}
