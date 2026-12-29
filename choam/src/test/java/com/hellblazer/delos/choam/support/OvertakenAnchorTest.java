/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ConcurrentLinkedQueue;
import io.grpc.StatusRuntimeException;
import io.grpc.Status;
import com.hellblazer.delos.utils.Utils;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.RETURNS_DEFAULTS;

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
        memberStore = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        chain = TestChain.certifiedBy(memberStore, members, entropy);
        params = Parameters.newBuilder()
                           .setGenesisViewId(chain.founding().digest(DigestAlgorithm.DEFAULT))
                           .setGossipDuration(Duration.ofMillis(5))
                           .setCheckpointSegmentSize(1)
                           .setCrowns(2)
                           .build(RuntimeParameters.newBuilder()
                                                   .setCheckpointer(HeldCheckpointTest::noState)
                                                   .setContext(new StaticContext<>(DigestAlgorithm.DEFAULT.getOrigin(),
                                                                                   0.2, members, 3))
                                                   .setMember((SigningMember) members.getFirst())
                                                   .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                   .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                   .build());
        scheduler = Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());

        var log = LoggerFactory.getLogger(OvertakenAnchorTest.class);
        chainState = new BlockChainStateHolder(DigestAlgorithm.DEFAULT, 100);
        checkpoints = new CheckpointManagerImpl(memberStore, params);
        var committee = new CommitteeStateHolder();
        committee.setCommittee(mock(Committee.class));
        dispatcher = new BlockDispatcher(committee, chainState, params.runtime(), checkpoints,
                                         new OldBlocks(memberStore, checkpoints, Runnable::run, () -> true,
                                                       params.member().getId()), log,
                                         () -> {}, () -> {}, (_, _) -> {}, (_, _) -> {}, _ -> {}, () -> {});
        recovery = new RecoveryCoordinator(chainState, checkpoints, memberStore, params.runtime(), null, null, null,
                                           log, DigestAlgorithm.DEFAULT, null, Runnable::run);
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
        synchronizesFromGenesisViewCheckpointAfter(0);
    }

    /** The members have collected the blocks between genesis and the checkpoint */
    @Test
    public void synchronizesFromGenesisViewCheckpointAfterUserBlocks() throws Exception {
        synchronizesFromGenesisViewCheckpointAfter(3);
    }

    private void synchronizesFromGenesisViewCheckpointAfter(int userBlocks) throws Exception {
        chain.userBlocks(userBlocks);
        var preceding = acceptCheckpoint();
        chain.userBlocks(3).viewChange().userBlocks(3).anchor().viewChange();
        acceptCheckpoint();

        var state = synchronize();

        assertEquals(chain.getGenesis().hash, state.genesis().hash);
        assertEquals(preceding.hash, state.lastCheckpoint().hash);
        assertEquals(chain.getGenesis().hash, state.lastView().hash);
        assertNotNull(state.checkpoint());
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

        assertTrue(memberStore.containsBlock(ULong.valueOf(1)), "the checkpoints are retained");
        IntStream.rangeClosed(2, 4)
                 .forEach(i -> assertFalse(memberStore.containsBlock(ULong.valueOf(i)), "not collected: " + i));
        assertTrue(memberStore.containsBlock(ULong.valueOf(5)), "the view chain is retained");
        IntStream.rangeClosed(6, 11)
                 .forEach(i -> assertTrue(memberStore.containsBlock(ULong.valueOf(i)), "missing block: " + i));
    }

    /** A member that itself joined from a checkpoint holds none before it, and says so to a joiner that needs one */
    @Test
    public void joinedMemberHasNoEarlierCheckpoint() {
        acceptCheckpoint();                 // 1
        chain.userBlocks(3).viewChange();   // 2, 3, 4 and view 5
        var restored = acceptCheckpoint();  // 6
        var store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        store.put(chain.getGenesis());
        store.put(new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, memberStore.getCertifiedBlock(ULong.valueOf(5))));
        store.put(restored);
        var manager = new CheckpointManagerImpl(store, params);
        manager.updateCheckpoint(restored);
        var joined = new RecoveryCoordinator(chainState, manager, store, params.runtime(), null, null, null,
                                             LoggerFactory.getLogger(OvertakenAnchorTest.class),
                                             DigestAlgorithm.DEFAULT, null, Runnable::run);

        var held = joined.buildSyncState(Synchronize.newBuilder().setHeight(6).build(), params.member().getId());
        assertEquals(restored.certifiedBlock, held.getCheckpoint());

        var lacking = joined.buildSyncState(Synchronize.newBuilder().setHeight(5).build(), params.member().getId());
        assertEquals(chain.getGenesis().certifiedBlock, lacking.getGenesis());
        assertFalse(lacking.hasCheckpoint());
    }

    /** What is fetched counts for nothing until the join is through, if the node stops before that */
    @Test
    public void theStoreIsMarkedForAsLongAsTheJoinLasts() throws Exception {
        acceptCheckpoint();
        chain.userBlocks(3).viewChange().userBlocks(3);
        var store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        var marks = new ConcurrentLinkedQueue<Boolean>();
        var attempt = join(store, () -> marks.add(store.isJoining()));

        assertNotNull(attempt.join().get(60, TimeUnit.SECONDS));

        assertFalse(marks.isEmpty());
        assertFalse(marks.contains(false), "fetched without the mark");
        assertFalse(store.isJoining(), "marked after the join");
    }

    @Test
    public void anAbandonedJoinLeavesNoMark() throws Exception {
        acceptCheckpoint();
        chain.userBlocks(3).viewChange().userBlocks(3);
        var store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        var attempt = join(store, () -> {
            throw new StatusRuntimeException(Status.UNAVAILABLE);
        });
        attempt.join();
        assertTrue(Utils.waitForCondition(60_000, store::isJoining), "never marked");

        attempt.abandon(null);

        assertFalse(store.isJoining());
        assertNull(store.getCertifiedBlock(ULong.valueOf(0)));
    }

    /** The certifications arrive just as the node stops. Neither may wait for the other */
    @Test
    public void aJoinCanBeAbandonedAsItCompletes() throws Exception {
        acceptCheckpoint();
        chain.userBlocks(3).viewChange().userBlocks(3);
        var last = chain.getLastBlock();
        var store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        var attempt = new AtomicReference<JoinAttempt>();
        var abandoning = new AtomicReference<Thread>();
        var asked = new AtomicInteger();
        var committee = mock(Committee.class, call -> {
            if (call.getMethod().getReturnType() != boolean.class) {
                return RETURNS_DEFAULTS.answer(call);
            }
            if (call.getArguments().length == 1 && call.getArgument(0) instanceof HashedCertifiedBlock block
            && block.hash.equals(last.hash)) {
                if (asked.incrementAndGet() == 1) {
                    return false; // so the members are asked for them
                }
                var abandon = Thread.ofPlatform().daemon().start(() -> attempt.get().abandon(null));
                abandoning.set(abandon);
                assertTrue(Utils.waitForCondition(10_000, () -> abandon.getState() == Thread.State.BLOCKED));
            }
            return true;
        });
        attempt.set(join(store, () -> {}, committee));

        var joined = attempt.get().join();

        assertTrue(Utils.waitForCondition(60_000, () -> abandoning.get() != null), "nothing was certified");
        assertTrue(abandoning.get().join(Duration.ofSeconds(20)), "abandoning hangs");
        assertThrows(Exception.class, () -> joined.get(20, TimeUnit.SECONDS));
        assertFalse(store.isJoining());
        assertNull(store.getCertifiedBlock(ULong.valueOf(0)));
    }

    /** @param onFetch run when a member is asked for the state to join with, after the anchor is elected */
    private JoinAttempt join(BlockStore store, Runnable onFetch) {
        return join(store, onFetch, mock(Committee.class,
                                         call -> call.getMethod().getReturnType() == boolean.class ? true
                                                                                                   : RETURNS_DEFAULTS.answer(
                                                                                                   call)));
    }

    private JoinAttempt join(BlockStore store, Runnable onFetch, Committee committee) {
        @SuppressWarnings("unchecked")
        CommonCommunications<Terminal, Concierge> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenAnswer(invoke -> {
            var client = member(invoke.getArgument(0, Member.class));
            doAnswer(sync -> {
                var request = sync.getArgument(0, Synchronize.class);
                if (request.getHeight() != ULong.MAX.longValue()) {
                    onFetch.run();
                }
                return recovery.buildSyncState(request, params.member().getId());
            }).when(client).sync(any());
            return client;
        });
        return new JoinAttempt(params, store, comms, scheduler, _ -> committee, _ -> {});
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
        var state = new Bootstrapper(chain.getAnchor(), params, joinerStore, comms, scheduler).synchronize()
                                                                                              .get(60,
                                                                                                   TimeUnit.SECONDS);
        // Every block the joiner applies after the restore, up to its anchor
        for (var h = state.lastCheckpoint().height().add(1); h.compareTo(chain.getAnchor().height()) <= 0; h = h.add(1)) {
            assertEquals(memberStore.hash(h), joinerStore.hash(h), "block: " + h);
        }
        return state;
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
                                    ULong.valueOf(request.getTo()), request.getLowestFirst());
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
