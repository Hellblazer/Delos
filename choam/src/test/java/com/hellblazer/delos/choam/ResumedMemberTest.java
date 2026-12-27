/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.chiralbehaviors.tron.Fsm;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.fsm.Combine;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.*;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * What a member does with its state when it goes on from its store, or when a join is given up
 *
 * @author hal.hildebrand
 */
public class ResumedMemberTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;

    private final CHOAM choam = mock(CHOAM.class, CALLS_REAL_METHODS);

    /** Each committee chosen for the next view has a block of its own, and this member can be in any of them */
    @Test
    public void resumesWithEveryCommitteeChosenForTheNextView() throws Exception {
        var member = mock(SigningMember.class);
        when(member.getId()).thenReturn(ALGO.getLast());
        @SuppressWarnings("unchecked")
        Context<Member> context = mock(Context.class);
        when(context.getMember(any(Digest.class))).thenReturn(member);
        var params = Parameters.newBuilder()
                               .build(Parameters.RuntimeParameters.newBuilder()
                                                                  .setContext(context)
                                                                  .setMember(member)
                                                                  .setProcessor(
                                                                  Parameters.RuntimeParameters.NOOP_PROCESSOR)
                                                                  .setRestorer(
                                                                  Parameters.RuntimeParameters.NOOP_RESTORER)
                                                                  .build());
        var store = new MVBlockStore(ALGO, new MVStore.Builder().open());
        var seats = IntStream.range(0, 4)
                             .mapToObj(i -> ViewMember.newBuilder().setId(ALGO.getOrigin().prefix(i).toDigeste()))
                             .map(vm -> Join.newBuilder().setMember(SignedViewMember.newBuilder().setVm(vm)).build())
                             .toList();
        var genesis = new TestChain(store, Reconfigure.newBuilder().addAllJoins(seats).build(), _ -> List.of())
        .genesis().getGenesis();
        var first = choosing("first");
        var second = choosing("second");
        put(store, 1, Block.newBuilder().setAssemble(first));
        put(store, 2, Block.newBuilder().setExecutions(Executions.getDefaultInstance()));
        put(store, 3, Block.newBuilder().setAssemble(second));

        var chain = mock(BlockChainStateHolder.class);
        when(chain.getView()).thenReturn(genesis);
        when(chain.getHead()).thenReturn(genesis);
        var committee = mock(Committee.class);
        var committees = mock(CommitteeStateHolder.class);
        when(committees.getCommittee()).thenReturn(committee);
        set("params", params);
        set("store", store);
        set("blockChainState", chain);
        set("committeeState", committees);
        set("resumeAttempts", new AtomicInteger());
        set("transitions", mock(Combine.Transitions.class));
        set("missedBlocks", mock(MissedBlocks.class));

        assertTrue(choam.resume());
        var order = inOrder(committee);
        order.verify(committee).assemble(first);
        order.verify(committee).assemble(second);
    }

    /** A member that is asked for a block it has dropped says so. One that is itself behind the block does not */
    @Test
    public void saysWhichBlocksItKeeps() throws Exception {
        var store = new MVBlockStore(ALGO, new MVStore.Builder().open());
        for (long height : new long[] { 0, 5, 6, 7, 9 }) { // 9 is there, and not applied
            put(store, height, Block.newBuilder().setExecutions(Executions.getDefaultInstance()));
        }
        var chain = mock(BlockChainStateHolder.class);
        var head = new HashedCertifiedBlock(ALGO, store.getCertifiedBlock(ULong.valueOf(7)));
        when(chain.getHead()).thenReturn(head);
        set("store", store);
        set("blockChainState", chain);

        assertEquals(5, kept(3), "dropped");
        assertEquals(0, kept(5), "it has this one");
        assertEquals(0, kept(7), "it has this one");
        assertEquals(0, kept(8), "it is behind");
    }

    private long kept(long height) {
        return choam.fetchBlocks(BlockReplication.newBuilder()
                                                 .setFrom(height + 100)
                                                 .setTo(height)
                                                 .setBlocksBff(new BloomFilter.ULongBloomFilter(0, 1, 0.1).toBff())
                                                 .setLowestFirst(true)
                                                 .build()).getLowestKept();
    }

    /** The member must not leave the state it was found in while the attempt is discarded */
    @Test
    public void noTransitionWhileAnAttemptIsDiscarded() throws Exception {
        var fsm = Fsm.construct(mock(Combine.class), Combine.Transitions.class, Combine.Mercantile.BOOTSTRAPPING, true);
        var transitions = fsm.getTransitions();
        var waited = new AtomicBoolean();
        var other = Thread.ofPlatform().unstarted(transitions::fail);
        var control = mock(ControlStateHolder.class);
        when(control.isStarted()).thenAnswer(_ -> {
            other.start();
            other.join(500);
            waited.set(other.isAlive());
            return false;
        });
        set("transitions", transitions);
        set("controlState", control);

        var resynchronize = CHOAM.class.getDeclaredMethod("resynchronize", HashedCertifiedBlock.class, Throwable.class);
        resynchronize.setAccessible(true);
        resynchronize.invoke(choam, null, new IllegalStateException("given up"));

        assertTrue(waited.get(), "it left the state");
        other.join(10_000);
        assertFalse(other.isAlive());
        assertFalse(fsm.getCurrentState() == Combine.Mercantile.BOOTSTRAPPING);
    }

    private static Assemble choosing(String diadem) {
        return Assemble.newBuilder().setView(View.newBuilder().setDiadem(ALGO.digest(diadem).toDigeste())).build();
    }

    private static void put(BlockStore store, long height, Block.Builder block) {
        var header = Header.newBuilder().setHeight(height);
        store.put(new HashedCertifiedBlock(ALGO, CertifiedBlock.newBuilder().setBlock(block.setHeader(header)).build()));
        assertTrue(store.getCertifiedBlock(ULong.valueOf(height)) != null);
    }

    private void set(String name, Object value) throws ReflectiveOperationException {
        var field = CHOAM.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(choam, value);
    }
}
