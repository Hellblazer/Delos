/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.TestChain;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.BlockReplication;
import com.hellblazer.delos.choam.proto.Blocks;
import com.hellblazer.delos.choam.proto.Synchronize;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A joining node picks its anchor from gossip, so the members can accept a further checkpoint before the joiner has
 * fetched the blocks below that anchor. The members answer such a joiner with the checkpoint preceding its anchor, and
 * must therefore still hold the blocks between the two.
 * <p>
 * The member side is the real dispatcher, recovery coordinator and store. The checkpoint is accepted before the joiner
 * starts, so the outcome does not depend on timing.
 *
 * @author hal.hildebrand
 */
public class OvertakenAnchorTest {
    private static final int CARDINALITY = 10;

    private BlockStore               memberStore;
    private TestChain                chain;
    private BlockChainStateHolder    chainState;
    private CheckpointManagerImpl    checkpoints;
    private BlockDispatcher          dispatcher;
    private RecoveryCoordinator      recovery;
    private Parameters               params;
    private ScheduledExecutorService scheduler;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        List<Member> members = IntStream.range(0, CARDINALITY)
                                        .mapToObj(_ -> stereotomy.newIdentifier())
                                        .map(ControlledIdentifierMember::new)
                                        .map(m -> (Member) m)
                                        .toList();
        params = Parameters.newBuilder()
                           .setGossipDuration(Duration.ofMillis(5))
                           .build(RuntimeParameters.newBuilder()
                                                   .setContext(new StaticContext<>(DigestAlgorithm.DEFAULT.getOrigin(),
                                                                                   0.2, members, 3))
                                                   .setMember((SigningMember) members.getFirst())
                                                   .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                   .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                   .build());
        scheduler = Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());

        var log = LoggerFactory.getLogger(OvertakenAnchorTest.class);
        memberStore = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        chain = new TestChain(memberStore);
        chainState = new BlockChainStateHolder(DigestAlgorithm.DEFAULT, 100);
        checkpoints = new CheckpointManagerImpl(memberStore, params);
        var committee = new CommitteeStateHolder();
        committee.setCommittee(mock(Committee.class));
        dispatcher = new BlockDispatcher(committee, chainState, params.runtime(), checkpoints, memberStore, log,
                                         () -> {}, () -> {}, (_, _) -> {}, (_, _) -> {}, _ -> {});
        recovery = new RecoveryCoordinator(chainState, checkpoints, memberStore, params.runtime(), null, null, null,
                                           log, DigestAlgorithm.DEFAULT, null);
        chainState.setGenesis(chain.genesis().getLastBlock());
        checkpoints.updateCheckpoint(chain.getGenesis());
    }

    @AfterEach
    public void after() {
        scheduler.shutdownNow();
    }

    @Test
    public void synchronizesFromGenesisViewCheckpoint() throws Exception {
        // The shape of the CI failure of CheckpointBootstrapTest: the preceding checkpoint is still in the genesis view
        acceptCheckpoint();
        chain.userBlocks(3).viewChange().userBlocks(3).anchor().viewChange();
        acceptCheckpoint();

        var state = synchronize();

        assertEquals(chain.getGenesis().hash, state.genesis().hash);
        assertNull(state.lastCheckpoint(), "a checkpoint in the genesis view is synchronized from genesis");
    }

    @Test
    public void synchronizesFromPrecedingCheckpoint() throws Exception {
        acceptCheckpoint();
        chain.userBlocks(3).viewChange().userBlocks(3);
        var preceding = acceptCheckpoint();
        chain.userBlocks(3).anchor().viewChange();
        acceptCheckpoint();

        var state = synchronize();

        assertEquals(preceding.hash, state.lastCheckpoint().hash);
        assertNotNull(state.checkpoint());
    }

    @Test
    public void collectsBlocksBelowThePrecedingCheckpoint() {
        acceptCheckpoint();                 // 1
        chain.userBlocks(3).viewChange();   // 2, 3, 4 and view 5
        acceptCheckpoint();                 // 6
        chain.userBlocks(3).viewChange();   // 7, 8, 9 and view 10
        acceptCheckpoint();                 // 11

        assertFalse(memberStore.containsBlock(ULong.valueOf(3)));
        assertFalse(memberStore.containsBlock(ULong.valueOf(4)));
        assertTrue(memberStore.containsBlock(ULong.valueOf(5)), "the view chain is retained");
        IntStream.rangeClosed(6, 11)
                 .forEach(i -> assertTrue(memberStore.containsBlock(ULong.valueOf(i)), "missing block: " + i));
    }

    /** Accept a new checkpoint block on the member, as CHOAM does when the block is dispatched */
    private HashedCertifiedBlock acceptCheckpoint() {
        var checkpoint = chain.checkpoint().getLastBlock();
        chainState.setHead(checkpoint);
        dispatcher.processBlock();
        return checkpoint;
    }

    private Bootstrapper.SynchronizedState synchronize() throws Exception {
        @SuppressWarnings("unchecked")
        CommonCommunications<Terminal, Concierge> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenAnswer(invoke -> member(invoke.getArgument(0, Member.class)));
        var joinerStore = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        return new Bootstrapper(chain.getAnchor(), params, joinerStore, comms, scheduler).synchronize()
                                                                                         .get(30, TimeUnit.SECONDS);
    }

    private Terminal member(Member to) {
        var client = mock(Terminal.class);
        when(client.getMember()).thenReturn(to);
        when(client.sync(any())).then(
        invoke -> recovery.buildSyncState(invoke.getArgument(0, Synchronize.class), params.member().getId()));
        when(client.fetchBlocks(any())).then(invoke -> {
            var request = invoke.getArgument(0, BlockReplication.class);
            BloomFilter<ULong> have = BloomFilter.from(request.getBlocksBff());
            var blocks = Blocks.newBuilder();
            memberStore.fetchBlocks(have, blocks, 100, ULong.valueOf(request.getFrom()),
                                    ULong.valueOf(request.getTo()));
            return blocks.build();
        });
        when(client.fetchViewChain(any())).then(invoke -> {
            var request = invoke.getArgument(0, BlockReplication.class);
            BloomFilter<ULong> have = BloomFilter.from(request.getBlocksBff());
            var blocks = Blocks.newBuilder();
            memberStore.fetchViewChain(have, blocks, 100, ULong.valueOf(request.getFrom()),
                                       ULong.valueOf(request.getTo()));
            return blocks.build();
        });
        return client;
    }
}
