/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.TestChain;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.impl.SigningMemberImpl;
import com.hellblazer.delos.utils.Utils;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * The state is rebuilt on the checkpoint the caller restored, whatever else the store holds, or not at all.
 *
 * @author hal.hildebrand
 */
public class StateRestorerTest {
    private final Committee             committee      = mock(Committee.class);
    private final CommitteeStateHolder  committeeState = new CommitteeStateHolder();
    private final BlockChainStateHolder state          = new BlockChainStateHolder(DigestAlgorithm.DEFAULT, 100);
    private       MVBlockStore          chainStore;
    private       MVBlockStore          store;
    private       CheckpointManagerImpl checkpoints;
    private       StateRestorer         restorer;
    private       HashedCertifiedBlock  restored;

    /**
     * 0 genesis, 1 user, 2 view, 3 checkpoint (restored), 4 user, 5 checkpoint, 6 user. The last block of the store
     * names the later checkpoint, not the restored one.
     */
    @BeforeEach
    public void before() {
        chainStore = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        var chain = new TestChain(chainStore).genesis().userBlocks(1).viewChange();
        restored = chain.checkpoint().getLastBlock();
        var later = chain.userBlocks(1).checkpoint().getLastBlock();
        var last = chain.userBlocks(1).getLastBlock();
        assertEquals(later.height().longValue(), last.block.getHeader().getLastCheckpoint());
        store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        store.put(restored);
        store.put(later);
        store.put(last);

        SigningMember member = new SigningMemberImpl(Utils.getMember(0), ULong.MIN);
        var params = Parameters.newBuilder()
                               .build(Parameters.RuntimeParameters.newBuilder()
                                                                  .setContext(new StaticContext<Member>(
                                                                  DigestAlgorithm.DEFAULT.getOrigin(), 0.2,
                                                                  List.of(member), 3))
                                                                  .setMember(member)
                                                                  .setProcessor(
                                                                  Parameters.RuntimeParameters.NOOP_PROCESSOR)
                                                                  .setRestorer(
                                                                  Parameters.RuntimeParameters.NOOP_RESTORER)
                                                                  .build());
        checkpoints = new CheckpointManagerImpl(store, params);
        restorer = new StateRestorer(store, state, checkpoints, committeeState, params.runtime(),
                                     LoggerFactory.getLogger(StateRestorerTest.class), DigestAlgorithm.DEFAULT,
                                     (_, _) -> committee);
    }

    @Test
    public void restoresTheCheckpointItIsGiven() {
        hold(0);
        hold(2);

        restorer.restore(restored);

        assertEquals(restored.hash, state.getHead().hash);
        assertEquals(restored.hash, checkpoints.currentCheckpoint().hash);
        assertEquals(chainStore.hash(ULong.valueOf(0)), state.getGenesis().hash);
        assertEquals(chainStore.hash(ULong.valueOf(2)), state.getView().hash);
        assertSame(committee, committeeState.getCommittee());
    }

    @Test
    public void failsWithoutTheViewOfTheCheckpoint() {
        hold(0);

        assertThrows(IllegalStateException.class, () -> restorer.restore(restored));
        assertNull(committeeState.getCommittee());
    }

    @Test
    public void failsWithoutGenesis() {
        hold(2);

        assertThrows(IllegalStateException.class, () -> restorer.restore(restored));
        assertNull(committeeState.getCommittee());
    }

    private void hold(int height) {
        store.put(new HashedCertifiedBlock(DigestAlgorithm.DEFAULT,
                                           chainStore.getCertifiedBlock(ULong.valueOf(height))));
    }
}
