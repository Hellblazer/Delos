/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.UnknownFieldSet;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.filter.Filter;
import ch.qos.logback.core.read.ListAppender;
import ch.qos.logback.core.spi.FilterReply;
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
import com.hellblazer.delos.cryptography.proto.Digeste;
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

import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicLong;
import java.io.File;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * A joining node whose anchor cannot be completed discards that anchor and synchronizes again from a current one.
 * Nothing that fails before the bootstrap hands over its state is terminal.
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
    private static final int             VIEW_SIZE = 4;
    private static final UnknownFieldSet UNKNOWN   = UnknownFieldSet.newBuilder().mergeVarintField(1000, 1).build();

    private final List<Router>           routers       = new ArrayList<>();
    private final List<Long>             applied       = new CopyOnWriteArrayList<>();
    private final Set<Long>              anchorsAsked  = ConcurrentHashMap.newKeySet();
    private final CompletableFuture<Void> joinerFailed = new CompletableFuture<>();
    private final AtomicBoolean          gossiping     = new AtomicBoolean();

    private BlockStore            memberStore;
    private TestChain             chain;
    private SecureRandom          entropy;
    private Map<SigningMember, KeyPair> consensusKeys;
    private BlockChainStateHolder chainState;
    private CheckpointManagerImpl checkpoints;
    private BlockDispatcher       dispatcher;
    private RecoveryCoordinator   recovery;
    private CHOAM                 joiner;
    private Function<Integer, CHOAM> joining;
    /* The joiner's bound on its attempts. The default of Parameters when null */
    private Integer               attempts = 3;

    /* What the members do with the joiner's requests */
    private volatile Runnable              beforeSync      = () -> {};
    private volatile UnaryOperator<Blocks> serveBlocks     = blocks -> blocks;
    private volatile UnaryOperator<Blocks> serveViewChain  = blocks -> blocks;
    private volatile UnaryOperator<Initial> serveSync      = initial -> initial;
    /* What the first member of the view does to each block it answers with */
    private volatile UnaryOperator<CertifiedBlock> faultyDeed = block -> block;
    private volatile Function<CheckpointReplication, CheckpointSegments> serveSegments =
    _ -> CheckpointSegments.getDefaultInstance();

    @BeforeEach
    public void before() throws Exception {
        entropy = SecureRandom.getInstance("SHA1PRNG");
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
        consensusKeys = new LinkedHashMap<>();
        view.forEach(m -> consensusKeys.put(m, SignatureAlgorithm.DEFAULT.generateKeyPair(entropy)));

        var reconfigure = Reconfigure.newBuilder()
                                     .setId(origin.prefix("view").toDigeste())
                                     .addAllJoins(view.stream().map(m -> join(m, consensusKeys.get(m))).toList())
                                     .build();
        memberStore = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        chain = new TestChain(memberStore, reconfigure, header -> certify(header, consensusKeys));

        var builder = Parameters.newBuilder()
                                .setGenesisViewId(chain.founding().digest(DigestAlgorithm.DEFAULT))
                                .setGossipDuration(Duration.ofMillis(5))
                                .setCheckpointSegmentSize(1)
                                .setCrowns(2);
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
        dispatcher = new BlockDispatcher(committee, chainState, memberParams.runtime(), checkpoints,
                                         new OldBlocks(memberStore, checkpoints, Runnable::run, () -> true,
                                                       memberParams.member().getId()), log,
                                         () -> {}, () -> {}, (_, _) -> {}, (_, _) -> {}, _ -> {}, () -> {});
        recovery = new RecoveryCoordinator(chainState, checkpoints, memberStore, memberParams.runtime(), null, null,
                                           null, log, DigestAlgorithm.DEFAULT, null, Runnable::run);
        chainState.setGenesis(chain.genesis().getLastBlock());
        checkpoints.updateCheckpoint(chain.getGenesis());
        // As in any chain, the block after the genesis is a checkpoint. While the members have no other, a joiner goes on
        // from the genesis. The checkpoints of the tests are later ones, which it joins from
        checkpoint();

        view.forEach(m -> {
            var concierge = concierge(m.equals(view.getFirst()));
            var router = routerById.get(m.getId());
            router.create(m, context.getId(), concierge, ConciergeService.class.getCanonicalName(),
                          r -> new TerminalServer(router.getClientIdentityProvider(), null, r),
                          TerminalClient.getCreate(null), Terminal.getLocalLoopback(m, concierge));
        });

        var joinerRouter = routerById.get(members.getFirst().getId());
        joining = bound -> {
            var runtime = runtime(context, members.getFirst()).setCommunications(joinerRouter)
                                                              .setProcessor(processor())
                                                              .build();
            runtime.onFailure().thenRun(() -> joinerFailed.complete(null));
            if (bound != null) {
                builder.setMaxSyncAttempts(bound);
            }
            var choam = new CHOAM(builder.build(runtime));
            joinerRouter.start();
            return choam;
        };
        view.forEach(m -> routerById.get(m.getId()).start());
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

    /** Nothing newer comes by gossip: the joiner asks the members which blocks they hold */
    @Test
    public void joinsFromABlockTheMembersHoldOnceTheAnchorIsAbandoned() {
        var stale = staleAnchor();
        var current = checkpoints.currentCheckpoint();
        start(stale);

        assertSynchronized(stale, current);
    }

    /**
     * Whoever gossips a block chooses its height, and members keep only checkpoints of what is far below. A block of
     * low height, forged or genuine, must not make a joiner join there: it could never catch up.
     */
    @Test
    public void joinsAtTheHeadWhenAForgedLowBlockIsGossiped() {
        checkpoint();
        for (var i = 0; i < 10; i++) {
            produce(10);
            checkpoint();
        }
        produce(3);
        var forged = chain.getLastBlock().certifiedBlock.toBuilder();
        forged.getBlockBuilder().getHeaderBuilder().setHeight(5);
        assertReachesTheHead(new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, forged.build()));
    }

    @Test
    public void joinsAtTheHeadWhenAnOldCheckpointIsGossipedAgain() {
        var old = checkpoint();
        for (var i = 0; i < 5; i++) {
            produce(10);
            checkpoint();
        }
        produce(3);
        assertReachesTheHead(old);
    }

    /** There are more blocks between checkpoints than a member looks through for one request */
    @Test
    public void joinsAtTheHeadWhenCheckpointsAreFarApart() {
        checkpoint();
        produce(2);
        var stale = produce(1);
        produce(150);
        checkpoint();
        produce(150);
        checkpoint();
        produce(130);
        assertReachesTheHead(stale);
    }

    /** A reply without room for all leaves out the last ones, so the order says which those are */
    @Test
    public void servesBlocksInTheOrderAskedFor() {
        checkpoint();
        produce(3);
        var last = chain.getLastBlock();
        var head = last.height();
        start(last);
        assertTrue(Utils.waitForCondition(20_000, 10, () -> head.equals(joiner.currentHeight())), joiner.logState());
        for (boolean lowestFirst : new boolean[] { true, false }) {
            var reply = joiner.fetchBlocks(BlockReplication.newBuilder()
                                                           .setBlocksBff(new BloomFilter.ULongBloomFilter(1L, 1, 0.1)
                                                                         .toBff())
                                                           .setFrom(head.longValue())
                                                           .setTo(head.longValue() - 2)
                                                           .setLowestFirst(lowestFirst)
                                                           .build());
            assertEquals(3, reply.getBlocksCount());
            assertEquals(lowestFirst ? head.longValue() - 2 : head.longValue(),
                         reply.getBlocks(0).getBlock().getHeader().getHeight());
        }
    }

    /** Another joining node would count such a block as held by this one, and take the others for all there are */
    @Test
    public void servesNoBlocksBeforeItHasAppliedAny() {
        checkpoint();
        produce(2);
        var head = chain.getLastBlock();
        var block = head.certifiedBlock.toBuilder();
        block.getBlockBuilder()
             .getHeaderBuilder()
             .setHeight(head.height().longValue() + 3)
             .setPrevious(DigestAlgorithm.DEFAULT.getOrigin().prefix("forged").toDigeste());
        var forged = new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, block.build());
        var served = new AtomicBoolean();
        var looked = new AtomicBoolean();
        beforeSync = () -> {
            var none = new BloomFilter.ULongBloomFilter(1L, 100, 0.00001);
            var reply = joiner.fetchBlocks(BlockReplication.newBuilder()
                                                           .setBlocksBff(none.toBff())
                                                           .setFrom(head.height().longValue() + 10)
                                                           .setTo(0)
                                                           .build());
            if (joiner.currentHeight() == null) {
                if (reply.getBlocksCount() > 0) {
                    served.set(true);
                }
                if (!anchorsAsked.isEmpty()) { // the block it joins from is in its store
                    looked.set(true);
                }
            }
        };
        start(forged);
        assertTrue(Utils.waitForCondition(20_000, 10,
                                          () -> joiner.getCurrentState() == Combine.Mercantile.OPERATIONAL),
                   joiner.logState());
        assertTrue(looked.get(), "asked while it had blocks to apply");
        assertFalse(served.get(), "serves blocks it has not applied");
        assertTrue(Utils.waitForCondition(10_000, 10, () -> head.height().equals(joiner.currentHeight())),
                   "members: " + head.height() + " joiner: " + joiner.currentHeight());
    }

    /** The members do not answer at first, and make no more blocks */
    @Test
    public void triesAgainWithoutHearingOfAnotherBlock() {
        checkpoint();
        var heard = produce(3);
        var refused = new AtomicBoolean();
        serveSync = initial -> {
            if (joiner.asyncOperationState().getBootstrapRestarts() == 0) {
                refused.set(true);
                throw new IllegalStateException("not now");
            }
            return initial;
        };
        assertReachesTheHead(heard);
        assertTrue(refused.get());
    }

    @Test
    public void aCheckpointWithAMalformedHashDoesNotStopTheJoiner() throws Exception {
        assertJoinsDespite(cb -> {
            if (!cb.getBlock().hasCheckpoint()) {
                return cb; // a changed genesis is no vote, and its checkpoint is not looked at
            }
            var changed = cb.toBuilder();
            changed.getBlockBuilder().getHeaderBuilder().setLastCheckpointHash(
            Digeste.newBuilder().setType(DigestAlgorithm.DEFAULT.digestCode())); // without the hash itself
            return changed.build();
        });
    }

    /** Silence does not say that there is nothing above the checkpoint */
    @Test
    public void joinsAtTheHeadWhenNoMemberAnswersAtFirst() {
        checkpoint();
        var heard = produce(110);
        var unanswered = new AtomicInteger(12);
        serveBlocks = blocks -> {
            if (unanswered.getAndDecrement() > 0) {
                throw new IllegalStateException("not now");
            }
            return blocks;
        };
        assertReachesTheHead(heard);
    }

    /** A member that is joining as well holds no blocks, which does not say that there are none above the checkpoint */
    @Test
    public void joinsAtTheHeadWhenOtherJoinersAnswerFirst() {
        checkpoint();
        var heard = produce(110);
        var joining = new AtomicInteger(12);
        serveBlocks = blocks -> joining.getAndDecrement() > 0 ? Blocks.getDefaultInstance() : blocks;
        assertReachesTheHead(heard);
    }

    /** Blocks keep coming, some in every round of the election */
    @Test
    public void joinsWhileTheChainGrows() throws Exception {
        joinsWhileTheChainGrows(Integer.MAX_VALUE);
    }

    @Test
    public void joinsWhileTheChainGrowsAndIsCollected() throws Exception {
        joinsWhileTheChainGrows(10);
    }

    private void joinsWhileTheChainGrows(int period) throws Exception {
        attempts = null;
        checkpoint();
        var heard = produce(3);
        gossiping.set(true);
        var stop = new AtomicBoolean();
        start(heard);
        var producer = Thread.ofPlatform().start(() -> {
            for (var made = 1; !stop.get(); made++) {
                synchronized (this) {
                    if (made % period == 0) {
                        checkpoint();
                    } else {
                        produce(1);
                    }
                }
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        try {
            assertTrue(Utils.waitForCondition(15_000, 10,
                                              () -> joiner.getCurrentState() == Combine.Mercantile.OPERATIONAL),
                       joiner.logState());
        } finally {
            stop.set(true);
            producer.join();
        }
        assertAtTheHead();
    }

    /** Between the vote and the look above it, the members reach checkpoints beyond what one request looks through */
    @Test
    public void joinsAtTheHeadWhenTheMembersLeaveTheCheckpointBehind() {
        checkpoint();
        var heard = produce(3);
        var once = new AtomicBoolean(true);
        serveBlocks = blocks -> {
            synchronized (this) {
                if (once.getAndSet(false)) {
                    for (var i = 0; i < 3; i++) {
                        produce(150);
                        checkpoint();
                    }
                    produce(3);
                }
            }
            return blocks;
        };
        assertReachesTheHead(heard);
    }

    /** One member can make up any number of blocks of a view to come, which cannot be told from genuine ones yet */
    @Test
    public void aFloodOfForgedBlocksDoesNotStopTheJoiner() {
        attempts = null;
        checkpoint();
        var heard = produce(3);
        var once = new AtomicBoolean(true);
        beforeSync = () -> {
            if (!anchorsAsked.isEmpty() && once.getAndSet(false)) {
                flood();
                gossiping.set(true);
                produce(5);
            }
        };
        start(heard);
        assertTrue(Utils.waitForCondition(30_000, 10,
                                          () -> joiner.getCurrentState() == Combine.Mercantile.OPERATIONAL),
                   joiner.logState());
        assertAtTheHead();
        flood();
        produce(5);
        assertAtTheHead();
    }

    private void flood() {
        var head = chain.getLastBlock();
        for (var i = 0; i < 2_000; i++) {
            var block = head.certifiedBlock.toBuilder();
            block.getBlockBuilder().getHeaderBuilder().setHeight(1_000_000 + i).setLastReconfig(999_999);
            gossip(new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, block.build()));
        }
    }

    /** The chain from the checkpoint to the block joined from is longer than the queue for blocks that come by gossip */
    @Test
    public void appliesMoreBlocksThanTheQueueHolds() {
        checkpoint();
        assertReachesTheHead(produce(1_200));
    }

    private void assertAtTheHead() {
        assertTrue(Utils.waitForCondition(10_000, 10,
                                          () -> chainState.getHead().height().equals(joiner.currentHeight())),
                   "members: " + chainState.getHead().height() + " joiner: " + joiner.currentHeight());
    }

    /** No chain can be followed down from such a block. There can be any number of them */
    @Test
    public void blocksThatCannotBeReadDoNotStopTheJoiner() {
        checkpoint();
        produce(3);
        var head = chain.getLastBlock();
        var next = new AtomicInteger();
        Runnable forge = () -> {
            for (var height : new long[] { 2, head.height().longValue() + 10 + next.incrementAndGet() }) {
                var block = head.certifiedBlock.toBuilder();
                block.getBlockBuilder()
                     .getHeaderBuilder()
                     .setHeight(height)
                     .setPrevious(Digeste.newBuilder().setType(99));
                gossip(new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, block.build()));
            }
        };
        beforeSync = forge;
        join();
        forge.run();
        joiner.start();
        assertTrue(Utils.waitForCondition(30_000, 10, () -> head.height().equals(joiner.currentHeight())),
                   joiner.logState());
        assertEquals(0, joiner.asyncOperationState().getBootstrapRestarts());
    }

    /** Nobody gossips these blocks any more. There are more of them than a member sends at once, across two views */
    @Test
    public void aRunningNodeGetsTheBlocksItMissed() {
        joinAtTheHead();
        gossiping.set(false);
        produce(50);
        newConsensusKeys();
        produce(120);
        gossip(chain.getLastBlock());
        assertCatchesUp();
    }

    /** The members have nothing for it at first, and then one of them strips the certifications of all it sends */
    @Test
    public void aRunningNodeAsksUntilItGetsTheBlocksItMissed() {
        joinAtTheHead();
        gossiping.set(false);
        faultyDeed = cb -> cb.toBuilder().clearCertifications().build();
        var asked = new AtomicInteger();
        serveBlocks = blocks -> asked.incrementAndGet() <= 2 * VIEW_SIZE ? Blocks.getDefaultInstance() : blocks;
        produce(5);
        gossip(chain.getLastBlock());
        assertCatchesUp();
        assertTrue(asked.get() > 2 * VIEW_SIZE);
    }

    /** The first reply starts with the block that is missing, and goes on with copies nobody has certified */
    @Test
    public void aRunningNodeGetsTheCertifiedCopyOfABlockItRefused() {
        joinAtTheHead();
        var next = joiner.currentHeight().add(1).longValue();
        catchesUpDespite(cb -> height(cb) == next ? cb : cb.toBuilder().clearCertifications().build());
    }

    @Test
    public void aRunningNodeRefusesABlockWithAnUnknownField() {
        joinAtTheHead();
        catchesUpDespite(cb -> {
            var changed = cb.toBuilder();
            changed.getBlockBuilder().setUnknownFields(UNKNOWN);
            return changed.build();
        });
    }

    @Test
    public void aRunningNodeRefusesABlockWithAnUnknownFieldInItsHeader() {
        joinAtTheHead();
        catchesUpDespite(JoinerResynchronizationTest::withUnknownHeaderField);
    }

    @Test
    public void aRunningNodeRefusesABlockOfAnotherKind() {
        joinAtTheHead();
        catchesUpDespite(JoinerResynchronizationTest::ofAnotherKind);
    }

    @Test
    public void joinsDespiteBlocksOfAnotherKind() throws Exception {
        assertJoinsDespite(JoinerResynchronizationTest::ofAnotherKind);
    }

    @Test
    public void joinsDespiteUnknownFieldsInHeaders() throws Exception {
        assertJoinsDespite(JoinerResynchronizationTest::withUnknownHeaderField);
    }

    /** The node misses blocks, and the first member it asks does this to all of them */
    private void catchesUpDespite(UnaryOperator<CertifiedBlock> deed) {
        gossiping.set(false);
        var first = new AtomicBoolean(true);
        serveBlocks = blocks -> first.getAndSet(false) ? each(blocks, deed) : blocks;
        produce(10);
        gossip(chain.getLastBlock());
        assertCatchesUp();
        assertFalse(first.get());
    }

    private static CertifiedBlock withUnknownHeaderField(CertifiedBlock block) {
        var changed = block.toBuilder();
        changed.getBlockBuilder().getHeaderBuilder().setUnknownFields(UNKNOWN);
        return changed.build();
    }

    /** The bytes of the body, as those of another kind. The header and the certifications stay */
    private static CertifiedBlock ofAnotherKind(CertifiedBlock block) {
        var changed = block.toBuilder();
        var body = changed.getBlockBuilder();
        try {
            switch (body.getBodyCase()) {
            case EXECUTIONS -> body.setCheckpoint(Checkpoint.parseFrom(body.getExecutions().toByteString()));
            case CHECKPOINT -> body.setAssemble(Assemble.parseFrom(body.getCheckpoint().toByteString()));
            case RECONFIGURE -> body.setAssemble(Assemble.parseFrom(body.getReconfigure().toByteString()));
            case GENESIS -> body.setReconfigure(Reconfigure.parseFrom(body.getGenesis().toByteString()));
            default -> throw new IllegalStateException("No such block in this chain: " + body.getBodyCase());
            }
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException(e);
        }
        return changed.build();
    }

    /** The queue has no room for the genuine block of a height at which one member has made up as many as it holds */
    @Test
    public void aFloodAtOneHeightDoesNotStopTheJoiner() {
        attempts = null;
        checkpoint();
        var heard = produce(3);
        var once = new AtomicBoolean(true);
        beforeSync = () -> {
            if (!anchorsAsked.isEmpty() && once.getAndSet(false)) {
                forgeAt(chain.getLastBlock().height().longValue() + 3, 1000);
                gossiping.set(true);
                produce(8);
            }
        };
        start(heard);
        assertCatchesUp();
        assertFalse(once.get());
    }

    @Test
    public void aFloodAtOneHeightDoesNotStopARunningNode() {
        joinAtTheHead();
        gossiping.set(false);
        var from = chain.getLastBlock().height();
        var flooded = from.add(3);
        forgeAt(flooded.longValue(), 1000);
        produce(8);
        for (var height = from.add(1); height.compareTo(chain.getLastBlock().height()) <= 0; height = height.add(1)) {
            // The consumer takes a block from the queue at a time, so whether this one finds room is a matter of timing
            if (!height.equals(flooded)) {
                gossip(new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, memberStore.getCertifiedBlock(height)));
            }
        }
        assertCatchesUp();
    }

    private void joinAtTheHead() {
        attempts = null;
        checkpoint();
        start(produce(3));
        gossiping.set(true);
        assertTrue(Utils.waitForCondition(30_000, 10,
                                          () -> joiner.getCurrentState() == Combine.Mercantile.OPERATIONAL),
                   joiner.logState());
        assertCatchesUp();
        viewChange();
        produce(1);
        assertCatchesUp(); // and is now in a view it was told of as it ran
    }

    /** A view of the same members, who sign the blocks after it with other keys */
    private void newConsensusKeys() {
        var keys = new LinkedHashMap<SigningMember, KeyPair>();
        consensusKeys.keySet().forEach(m -> keys.put(m, SignatureAlgorithm.DEFAULT.generateKeyPair(entropy)));
        accept(chain.viewChange(Reconfigure.newBuilder()
                                           .setId(DigestAlgorithm.DEFAULT.getOrigin().prefix("next view").toDigeste())
                                           .addAllJoins(keys.entrySet()
                                                            .stream()
                                                            .map(e -> join(e.getKey(), e.getValue()))
                                                            .toList())
                                           .build()).getLastBlock());
        consensusKeys.putAll(keys);
    }

    private static long height(CertifiedBlock block) {
        return block.getBlock().getHeader().getHeight();
    }

    private void assertCatchesUp() {
        assertTrue(Utils.waitForCondition(45_000, 10,
                                          () -> chain.getLastBlock().height().equals(joiner.currentHeight())),
                   () -> "members: " + chain.getLastBlock().height() + " joiner: " + joiner.logState());
        assertFalse(joinerFailed.isDone());
        var executed = List.copyOf(applied); // the last one can still be on its way
        assertEquals(executed.stream().distinct().sorted().toList(), executed, "each block is applied once, in order");
    }

    /** Blocks of one height that claim a view made just below it, whose committee cannot be known yet */
    private void forgeAt(long height, int count) {
        var last = chain.getLastBlock();
        for (var i = 0; i < count; i++) {
            var block = last.certifiedBlock.toBuilder();
            block.getBlockBuilder()
                 .getHeaderBuilder()
                 .setHeight(height)
                 .setLastReconfig(height - 1)
                 .setPrevious(DigestAlgorithm.DEFAULT.getOrigin().prefix("forged" + i).toDigeste());
            gossip(new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, block.build()));
        }
    }

    private void assertReachesTheHead(HashedCertifiedBlock heard) {
        start(heard);
        assertTrue(Utils.waitForCondition(30_000, 10,
                                          () -> joiner.getCurrentState() == Combine.Mercantile.OPERATIONAL),
                   joiner.logState());
        assertEquals(checkpoints.currentCheckpoint().hash, joiner.getCheckpointManager().currentCheckpoint().hash);
        gossiping.set(true);
        produce(5);
        assertTrue(Utils.waitForCondition(10_000, 10,
                                          () -> chain.getLastBlock().height().equals(joiner.currentHeight())),
                   "members: " + chain.getLastBlock().height() + " joiner: " + joiner.currentHeight());
    }

    @Test
    public void failsAndStopsWhenTheBoundIsExhausted() {
        assertExhausts(3);
    }

    @Test
    public void failsAndStopsWhenTheDefaultBoundIsExhausted() {
        attempts = null;
        assertExhausts(Parameters.newBuilder().getMaxSyncAttempts());
    }

    /**
     * Anyone can gossip a block of any height. One member that keeps sending fabricated ones, each higher than the last,
     * costs the joiner an attempt and does not stop it.
     */
    @Test
    public void fabricatedHighBlocksDoNotStopTheJoiner() {
        var current = checkpoint();
        produce(2);
        var head = chain.getLastBlock();
        var height = new AtomicLong(10_000);
        Supplier<HashedCertifiedBlock> fabricated = () -> {
            var block = head.certifiedBlock.toBuilder();
            block.getBlockBuilder().getHeaderBuilder().setHeight(height.incrementAndGet());
            return new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, block.build());
        };
        beforeSync = () -> gossip(fabricated.get());
        var first = fabricated.get();
        start(first);

        assertSynchronized(first, current);
    }

    /** The members have made more blocks since the checkpoint than one of them looks through for a request */
    @Test
    public void electsAnAnchorFarAboveTheCheckpoint() {
        var stale = staleAnchor();
        var current = checkpoints.currentCheckpoint();
        produce(230);
        start(stale);

        assertSynchronized(stale, current);
    }

    /**
     * The hash of a block does not cover its certifications. One faulty member answers with genuine blocks it has
     * stripped of them. Which member the joiner hears first is random, so it joins a number of times.
     */
    @Test
    public void oneMemberThatStripsCertificationsDoesNotStopTheJoiner() throws Exception {
        assertJoinsDespite(cb -> cb.toBuilder().clearCertifications().build());
    }

    /** One member's word is not taken, and an anchor chain which cannot be completed is not the joiner's failure */
    @Test
    public void anAnchorChainThatDoesNotLinkIsTriedAgain() {
        checkpoint();
        produce(2);
        viewChange();
        checkpoint();
        var anchor = produce(3);
        serveBlocks = blocks -> tamper(blocks, anchor.height().subtract(1),
                                       header -> header.setPrevious(DigestAlgorithm.DEFAULT.getOrigin().toDigeste()));
        start(anchor);

        assertTriedAgain();
    }

    /**
     * The joiner holds a block which does not link into the chain of its anchor. Nothing has been applied, so the chain
     * which does not validate is discarded, not terminal.
     */
    @Test
    public void anAnchorChainThatDoesNotValidateIsTriedAgain() {
        checkpoint();
        produce(2);
        viewChange();
        checkpoint();
        var held = produce(2);
        var anchor = produce(2);
        join();
        joiner.getBlockStore().put(unlinked(held));
        start(anchor);

        assertTriedAgain();
    }

    @Test
    public void aViewChainThatDoesNotLinkIsTriedAgain() {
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

        assertTriedAgain();
    }

    @Test
    public void aViewChainThatDoesNotValidateIsTriedAgain() {
        produce(2);
        viewChange();
        var earlier = chain.getLastBlock();
        produce(2);
        viewChange();
        produce(2);
        checkpoint();
        var anchor = produce(3);
        join();
        joiner.getBlockStore().put(unlinked(earlier));
        start(anchor);

        assertTriedAgain();
    }

    @Test
    public void aViewChainBlockNoMemberCertifiesIsTriedAgain() {
        produce(2);
        viewChange();
        var earlier = chain.getLastBlock();
        produce(2);
        viewChange();
        produce(2);
        checkpoint();
        var anchor = produce(3);
        serveViewChain = blocks -> each(blocks, cb -> uncertified(cb, earlier.height()));
        serveBlocks = serveViewChain;
        start(anchor);

        assertTriedAgain();
    }

    @Test
    public void aCheckpointNoMemberCertifiesIsTriedAgain() {
        produce(2);
        viewChange();
        produce(2);
        var checkpoint = checkpoint();
        var anchor = produce(3);
        serveSync = initial -> initial.toBuilder()
                                      .setCheckpoint(uncertified(initial.getCheckpoint(), checkpoint.height()))
                                      .build();
        serveBlocks = blocks -> each(blocks, cb -> uncertified(cb, checkpoint.height()));
        start(anchor);

        assertTriedAgain();
    }

    /**
     * A node which stored the genesis block, and stopped before it had gone on, goes on from there with the blocks of the
     * members. It has nothing to synchronize.
     */
    @Test
    public void aJoinerWithAStoredGenesisDoesNotHang() {
        produce(2);
        viewChange();
        produce(2);
        checkpoint();
        var anchor = produce(3);
        var seen = ConcurrentHashMap.<Long>newKeySet();
        beforeSync = () -> anchorsAsked.forEach(asked -> {
            if (seen.add(asked)) {
                gossip(produce(1));
            }
        });
        join();
        joiner.getBlockStore().put(chain.getGenesis());
        start(anchor);

        assertTrue(Utils.waitForCondition(50_000, 10, () -> joinerFailed.isDone()
        || joiner.currentHeight().compareTo(anchor.height()) >= 0), joiner.logState());
        assertFalse(joinerFailed.isDone(), joiner.logState());
        assertEquals(Combine.Mercantile.OPERATIONAL, joiner.getCurrentState());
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

    @Test
    public void anAbandonedAssemblyLeavesNoCheckpointSegments() throws Exception {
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
        // one of the two segments is served, so the assembly starts and cannot finish
        serveSegments = request -> CheckpointSegments.newBuilder()
                                                     .addAllSegments(new CheckpointState(current.block.getCheckpoint(),
                                                                                         segments).fetchSegments(
                                                     BloomFilter.from(request.getCheckpointSegments()), 10)
                                                                                                 .stream()
                                                                                                 .filter(
                                                                                                 slice -> slice.getIndex()
                                                                                                 == 0)
                                                                                                 .toList())
                                                     .build();
        var written = new AtomicBoolean();
        serveBlocks = blocks -> {
            written.compareAndSet(false, !joiner.getBlockStore().createCheckpoint(current.height()).isEmpty());
            return blocks;
        };
        start(anchor);

        assertTrue(Utils.waitForCondition(30_000, 10, () -> joiner.asyncOperationState().getBootstrapRestarts() == 1
        && joiner.getCurrentState() == Combine.Mercantile.RECOVERING), "state: " + joiner.getCurrentState());
        assertTrue(joiner.getBlockStore().createCheckpoint(current.height()).isEmpty(),
                   "the segments of the abandoned attempt are discarded");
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

    /**
     * A joiner which cannot complete any anchor tries as many as its bound allows, then fails: it reports the failure
     * once, completes onFailure and stops.
     */
    private void assertExhausts(int bound) {
        var stale = staleAnchor();
        // no anchor can be completed: nobody has the certifications of the checkpoint
        var checkpoint = checkpoints.currentCheckpoint().height();
        serveSync = initial -> initial.toBuilder()
                                      .setCheckpoint(uncertified(initial.getCheckpoint(), checkpoint))
                                      .build();
        serveBlocks = blocks -> each(blocks, cb -> uncertified(cb, checkpoint));
        var seen = ConcurrentHashMap.<Long>newKeySet();
        beforeSync = () -> anchorsAsked.forEach(asked -> {
            if (seen.add(asked)) {
                gossip(produce(1));
            }
        });
        var errors = new ListAppender<ILoggingEvent>();
        errors.addFilter(new ThresholdFilter());
        var logger = (Logger) LoggerFactory.getLogger("com.hellblazer.delos.choam.CHOAM");
        errors.start();
        logger.addAppender(errors);
        try {
            start(stale);

            assertTrue(Utils.waitForCondition(50_000, 10, joinerFailed::isDone),
                       "state: %s restarts: %s".formatted(joiner.getCurrentState(),
                                                          joiner.asyncOperationState().getBootstrapRestarts()));
            assertEquals(bound, joiner.asyncOperationState().getBootstrapRestarts());
            assertEquals(bound, anchorsAsked.size(), "anchors tried: " + anchorsAsked);
            assertEquals(Combine.Mercantile.PROTOCOL_FAILURE, joiner.getCurrentState());
            assertFalse(joiner.controlState().isStarted(), "an exhausted joiner stops");
            assertEquals(List.of(), applied, "nothing from an abandoned attempt is applied");
            var reported = List.copyOf(errors.list).stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertEquals(1, reported.size(), "errors: " + reported);
        } finally {
            logger.detachAppender(errors);
        }
    }

    /** Join a number of times, while one member does this to every block it answers with */
    private void assertJoinsDespite(UnaryOperator<CertifiedBlock> deed) throws Exception {
        for (var i = 0; i < 10; i++) {
            if (i > 0) {
                after();
                routers.clear();
                applied.clear();
                joiner = null;
                before();
            }
            produce(2);
            viewChange();
            produce(2);
            viewChange();
            produce(2);
            var current = checkpoint();
            produce(3);
            faultyDeed = deed;
            start(chain.getLastBlock());

            waitForSynchronization();
            assertEquals(current.hash, joiner.getCheckpointManager().currentCheckpoint().hash);
            assertFalse(joinerFailed.isDone());
            assertEquals(0, joiner.asyncOperationState().getBootstrapRestarts());
        }
    }

    private static Blocks each(Blocks blocks, UnaryOperator<CertifiedBlock> change) {
        return Blocks.newBuilder().addAllBlocks(blocks.getBlocksList().stream().map(change).toList()).build();
    }

    private void assertTriedAgain() {
        assertTrue(Utils.waitForCondition(30_000, 10, () -> joinerFailed.isDone()
        || (joiner.asyncOperationState().getBootstrapRestarts() == 1
        && joiner.getCurrentState() == Combine.Mercantile.RECOVERING)), "state: " + joiner.getCurrentState());
        assertFalse(joinerFailed.isDone(), "nothing has been applied, the joiner tries again");
        assertEquals(List.of(), applied);
    }

    /** The block, carrying a different body hash: nothing above it names it */
    private HashedCertifiedBlock unlinked(HashedCertifiedBlock block) {
        var header = block.block.getHeader()
                                .toBuilder()
                                .setBodyHash(DigestAlgorithm.DEFAULT.getOrigin().prefix("unlinked").toDigeste());
        return new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, block.certifiedBlock.toBuilder()
                                                                                     .setBlock(block.block.toBuilder()
                                                                                                          .setHeader(
                                                                                                          header))
                                                                                     .build());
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

    private Concierge concierge(boolean faulty) {
        return new Concierge() {
            @Override
            public CheckpointSegments fetch(CheckpointReplication request, Digest from) {
                return serveSegments.apply(request);
            }

            @Override
            public FoundingAnswer found(FoundingQuery query, Digest from) {
                return FoundingAnswer.getDefaultInstance();
            }

            @Override
            public Blocks fetchBlocks(BlockReplication request, Digest from) {
                BloomFilter<ULong> have = BloomFilter.from(request.getBlocksBff());
                var blocks = Blocks.newBuilder();
                memberStore.fetchBlocks(have, blocks, 100, ULong.valueOf(request.getFrom()),
                                        ULong.valueOf(request.getTo()), request.getLowestFirst());
                return done(faulty, serveBlocks.apply(blocks.build()));
            }

            @Override
            public Blocks fetchViewChain(BlockReplication request, Digest from) {
                BloomFilter<ULong> have = BloomFilter.from(request.getBlocksBff());
                var blocks = Blocks.newBuilder();
                memberStore.fetchViewChain(have, blocks, 100, ULong.valueOf(request.getFrom()),
                                           ULong.valueOf(request.getTo()));
                return done(faulty, serveViewChain.apply(blocks.build()));
            }

            @Override
            public com.google.protobuf.Empty join(SignedViewMember nextView, Digest from) {
                return com.google.protobuf.Empty.getDefaultInstance();
            }

            @Override
            public Initial sync(Synchronize request, Digest from) {
                synchronized (JoinerResynchronizationTest.this) {
                    if (request.getHeight() != ULong.MAX.longValue()) { // not the vote for the latest checkpoint
                        anchorsAsked.add(request.getHeight());
                    }
                    beforeSync.run();
                    var initial = serveSync.apply(recovery.buildSyncState(request, from)).toBuilder();
                    if (faulty) {
                        initial.setGenesis(faultyDeed.apply(initial.getGenesis()));
                        if (initial.hasCheckpoint()) {
                            initial.setCheckpoint(faultyDeed.apply(initial.getCheckpoint()))
                                   .setCheckpointView(faultyDeed.apply(initial.getCheckpointView()));
                        }
                    }
                    return initial.build();
                }
            }
        };
    }

    private Blocks done(boolean faulty, Blocks blocks) {
        return faulty ? each(blocks, faultyDeed) : blocks;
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

    private static class ThresholdFilter extends Filter<ILoggingEvent> {
        @Override
        public FilterReply decide(ILoggingEvent event) {
            return event.getLevel().isGreaterOrEqual(Level.ERROR) ? FilterReply.NEUTRAL : FilterReply.DENY;
        }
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
                                .setCheckpointer(HeldCheckpointTest::noState)
                                .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                .setRestorer(RuntimeParameters.NOOP_RESTORER);
    }

    private void start(HashedCertifiedBlock anchor) {
        join();
        gossip(anchor);
        joiner.start();
    }

    private CertifiedBlock uncertified(CertifiedBlock block, ULong height) {
        return block.getBlock().getHeader().getHeight() == height.longValue() ? block.toBuilder()
                                                                                    .clearCertifications()
                                                                                    .build() : block;
    }

    private void join() {
        if (joiner == null) {
            joiner = joining.apply(attempts);
        }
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
