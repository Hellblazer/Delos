/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.TestChain;
import com.hellblazer.delos.choam.TransactionExecutor;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.comm.TerminalClient;
import com.hellblazer.delos.choam.comm.TerminalServer;
import com.hellblazer.delos.choam.fsm.Combine;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * A joining node whose anchor the members can no longer complete discards that anchor and synchronizes again from a
 * current one. Only data that does not validate is a protocol failure.
 * <p>
 * The joiner is a real CHOAM, which calls the members over in process RPC. The members' side is the real dispatcher,
 * recovery coordinator and store, over a chain whose view carries real consensus keys and whose blocks carry real
 * certifications. What the members accept, and what the joiner hears of it, happens inside the joiner's requests, so no
 * outcome depends on timing.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class JoinerResynchronizationTest {
    private static final int VIEW_SIZE = 4;

    private final List<Router>           routers       = new ArrayList<>();
    private final List<Long>             applied       = new CopyOnWriteArrayList<>();
    private final Set<Long>              anchorsAsked  = ConcurrentHashMap.newKeySet();
    private final CompletableFuture<Void> joinerFailed = new CompletableFuture<>();
    private final AtomicBoolean          gossiping     = new AtomicBoolean();

    private BlockStore            memberStore;
    private TestChain             chain;
    private BlockChainStateHolder chainState;
    private CheckpointManagerImpl checkpoints;
    private BlockDispatcher       dispatcher;
    private RecoveryCoordinator   recovery;
    private CHOAM                 joiner;

    /* What the members do with the joiner's requests */
    private volatile Runnable              beforeSync      = () -> {};
    private volatile UnaryOperator<Blocks> serveBlocks     = blocks -> blocks;
    private volatile UnaryOperator<Blocks> serveViewChain  = blocks -> blocks;
    private volatile Function<CheckpointReplication, CheckpointSegments> serveSegments =
    _ -> CheckpointSegments.getDefaultInstance();

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        List<SigningMember> members = IntStream.range(0, VIEW_SIZE + 1)
                                               .mapToObj(_ -> stereotomy.newIdentifier())
                                               .map(ControlledIdentifierMember::new)
                                               .map(m -> (SigningMember) m)
                                               .toList();
        var origin = DigestAlgorithm.DEFAULT.getOrigin();
        var context = new StaticContext<Member>(origin, 0.2, new ArrayList<Member>(members), 3);
        var view = members.subList(1, VIEW_SIZE + 1);
        Map<SigningMember, KeyPair> consensusKeys = new LinkedHashMap<>();
        view.forEach(m -> consensusKeys.put(m, SignatureAlgorithm.DEFAULT.generateKeyPair(entropy)));

        var reconfigure = Reconfigure.newBuilder()
                                     .setId(origin.prefix("view").toDigeste())
                                     .addAllJoins(view.stream().map(m -> join(m, consensusKeys.get(m))).toList())
                                     .build();
        memberStore = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        chain = new TestChain(memberStore, reconfigure, header -> certify(header, consensusKeys));

        var builder = Parameters.newBuilder()
                                .setGenerateGenesis(true)
                                .setGenesisViewId(origin.prefix("genesis"))
                                .setMaxSyncAttempts(3)
                                .setGossipDuration(Duration.ofMillis(5));
        // The joiner's gossip rounds, which drive its timers, run at the producer's rate
        builder.setProducer(Parameters.ProducerParameters.newBuilder().setGossipDuration(Duration.ofMillis(5)).build());
        var prefix = UUID.randomUUID().toString();
        var routerById = new HashMap<Digest, Router>();
        members.forEach(m -> {
            var router = new LocalServer(prefix, m).router(ServerConnectionCache.newBuilder());
            routers.add(router);
            routerById.put(m.getId(), router);
        });

        var log = LoggerFactory.getLogger(JoinerResynchronizationTest.class);
        var memberParams = builder.build(runtime(context, view.getFirst()).setCommunications(
        routerById.get(view.getFirst().getId())).build());
        chainState = new BlockChainStateHolder(DigestAlgorithm.DEFAULT, 100);
        checkpoints = new CheckpointManagerImpl(memberStore, memberParams);
        var committee = new CommitteeStateHolder();
        committee.setCommittee(mock(Committee.class));
        dispatcher = new BlockDispatcher(committee, chainState, memberParams.runtime(), checkpoints, memberStore, log,
                                         () -> {}, () -> {}, (_, _) -> {}, (_, _) -> {}, _ -> {});
        recovery = new RecoveryCoordinator(chainState, checkpoints, memberStore, memberParams.runtime(), null, null,
                                           null, log, DigestAlgorithm.DEFAULT, null);
        chainState.setGenesis(chain.genesis().getLastBlock());
        checkpoints.updateCheckpoint(chain.getGenesis());

        var concierge = concierge();
        view.forEach(m -> {
            var router = routerById.get(m.getId());
            router.create(m, context.getId(), concierge, ConciergeService.class.getCanonicalName(),
                          r -> new TerminalServer(router.getClientIdentityProvider(), null, r),
                          TerminalClient.getCreate(null), Terminal.getLocalLoopback(m, concierge));
        });

        var runtime = runtime(context, members.getFirst()).setCommunications(
        routerById.get(members.getFirst().getId())).setProcessor(processor()).build();
        runtime.onFailure().thenRun(() -> joinerFailed.complete(null));
        joiner = new CHOAM(builder.build(runtime));
        routers.forEach(Router::start);
    }

    @AfterEach
    public void after() {
        if (joiner != null) {
            joiner.stop();
        }
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
    }

    @Test
    public void anchorTwoCheckpointsBehind() {
        checkpoint();
        produce(2);
        viewChange();
        produce(2);
        var stale = produce(1);
        checkpoint();
        produce(2);
        viewChange();
        produce(2);
        var current = checkpoint();
        produce(3);
        assertFalse(memberStore.containsBlock(stale.height().subtract(1)), "the stale anchor cannot be completed");

        // The joiner heard of the stale block first, and of the head while it is failing to complete that anchor
        once(() -> gossip(chain.getLastBlock()));
        start(stale);

        assertSynchronized(stale, current);
    }

    @Test
    public void twoCheckpointsAcceptedDuringTheJoin() {
        checkpoint();
        produce(2);
        viewChange();
        var stale = produce(2);
        var current = new HashedCertifiedBlock[1];
        once(() -> {
            gossiping.set(true);
            checkpoint();
            produce(2);
            viewChange();
            produce(2);
            current[0] = checkpoint();
            produce(3);
        });
        start(stale);

        waitForSynchronization();
        assertSynchronized(stale, current[0]);
    }

    @Test
    public void threeCheckpointsBeforeAndDuringTheJoin() {
        checkpoint();
        produce(2);
        viewChange();
        var stale = produce(2);
        checkpoint();
        produce(2);
        viewChange();
        produce(2);
        var current = new HashedCertifiedBlock[1];
        once(() -> {
            gossiping.set(true);
            checkpoint();
            produce(2);
            viewChange();
            produce(2);
            checkpoint();
            produce(2);
            viewChange();
            produce(2);
            current[0] = checkpoint();
            produce(3);
        });
        start(stale);

        waitForSynchronization();
        assertSynchronized(stale, current[0]);
    }

    @Test
    public void waitsForABlockNewerThanTheAbandonedAnchor() {
        var stale = staleAnchor();
        var current = checkpoints.currentCheckpoint();
        start(stale);

        assertTrue(Utils.waitForCondition(30_000, 10, () -> joiner.asyncOperationState().getBootstrapRestarts() == 1
        && joiner.getCurrentState() == Combine.Mercantile.RECOVERING), "state: " + joiner.getCurrentState());
        assertFalse(joinerFailed.isDone(), "an anchor that cannot be completed is not a protocol failure");
        assertNull(joiner.getBlockStore().getCertifiedBlock(stale.height()), "the abandoned anchor is discarded");

        gossip(chain.getLastBlock());

        assertSynchronized(stale, current);
    }

    @Test
    public void stopsTryingAfterTheBoundWithoutFailing() {
        var stale = staleAnchor();
        serveBlocks = _ -> Blocks.getDefaultInstance(); // no anchor can be completed
        var seen = ConcurrentHashMap.<Long>newKeySet();
        beforeSync = () -> anchorsAsked.forEach(asked -> {
            if (seen.add(asked)) {
                gossip(produce(1));
            }
        });
        start(stale);

        assertTrue(Utils.waitForCondition(30_000, 10, () -> joiner.asyncOperationState().getBootstrapRestarts() == 3),
                   "restarts: " + joiner.asyncOperationState().getBootstrapRestarts());
        assertFalse(Utils.waitForCondition(2_000, 100, () -> anchorsAsked.size() > 3),
                    "anchors tried: " + anchorsAsked);
        assertEquals(Combine.Mercantile.RECOVERING, joiner.getCurrentState());
        assertFalse(joinerFailed.isDone(), "exhausting the attempts is not a protocol failure");
        assertEquals(List.of(), applied, "nothing from an abandoned attempt is applied");
    }

    @Test
    public void anAnchorChainThatDoesNotValidateFails() {
        checkpoint();
        produce(2);
        viewChange();
        checkpoint();
        var anchor = produce(3);
        serveBlocks = blocks -> tamper(blocks, anchor.height().subtract(1),
                                       header -> header.setPrevious(DigestAlgorithm.DEFAULT.getOrigin().toDigeste()));
        start(anchor);

        assertFails();
    }

    @Test
    public void aViewChainThatDoesNotValidateFails() {
        produce(2);
        viewChange();
        var earlier = chain.getLastBlock();
        produce(2);
        viewChange();
        produce(2);
        checkpoint();
        var anchor = produce(3);
        serveViewChain = blocks -> tamper(blocks, earlier.height(),
                                          header -> header.setPrevious(DigestAlgorithm.DEFAULT.getOrigin().toDigeste()));
        start(anchor);

        assertFails();
    }

    @Test
    public void synchronizesAgainWhenTheCheckpointStateIsNoLongerServed() throws Exception {
        produce(2);
        viewChange();
        var state = File.createTempFile("checkpoint", ".state");
        state.deleteOnExit();
        Files.write(state.toPath(), new byte[] { 1, 2, 3, 4, 5, 6, 7, 8 });
        chain.checkpoint(state, 4);
        accept(chain.getLastBlock());
        var stale = produce(2); // the members serve no segments of that checkpoint
        var current = new HashedCertifiedBlock[1];
        once(() -> {
            gossiping.set(true);
            produce(1);
            viewChange();
            current[0] = checkpoint();
            produce(3);
        });
        start(stale);

        waitForSynchronization();
        assertSynchronized(stale, current[0]);
    }

    @Test
    public void aReplyThatStopsAboveTheCheckpointIsNotAFailure() throws Exception {
        produce(2);
        viewChange();
        var state = File.createTempFile("checkpoint", ".state");
        state.deleteOnExit();
        Files.write(state.toPath(), new byte[] { 1, 2, 3, 4, 5, 6, 7, 8 });
        chain.checkpoint(state, 4);
        var current = chain.getLastBlock();
        accept(current);
        var segments = memberStore.putCheckpoint(current.height(), state, current.block.getCheckpoint());
        var anchor = produce(3);
        var replied = new AtomicBoolean();
        // The blocks reply stops above the checkpoint block, and arrives before the checkpoint state is assembled
        serveBlocks = blocks -> {
            replied.set(true);
            return without(blocks, current.height());
        };
        serveSegments = request -> replied.get() ? CheckpointSegments.newBuilder()
                                                                     .addAllSegments(new CheckpointState(
                                                                     current.block.getCheckpoint(),
                                                                     segments).fetchSegments(
                                                                     BloomFilter.from(request.getCheckpointSegments()),
                                                                     10))
                                                                     .build()
                                                 : CheckpointSegments.getDefaultInstance();
        start(anchor);

        assertTrue(Utils.waitForCondition(30_000, 10, () -> joiner.getCurrentState() == Combine.Mercantile.OPERATIONAL
        && anchor.height().equals(joiner.currentHeight())), "state: " + joiner.getCurrentState());
        assertFalse(joinerFailed.isDone());
        assertEquals(0, joiner.asyncOperationState().getBootstrapRestarts());
    }

    /** An anchor two checkpoints old, which the members can no longer complete */
    private HashedCertifiedBlock staleAnchor() {
        checkpoint();
        produce(2);
        viewChange();
        produce(2);
        var stale = produce(1);
        checkpoint();
        produce(2);
        viewChange();
        produce(2);
        checkpoint();
        produce(3);
        return stale;
    }

    private void assertFails() {
        assertTrue(Utils.waitForCondition(30_000, 10, joinerFailed::isDone), "state: " + joiner.getCurrentState());
        assertEquals(Combine.Mercantile.PROTOCOL_FAILURE, joiner.getCurrentState());
        assertEquals(0, joiner.asyncOperationState().getBootstrapRestarts(), "invalid data is not tried again");
        assertEquals(List.of(), applied);
    }

    private void assertSynchronized(HashedCertifiedBlock stale, HashedCertifiedBlock current) {
        waitForSynchronization();
        assertEquals(current.hash, joiner.getCheckpointManager().currentCheckpoint().hash);
        assertFalse(joinerFailed.isDone());
        assertTrue(applied.stream().allMatch(height -> height > current.height().longValue()),
                   "only blocks above the checkpoint synchronized from are applied: " + applied);
        assertNull(joiner.getBlockStore().getCertifiedBlock(stale.height()), "the abandoned anchor is discarded");
        assertEquals(0, joiner.asyncOperationState().getBootstrapRestarts(), "success resets the bound");
    }

    private void waitForSynchronization() {
        assertTrue(Utils.waitForCondition(30_000, 10,
                                          () -> joiner.getCurrentState() == Combine.Mercantile.OPERATIONAL
                                          && chain.getLastBlock().height().equals(joiner.currentHeight())
                                          && joiner.asyncOperationState().getBootstrapRestarts() == 0),
                   "state: %s height: %s of: %s failed: %s".formatted(joiner.getCurrentState(), joiner.currentHeight(),
                                                                     chain.getLastBlock().height(),
                                                                     joinerFailed.isDone()));
    }

    private void accept(HashedCertifiedBlock block) {
        chainState.setHead(block);
        dispatcher.processBlock();
        if (gossiping.get()) {
            gossip(block);
        }
    }

    /** Accept a new checkpoint block on the members, as CHOAM does when the block is dispatched */
    private HashedCertifiedBlock checkpoint() {
        var checkpoint = chain.checkpoint().getLastBlock();
        accept(checkpoint);
        return checkpoint;
    }

    private Concierge concierge() {
        return new Concierge() {
            @Override
            public CheckpointSegments fetch(CheckpointReplication request, Digest from) {
                return serveSegments.apply(request);
            }

            @Override
            public Blocks fetchBlocks(BlockReplication request, Digest from) {
                BloomFilter<ULong> have = BloomFilter.from(request.getBlocksBff());
                var blocks = Blocks.newBuilder();
                memberStore.fetchBlocks(have, blocks, 100, ULong.valueOf(request.getFrom()),
                                        ULong.valueOf(request.getTo()));
                return serveBlocks.apply(blocks.build());
            }

            @Override
            public Blocks fetchViewChain(BlockReplication request, Digest from) {
                BloomFilter<ULong> have = BloomFilter.from(request.getBlocksBff());
                var blocks = Blocks.newBuilder();
                memberStore.fetchViewChain(have, blocks, 100, ULong.valueOf(request.getFrom()),
                                           ULong.valueOf(request.getTo()));
                return serveViewChain.apply(blocks.build());
            }

            @Override
            public com.google.protobuf.Empty join(SignedViewMember nextView, Digest from) {
                return com.google.protobuf.Empty.getDefaultInstance();
            }

            @Override
            public Initial sync(Synchronize request, Digest from) {
                synchronized (JoinerResynchronizationTest.this) {
                    anchorsAsked.add(request.getHeight());
                    beforeSync.run();
                    return recovery.buildSyncState(request, from);
                }
            }
        };
    }

    private List<Certification> certify(Header header, Map<SigningMember, KeyPair> consensusKeys) {
        return consensusKeys.entrySet()
                            .stream()
                            .map(e -> Certification.newBuilder()
                                                   .setId(e.getKey().getId().toDigeste())
                                                   .setSignature(new SignerImpl(e.getValue().getPrivate(),
                                                                                ULong.MIN).sign(
                                                   header.toByteString()).toSig())
                                                   .build())
                            .toList();
    }

    /** The joiner hears of a block, as it would from the members' gossip */
    private void gossip(HashedCertifiedBlock block) {
        joiner.blockChainState().addPending(block);
    }

    private Join join(Member member, KeyPair consensusKey) {
        return Join.newBuilder()
                   .setMember(SignedViewMember.newBuilder()
                                              .setVm(ViewMember.newBuilder()
                                                               .setId(member.getId().toDigeste())
                                                               .setConsensusKey(bs(consensusKey.getPublic()))))
                   .build();
    }

    /** Run once, on the first synchronization request */
    private void once(Runnable action) {
        var pending = new AtomicBoolean(true);
        beforeSync = () -> {
            if (pending.getAndSet(false)) {
                action.run();
            }
        };
    }

    private TransactionExecutor processor() {
        return new TransactionExecutor() {
            @Override
            public void beginBlock(ULong height, Digest hash) {
                applied.add(height.longValue());
            }

            @SuppressWarnings("rawtypes")
            @Override
            public void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete) {
            }
        };
    }

    /** Accept user blocks on the members, answering the last */
    private HashedCertifiedBlock produce(int count) {
        HashedCertifiedBlock last = null;
        for (var i = 0; i < count; i++) {
            last = chain.userBlocks(1).getLastBlock();
            accept(last);
        }
        return last;
    }

    private void viewChange() {
        accept(chain.viewChange().getLastBlock());
    }

    private RuntimeParameters.Builder runtime(StaticContext<Member> context, SigningMember member) {
        return RuntimeParameters.newBuilder()
                                .setContext(context)
                                .setMember(member)
                                .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                .setRestorer(RuntimeParameters.NOOP_RESTORER);
    }

    private void start(HashedCertifiedBlock anchor) {
        gossip(anchor);
        joiner.start();
    }

    private Blocks tamper(Blocks blocks, ULong height, UnaryOperator<Header.Builder> change) {
        return Blocks.newBuilder()
                     .addAllBlocks(blocks.getBlocksList().stream().map(cb -> {
                         if (cb.getBlock().getHeader().getHeight() != height.longValue()) {
                             return cb;
                         }
                         var header = change.apply(cb.getBlock().getHeader().toBuilder()).build();
                         return cb.toBuilder().setBlock(cb.getBlock().toBuilder().setHeader(header)).build();
                     }).toList())
                     .build();
    }

    private Blocks without(Blocks blocks, ULong height) {
        return Blocks.newBuilder()
                     .addAllBlocks(blocks.getBlocksList()
                                         .stream()
                                         .filter(cb -> cb.getBlock().getHeader().getHeight() != height.longValue())
                                         .toList())
                     .build();
    }
}
