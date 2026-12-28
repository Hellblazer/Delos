/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.TestChain;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.BlockReplication;
import com.hellblazer.delos.choam.proto.Blocks;
import com.hellblazer.delos.choam.proto.Initial;
import com.hellblazer.delos.choam.support.Bootstrapper.SynchronizedState;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author hal.hildebrand
 */
public class BootstrapperTest {
    private static final int CARDINALITY = 10;

    private int                             patience = 60; // in seconds
    private Predicate<HashedCertifiedBlock> full     = _ -> false; // which views below the checkpoint the store has no room for

    /**
     * Test that validateCheckpointChain correctly validates checkpoint hash references.
     * This is a regression test for Delos-868.16.
     */
    @Test
    public void testValidateCheckpointChain() throws Exception {
        BlockStore store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        TestChain testChain = new TestChain(store);

        // Build a chain with multiple checkpoints
        testChain.genesis()
                 .checkpoint()    // First checkpoint
                 .userBlocks(10)
                 .checkpoint()    // Second checkpoint
                 .userBlocks(5);

        HashedCertifiedBlock lastBlock = testChain.getLastBlock();

        // Validate checkpoint chain from last block
        // This should not throw - checkpoint hash references should be valid
        store.validateCheckpointChain(lastBlock.height());
    }

    /**
     * Test that validateCheckpointChain handles blocks with no checkpoint reference.
     */
    @Test
    public void testValidateCheckpointChainNoCheckpoint() throws Exception {
        BlockStore store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        TestChain testChain = new TestChain(store);

        // Build a chain with no checkpoints (just genesis)
        testChain.genesis()
                 .userBlocks(5);

        HashedCertifiedBlock lastBlock = testChain.getLastBlock();

        // Should not throw - no checkpoint means validation passes trivially
        store.validateCheckpointChain(lastBlock.height());
    }

    @Test
    public void smoke() throws Exception {
        synchronize(to -> true, to -> true, 0, 1);
    }

    /** Each commit waits for the disk, so the blocks of one reply are stored with one */
    @Test
    public void aLongChainTakesFewCommits() throws Exception {
        var commits = synchronize(_ -> true, _ -> true, 0, 100);
        assertTrue(commits < 20, "commits: " + commits);
    }

    /** At most one member of each pass answers, with one block. The chain takes many more passes than may bring nothing */
    @Test
    public void aLongChainIsJoinedAsLongAsEachPassBringsABlock() throws Exception {
        var asked = new AtomicInteger();
        synchronize(_ -> asked.incrementAndGet() % CARDINALITY == 0, _ -> true, 0, 1);
    }

    /** The same for the chain of views, down to the genesis */
    @Test
    public void aLongChainOfViewsIsJoinedAsLongAsEachPassBringsOne() throws Exception {
        var asked = new AtomicInteger();
        synchronize(_ -> true, _ -> asked.incrementAndGet() % CARDINALITY == 0, 20, 1);
    }

    /** The disk is full, as one of the chain of views comes. The attempt fails, and does not wait for more to come */
    @Test
    public void aViewThatCannotBeStoredEndsTheAttempt() {
        patience = 10;
        full = _ -> true;
        var failed = assertThrows(ExecutionException.class, () -> synchronize(_ -> true, _ -> true, 0, 100));
        assertTrue(Bootstrapper.isUnobtainable(failed.getCause()), () -> "failed with: " + failed.getCause());
    }

    /**
     * @param blocks whether a member answers a request for blocks
     * @param views  whether it answers one for views
     * @param more   the views there are before the ones the chain has anyway
     * @param max    the most blocks in a reply
     * @return the number of commits it took
     */
    private long synchronize(Predicate<Member> blocks, Predicate<Member> views, int more, int max) throws Exception {

        BlockStore bootstrapStore = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);

        List<Member> members = IntStream.range(0, CARDINALITY)
                                        .mapToObj(i -> stereotomy.newIdentifier())
                                        .map(ControlledIdentifierMember::new)
                                        .map(e -> (Member) e)
                                        .toList();
        var context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2, members, 3);
        TestChain testChain = TestChain.certifiedBy(bootstrapStore, members, entropy);
        testChain.genesis().checkpoint();
        for (int i = 0; i < more; i++) {
            testChain.userBlocks(1).viewChange();
        }
        testChain.userBlocks(10)
                 .viewChange()
                 .userBlocks(10)
                 .viewChange()
                 .userBlocks(10)
                 .viewChange()
                 .userBlocks(10)
                 .viewChange()
                 .userBlocks(10)
                 .checkpoint()
                 .userBlocks(10)
                 .synchronizeView()
                 .userBlocks(10)
                 .synchronizeCheckpoint()
                 .userBlocks(5)
                 .viewChange()
                 .userBlocks(20)
                 .anchor()
                 .userBlocks(5);

        HashedCertifiedBlock lastBlock = testChain.getLastBlock();

        bootstrapStore.validate(lastBlock.height(), ULong.valueOf(0));
        bootstrapStore.validateViewChain(testChain.getSynchronizeView().height());

        SigningMember member = (SigningMember) members.get(0);

        @SuppressWarnings("unchecked")
        CommonCommunications<Terminal, Concierge> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenAnswer(invoke -> {
            Member to = invoke.getArgument(0, Member.class);
            return mockClient(to, bootstrapStore, testChain, blocks, views, max);
        });
        var stored = new MVStore.Builder().open();
        var disorder = new AtomicReference<List<ULong>>();
        BlockStore store = new MVBlockStore(DigestAlgorithm.DEFAULT, stored) {
            @Override
            public void putAll(Collection<HashedCertifiedBlock> several) {
                var heights = several.stream().map(HashedBlock::height).toList();
                if (!heights.equals(heights.stream().distinct().sorted(Comparator.reverseOrder()).toList())) {
                    disorder.set(heights);
                }
                if (several.stream()
                           .filter(b -> b.height().compareTo(testChain.getSynchronizeView().height()) < 0)
                           .filter(b -> b.block.hasReconfigure())
                           .anyMatch(full)) {
                    throw new IllegalStateException("no room");
                }
                super.putAll(several);
            }
        };

        Bootstrapper boot = new Bootstrapper(testChain.getAnchor(), Parameters.newBuilder()
                                                                              .setGenesisViewId(testChain.founding().digest(DigestAlgorithm.DEFAULT))
                                                                              .setGossipDuration(Duration.ofMillis(10))
                                                                              .build(Parameters.RuntimeParameters.newBuilder()
                                                                                                      .setContext(
                                                                                                      context)
                                                                                                      .setMember(member)
                                                                                                      .setProcessor(Parameters.RuntimeParameters.NOOP_PROCESSOR)
                                                                                                      .setRestorer(Parameters.RuntimeParameters.NOOP_RESTORER)
                                                                                                      .build()), store,
                                             comms, Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory()));

        CompletableFuture<SynchronizedState> syncFuture = boot.synchronize();
        SynchronizedState state = syncFuture.get(patience, TimeUnit.SECONDS);
        assertNotNull(state);
        assertNotNull(state.genesis());
        assertNotNull(state.checkpoint());
        assertNotNull(state.lastCheckpoint());
        assertNotNull(state.lastView());
        assertNull(disorder.get(), "a crash would leave blocks without the ones above them");
        return stored.getCurrentVersion();
    }

    private Terminal mockClient(Member to, BlockStore bootstrapStore, TestChain testChain,
                                Predicate<Member> answersBlocks, Predicate<Member> answersViews, int max) {
        Terminal client = mock(Terminal.class);
        when(client.getMember()).thenReturn(to);

        when(client.sync(any())).then(invocation -> {
            Initial.Builder initial = Initial.newBuilder()
                                             .setCheckpoint(testChain.getSynchronizeCheckpoint().certifiedBlock)
                                             .setCheckpointView(testChain.getSynchronizeView().certifiedBlock)
                                             .setGenesis(testChain.getGenesis().certifiedBlock);
            return initial.build();
        });
        when(client.fetchViewChain(any())).then(invocation -> {
            if (!answersViews.test(to)) {
                return Blocks.getDefaultInstance();
            }
            BlockReplication rep = invocation.getArgument(0, BlockReplication.class);
            BloomFilter<ULong> bff = BloomFilter.from(rep.getBlocksBff());
            Blocks.Builder blocks = Blocks.newBuilder();
            bootstrapStore.fetchViewChain(bff, blocks, 1, ULong.valueOf(rep.getFrom()), ULong.valueOf(rep.getTo()));
            // the highest alone, as when a view fills a reply
            return blocks.getBlocksCount() == 0 ? blocks.build()
                                                : Blocks.newBuilder().addBlocks(blocks.getBlocks(0)).build();
        });
        when(client.fetchBlocks(any())).then(invocation -> {
            if (!answersBlocks.test(to)) {
                return Blocks.getDefaultInstance();
            }
            BlockReplication rep = invocation.getArgument(0, BlockReplication.class);
            BloomFilter<ULong> bff = BloomFilter.from(rep.getBlocksBff());
            Blocks.Builder blocks = Blocks.newBuilder();
            bootstrapStore.fetchBlocks(bff, blocks, max, ULong.valueOf(rep.getFrom()), ULong.valueOf(rep.getTo()), rep.getLowestFirst());
            return blocks.build();
        });
        return client;
    }

}
