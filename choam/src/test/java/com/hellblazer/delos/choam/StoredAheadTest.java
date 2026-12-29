/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.fsm.Combine;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.*;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.*;

/**
 * A member that catches up stores the blocks it has found with one commit, before it applies them
 *
 * @author hal.hildebrand
 */
public class StoredAheadTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;

    private final CHOAM                      choam     = mock(CHOAM.class, CALLS_REAL_METHODS);
    private final Committee                  committee = mock(Committee.class);
    private final MissedBlocks               missed    = mock(MissedBlocks.class);
    private final List<HashedCertifiedBlock> blocks    = new ArrayList<>();
    private       BlockStore                 store;
    private       BlockChainStateHolder      chain;

    @BeforeEach
    public void before() throws Exception {
        var member = mock(SigningMember.class);
        when(member.getId()).thenReturn(ALGO.getLast());
        @SuppressWarnings("unchecked")
        Context<Member> context = mock(Context.class);
        var params = Parameters.newBuilder()
                               .build(Parameters.RuntimeParameters.newBuilder()
                                                                  .setContext(context)
                                                                  .setMember(member)
                                                                  .setProcessor(
                                                                  Parameters.RuntimeParameters.NOOP_PROCESSOR)
                                                                  .setRestorer(
                                                                  Parameters.RuntimeParameters.NOOP_RESTORER)
                                                                  .build());
        store = spy(new MVBlockStore(ALGO, new MVStore.Builder().open()));
        chain = new BlockChainStateHolder(ALGO, 100);
        var committees = new CommitteeStateHolder();
        committees.setCommittee(committee);
        when(committee.validate(any(HashedCertifiedBlock.class))).thenReturn(true);
        add(Block.newBuilder().setGenesis(Genesis.getDefaultInstance()));
        store.put(blocks.getFirst());
        clearInvocations(store);
        chain.setHead(blocks.getFirst());
        chain.setView(blocks.getFirst());
        set("params", params);
        set("store", store);
        set("blockChainState", chain);
        set("committeeState", committees);
        set("missedBlocks", missed);
        set("transitions", mock(Combine.Transitions.class));
        set("storedAhead", CHOAM.StoredAhead.NONE);
    }

    @Test
    public void storesTheBlocksFoundUpToACheckpointAtOnce() throws Exception {
        executions(2);
        add(Block.newBuilder().setAssemble(Assemble.getDefaultInstance()));
        add(Block.newBuilder().setCheckpoint(Checkpoint.getDefaultInstance()));
        executions(1);

        assertSame(blocks.get(1), take(1));
        verify(store).putAll(blocks.subList(1, 4));
        verify(store).sync();
        assertEquals(blocks.get(1).hash, chain.getHead().hash, "the rest is to be applied");
        take(2);
        take(3);
        verify(store, never()).put(any());
        take(4);
        verify(store).put(blocks.get(4));
        take(5);
        verify(store).put(blocks.get(5));
        assertEquals(blocks.getLast().hash, chain.getHead().hash);
        for (var block : blocks.subList(1, 6)) {
            verify(committee).validate(block);
        }
    }

    @Test
    public void storesNoneThatTheCommitteeDoesNotCertify() throws Exception {
        executions(4);
        when(committee.validate(blocks.get(3))).thenReturn(false);

        take(1);
        verify(store).putAll(blocks.subList(1, 3));
        take(2);
        assertNull(take(3));
        assertFalse(store.containsBlock(ULong.valueOf(3)));
    }

    /** Giving up a join removes what is above the head */
    @Test
    public void storesABlockAgainThatHasBeenRemoved() throws Exception {
        executions(2);
        take(1);
        store.remove(ULong.valueOf(2));
        take(2);
        assertTrue(store.containsBlock(ULong.valueOf(2)));
        verify(store, times(1)).putAll(anyCollection());
    }

    /** As those that a join has fetched */
    @Test
    public void doesNotWriteWhatItHasFromItsStore() throws Exception {
        executions(1);
        store.put(blocks.get(1));
        clearInvocations(store);
        var stored = CHOAM.class.getDeclaredMethod("nextStored");
        stored.setAccessible(true);
        var next = (HashedCertifiedBlock) stored.invoke(choam);
        assertSame(next, accept(next));
        verify(committee).validate(next);
        verify(store, never()).put(any());
        verify(store, never()).putAll(anyCollection());
        assertSame(next, chain.getHead());
    }

    private void executions(int count) {
        for (int i = 0; i < count; i++) {
            add(Block.newBuilder().setExecutions(Executions.getDefaultInstance()));
        }
    }

    private void add(Block.Builder block) {
        var header = Header.newBuilder().setHeight(blocks.size());
        if (!blocks.isEmpty()) {
            header.setPrevious(blocks.getLast().hash.toDigeste());
        }
        blocks.add(new HashedCertifiedBlock(ALGO, CertifiedBlock.newBuilder().setBlock(block.setHeader(header)).build()));
    }

    /** @return the block at the height, found with all those after it, if it was accepted */
    private HashedCertifiedBlock take(int height) throws Exception {
        when(missed.after(blocks.get(height))).thenReturn(List.copyOf(blocks.subList(height + 1, blocks.size())));
        return accept(blocks.get(height));
    }

    private HashedCertifiedBlock accept(HashedCertifiedBlock block) throws Exception {
        var accept = CHOAM.class.getDeclaredMethod("validateAndAcceptBlock", HashedCertifiedBlock.class);
        accept.setAccessible(true);
        return (HashedCertifiedBlock) accept.invoke(choam, block);
    }

    private void set(String name, Object value) throws ReflectiveOperationException {
        var field = CHOAM.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(choam, value);
    }
}
