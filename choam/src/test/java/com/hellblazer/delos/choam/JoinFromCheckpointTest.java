/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.StringValue;
import com.google.protobuf.UnknownFieldSet;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.comm.TerminalClient;
import com.hellblazer.delos.choam.comm.TerminalServer;
import com.hellblazer.delos.choam.comm.Submitter;
import com.hellblazer.delos.choam.comm.TxnSubmission;
import com.hellblazer.delos.choam.comm.TxnSubmitClient;
import com.hellblazer.delos.choam.comm.TxnSubmitServer;
import com.hellblazer.delos.choam.fsm.Combine.Mercantile;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.*;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.HexBloom;
import com.hellblazer.delos.choam.support.CheckpointAssemblerTest;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.MessageAdapter;
import com.hellblazer.delos.membership.messaging.beg.MessageBuffer;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.messaging.proto.AgedMessageOrBuilder;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.stubbing.Answer;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * A real CHOAM joins from a checkpoint, over the real block processor. The members are stubs that answer from one
 * certified chain, so which checkpoint each of them has reached, and which block the joiner takes as its anchor, are
 * set by the test and not by timing.
 * <p>
 * The replicated state is a list of the transactions executed. A joiner that skips a block, or applies one twice, ends
 * with a different list.
 * <pre>
 *  0 genesis   1 checkpoint   2 txn   3 view      4 txn    5 txn    6 CHECKPOINT (preceding)
 *  7 txn       8 view         9 txn  10 CHECKPOINT (latest)  11 txn  12 txn  13 view
 * </pre>
 *
 * @author hal.hildebrand
 */
public class JoinFromCheckpointTest {
    private static final int             CARDINALITY = 5;
    private static final int             DEADLINE_MS = 60_000;
    private static final int             PRECEDING   = 6;
    private static final int             LATEST      = 10;
    private static final int             LAST        = 13;
    private static final DigestAlgorithm ALGO        = DigestAlgorithm.DEFAULT;
    private static final Digeste         MALFORMED   = Digeste.newBuilder().setType(99).build();

    private final List<String>                     ledger   = new ArrayList<>();
    private final List<String>                     replica  = Collections.synchronizedList(new ArrayList<>());
    private final List<Long>                       applied  = Collections.synchronizedList(new ArrayList<>());
    private final List<Long>                       restored = Collections.synchronizedList(new ArrayList<>());
    private final Map<Member, KeyPair>             keys     = new HashMap<>();
    private final Map<Member, Voter>               voters   = new HashMap<>();
    private final List<Router>                     routers  = new ArrayList<>();
    private final List<BoundedEpidemicGossip>      gossips  = new ArrayList<>();
    private final List<Message>                    gossiped = new CopyOnWriteArrayList<>();
    private       List<SigningMember>              members;
    private       List<SigningMember>              committee;
    private       StaticContext<Member>            context;
    private       BlockStore                       store;
    private       BlockChainStateHolder            chainState;
    private       CheckpointManagerImpl            checkpoints;
    private       HashedCertifiedBlock             head;
    private       HashedCertifiedBlock             view;
    private       Parameters.Builder               params;
    private       ExecutorService                  executor;
    private       Router                           joinerRouter;
    private       CHOAM                            joiner;
    private       HashedCertifiedBlock             offered;

    @BeforeEach
    public void before() throws Exception {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(ALGO), entropy);
        members = IntStream.range(0, CARDINALITY)
                           .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                           .toList();
        committee = members.subList(0, CARDINALITY - 1);
        committee.forEach(m -> keys.put(m, SignatureAlgorithm.DEFAULT.generateKeyPair(entropy)));
        context = new StaticContext<>(ALGO.getOrigin(), 0.2, new ArrayList<Member>(members), 3);
        params = Parameters.newBuilder()
                           .setGossipDuration(Duration.ofMillis(5))
                           .setMaxSyncAttempts(3)
                           // so that a checkpoint takes more than one reply to assemble
                           .setCheckpointSegmentSize(2)
                           .setProducer(Parameters.ProducerParameters.newBuilder()
                                                                     .setGossipDuration(Duration.ofMillis(5))
                                                                     .build());
        params.getProducer().ethereal().setSigner(members.getLast());
        params.setFounding(Founding.of(committee, ALGO.getOrigin(), ALGO.getOrigin()));

        store = new MVBlockStore(ALGO, new MVStore.Builder().open());
        chainState = new BlockChainStateHolder(ALGO, 100);
        var memberParams = params.build(runtime(members.getFirst()).build());
        checkpoints = new CheckpointManagerImpl(store, memberParams);

        var origin = new HashedCertifiedBlock.NullBlock(ALGO);
        head = view = new HashedCertifiedBlock(ALGO, CertifiedBlock.newBuilder()
                                                                   .setBlock(
                                                                   CHOAM.genesis(memberParams.genesisViewId(),
                                                                                 founders(memberParams.genesisViewId()), origin,
                                                                                 origin, memberParams, origin,
                                                                                 CHOAM.toGenesisData(List.of(
                                                                                 StringValue.of("schema")))))
                                                                   .build());
        store.put(head);
        chainState.setGenesis(head);
        checkpoints.updateCheckpoint(head);

        checkpoint();
        transaction();
        viewChange();
        transaction();
        transaction();
        checkpoint();
        transaction();
        viewChange();
        transaction();
        checkpoint();
        transaction();
        transaction();
        viewChange();
        assertEquals(LAST, head.height().longValue());

        final var prefix = UUID.randomUUID().toString();
        for (var member : committee) {
            var voter = new Voter(memberParams);
            voter.reached(LATEST);
            voters.put(member, voter);
            var router = router(prefix, member);
            router.create(member, context.getId(), (Concierge) voter, ConciergeService.class.getCanonicalName(),
                          r -> new TerminalServer(router.getClientIdentityProvider(), null, r),
                          TerminalClient.getCreate(null), Terminal.getLocalLoopback(member, voter));
            router.start();
        }
        joinerRouter = router(prefix, members.getLast());
        joinerRouter.start();
    }

    @AfterEach
    public void after() {
        if (joiner != null) {
            joiner.stop();
        }
        gossips.forEach(BoundedEpidemicGossip::stop);
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
        executor.shutdownNow();
    }

    /** Such a field changes the hash of the block */
    @Test
    public void aBlockHasNothingButItsHeaderAndBody() {
        var genuine = block(LATEST + 1).block;
        assertTrue(HashedBlock.hasOwnBody(genuine, ALGO));
        assertFalse(HashedBlock.hasOwnBody(genuine.toBuilder()
                                                  .setUnknownFields(UnknownFieldSet.newBuilder()
                                                                                   .mergeVarintField(1000, 1)
                                                                                   .build())
                                                  .build(), ALGO));
    }

    /** The certifications cover the header, and the bytes of one kind of body can parse as another */
    @Test
    public void headerNamesTheKindOfTheBody() throws Exception {
        var tried = 0;
        for (var height = 0L; height <= LAST; height++) {
            var genuine = block(height).block;
            var kind = Block.getDescriptor().findFieldByNumber(genuine.getBodyCase().getNumber());
            var bytes = ((Message) genuine.getField(kind)).toByteString();
            for (var other : Block.getDescriptor().getOneofs().getFirst().getFields()) {
                if (other.equals(kind)) {
                    continue;
                }
                Message body;
                try {
                    body = Block.newBuilder().newBuilderForField(other).mergeFrom(bytes).build();
                } catch (InvalidProtocolBufferException e) {
                    continue;
                }
                assertFalse(HashedBlock.hasOwnBody(genuine.toBuilder().setField(other, body).build(), ALGO),
                            kind.getName() + " as " + other.getName());
                tried++;
            }
        }
        assertTrue(tried > 0, "no body parses as another kind");
    }

    @Test
    public void aBlockHasABody() {
        var none = Block.newBuilder();
        none.getHeaderBuilder().setBodyHash(HashedBlock.hashBody(none.build(), ALGO).toDigeste());
        assertFalse(HashedBlock.hasOwnBody(none.build(), ALGO));
    }

    @Test
    public void genesisNamesItsTransactionsAndFoundation() {
        var genuine = block(0).block;
        assertTrue(HashedBlock.hasOwnBody(genuine, ALGO));
        var transactions = genuine.toBuilder();
        transactions.getGenesisBuilder().clearInitialize();
        assertFalse(HashedBlock.hasOwnBody(transactions.build(), ALGO));
        var foundation = genuine.toBuilder();
        foundation.getGenesisBuilder()
                  .setFoundation(FoundationSeal.newBuilder().setSignature(Sig.newBuilder().setCode(1)));
        assertFalse(HashedBlock.hasOwnBody(foundation.build(), ALGO));
    }

    /**
     * The bytes of a genesis body without transactions parse as an initial view. A header that names the body does not
     * vouch for a genesis block with that view.
     */
    @Test
    public void initialViewMadeOfAGenesisBodyIsRefused() throws Exception {
        var body = block(0).block.getGenesis().toBuilder().clearInitialize().build();
        var genuine = Block.newBuilder().setHeader(header(body)).setGenesis(body).build();
        assertTrue(HashedBlock.hasOwnBody(genuine, ALGO));
        var view = Reconfigure.parseFrom(body.toByteString());
        assertEquals(body.toByteString(), view.toByteString());
        var forged = genuine.toBuilder().setGenesis(Genesis.newBuilder().setInitialView(view)).build();
        assertFalse(HashedBlock.hasOwnBody(forged, ALGO));
    }

    @Test
    public void anchoredOnCheckpoint() {
        joinAt(LATEST);
        assertReplayedFrom(LATEST);
    }

    @Test
    public void anchoredOnCheckpointNoVoterHasReached() {
        voters.values().forEach(v -> v.reached(PRECEDING));
        joinAt(LATEST);
        assertReplayedFrom(PRECEDING);
    }

    @Test
    public void anchoredAfterCheckpoint() {
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
    }

    @Test
    public void anchoredAfterCheckpointNoVoterHasReached() {
        voters.values().forEach(v -> v.reached(PRECEDING));
        joinAt(LATEST + 1);
        assertReplayedFrom(PRECEDING);
    }

    /**
     * The members keep one checkpoint. The one the joiner was given is dropped before it has the state, so it asks
     * again and is given the next.
     */
    @Test
    public void joinsWhenTheCheckpointItWasGivenIsEvicted() {
        var evicted = new CountDownLatch(1);
        voters.values().forEach(v -> {
            v.reached(PRECEDING);
            v.evicted = PRECEDING;
            v.onEvicted = () -> {
                voters.values().forEach(voter -> voter.reached(LATEST)); // the checkpoint which replaced it
                evicted.countDown();
            };
        });
        joinAt(LATEST + 1);
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> evicted.getCount() == 0), joiner.logState());
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 50, () -> {
            joiner.blockChainState().addPending(block(LAST)); // the group keeps gossiping blocks
            return applied.contains((long) LAST);
        }), joiner.logState());
        assertReplayedFrom(LATEST);
    }

    /** The view it has joined can be a long one, so it does not wait for the next with what it submits */
    @Test
    public void submitsInTheViewItHasJoined() throws Exception {
        var submitted = new LinkedBlockingQueue<Transaction>();
        for (int i = 0; i < committee.size(); i++) {
            var member = committee.get(i);
            var router = routers.get(i);
            Submitter submitter = (transaction, _) -> {
                submitted.add(transaction);
                return SubmitResult.newBuilder().setResult(SubmitResult.Result.PUBLISHED).build();
            };
            router.create(member, context.getId(), submitter, TransSubmission.class.getCanonicalName(),
                          r -> new TxnSubmitServer(router.getClientIdentityProvider(), null, r),
                          TxnSubmitClient.getCreate(null), TxnSubmission.getLocalLoopback(member, submitter));
        }
        var blocks = LongStream.range(LATEST, LAST).mapToObj(this::block).toList();
        var before = new MVBlockStore(ALGO, new MVStore.Builder().open());
        LongStream.range(0, LAST).mapToObj(this::block).forEach(before::put);
        store = before; // the last block begins the next view, which is not yet
        joinWith(blocks);
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> failed() || applied.contains(LAST - 1L)),
                   "applied: " + applied + " " + joiner.logState());
        assertFalse(failed(), "Protocol failure, applied: " + applied);

        joiner.getSession().submit(StringValue.of("early"), Duration.ofSeconds(5));
        var transaction = submitted.poll(5, TimeUnit.SECONDS);
        assertNotNull(transaction, "Not submitted");
        assertEquals(StringValue.of("early"), StringValue.parseFrom(transaction.getContent()));
        assertFalse(applied.contains((long) LAST), "The next view has begun");
    }

    /** The members have accepted a further checkpoint than the block the joiner heard of. It joins from the latest */
    @Test
    public void heardOfABlockBeforeTheCheckpointEveryVoterHasReached() {
        joinAt(LATEST - 1);
        assertReplayedFrom(LATEST);
    }

    @Test
    public void oneVoterAhead() {
        voters.values().forEach(v -> v.reached(PRECEDING));
        voters.get(committee.getFirst()).reached(LATEST);
        joinAt(LATEST + 1);
        assertReplayedFrom(PRECEDING);
    }

    /**
     * The first member asked offers a checkpoint of its own making, later than the real one and certified by keys it
     * made up. It is at the height of the anchor, so there is no block between the two to give it away.
     */
    @Test
    public void refusesCheckpointOneVoterFabricates() throws Exception {
        for (var voter : voters.values()) {
            voter.fabricate(LATEST + 2);
        }
        var forger = forgeFirstReply();
        joinAt(LATEST + 2);
        assertReplayedFrom(LATEST);
        assertTrue(forger.get());
    }

    /**
     * Repeated, since the order in which the votes are counted is not that in which they arrive. The view of this
     * checkpoint is the first after genesis, so there is no view chain to fetch that would bring the real genesis along.
     */
    @RepeatedTest(20)
    public void refusesGenesisOneVoterFabricates() {
        for (var voter : voters.values()) {
            voter.reached(PRECEDING);
            voter.forgery = i -> i.toBuilder().setGenesis(forged(i.getGenesis())).build();
        }
        var forger = forgeFirstReply();
        joinAt(PRECEDING + 1);
        assertReplayedFrom(PRECEDING);
        assertTrue(forger.get());
    }

    /** A reply names a checkpoint before the one offered, under a digest algorithm that does not exist */
    @Test
    public void ignoresOfferThatDoesNotParse() {
        voters.values().forEach(v -> v.forgery = i -> {
            var offered = i.toBuilder();
            offered.getCheckpointBuilder().getBlockBuilder().getHeaderBuilder().setLastCheckpointHash(MALFORMED);
            return offered.build();
        });
        var forger = forgeFirstReply();
        joinAt(LATEST + 2);
        assertReplayedFrom(LATEST);
        assertTrue(forger.get());
    }

    /** A block that anyone can gossip, and that is the lowest the joiner has */
    @Test
    public void takesTheNextAnchorWhenOneDoesNotParse() {
        var anchor = block(LATEST + 2).certifiedBlock.toBuilder();
        anchor.getBlockBuilder().getHeaderBuilder().setPrevious(MALFORMED);
        joinWith(List.of(new HashedCertifiedBlock(ALGO, anchor.build()), block(LAST)));
        assertReplayedFrom(LATEST);
    }

    /** The first member asked sends each segment under the index of another, every time */
    @Test
    public void joinsWhenAMemberSwapsTheSegments() {
        firstAskedSends(s -> {
            var swapped = CheckpointSegments.newBuilder();
            for (int i = 0; i < s.getSegmentsCount(); i++) {
                swapped.addSegments(s.getSegments(i)
                                     .toBuilder()
                                     .setIndex(s.getSegments((i + 1) % s.getSegmentsCount()).getIndex()));
            }
            return swapped.build();
        });
    }

    /** The first member asked sends segments of its own making, every time, that the crown of the checkpoint does not tell from the genuine ones */
    @Test
    public void joinsWhenAMemberMakesUpSegments() {
        var crown = HexBloom.from(block(LATEST).block.getCheckpoint().getCrown());
        var made = CheckpointSegments.newBuilder().addSegments(CheckpointAssemblerTest.madeUp(0, crown)).build();
        firstAskedSends(_ -> made);
    }

    /** The joiner picks whom it asks, so it is not known before */
    private void firstAskedSends(UnaryOperator<CheckpointSegments> lie) {
        var liar = new AtomicReference<Voter>();
        voters.values().forEach(v -> v.sent = segments -> {
            liar.compareAndSet(null, v);
            return liar.get() == v ? lie.apply(segments) : segments;
        });
        joinAt(LATEST);
        assertReplayedFrom(LATEST);
        assertNotNull(liar.get());
    }

    /** The joiner samples some of the members, so the forger is the first it asks */
    private AtomicBoolean forgeFirstReply() {
        var forged = new AtomicBoolean();
        voters.values()
              .forEach(v -> v.initial = i -> forged.compareAndSet(false, true) ? v.forgery.apply(i) : i);
        return forged;
    }

    /** The first member asked for the blocks below the anchor answers with blocks that are not in its chain */
    @Test
    public void ignoresFabricatedAnchorChain() {
        var first = new AtomicBoolean(true);
        voters.values().forEach(v -> v.anchorChain = b -> first.compareAndSet(true, false) ? forged(b) : b);
        joinAt(LATEST + 2);
        assertReplayedFrom(LATEST);
        assertFalse(first.get());
    }

    @Test
    public void ignoresFabricatedViewChain() {
        var first = new AtomicBoolean(true);
        voters.values().forEach(v -> v.viewChain = b -> first.compareAndSet(true, false) ? forged(b) : b);
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        assertFalse(first.get());
    }

    /** The first block after the checkpoint is not certified, so nothing after the checkpoint can be applied */
    @Test
    public void joinsOnceASynchronizedBlockIsCertified() {
        var certified = block(LATEST + 1);
        uncertify(LATEST + 1);
        joinAt(LATEST + 2);
        assertRefusesAnchors();
        store.put(certified);
        assertTrue(joiner.blockChainState().addPending(block(LAST)));
        assertReplayedFrom(LATEST);
    }

    /**
     * The hash of a block does not cover its certifications, so a reply without them has the blocks that the anchor
     * names. Another member has the certifications.
     */
    @Test
    public void asksAnotherMemberForMissingCertifications() {
        var first = new AtomicBoolean(true);
        voters.values().forEach(v -> v.anchorChain = b -> first.compareAndSet(true, false) ? uncertified(b) : b);
        joinAt(LATEST + 3);
        assertReplayedFrom(LATEST);
        assertFalse(first.get());
    }

    @Test
    public void asksMembersForCertificationsOfTheAnchor() {
        joinWith(List.of(uncertified(block(LATEST + 1)), block(LATEST + 2), block(LAST)));
        assertReplayedFrom(LATEST);
    }

    /** Linked to the chain, and not certified by anyone. The members say which blocks they hold */
    @Test
    public void takesABlockTheMembersHoldWhenTheAnchorIsNotCertified() {
        joinWith(List.of(forgedAnchor(block(LATEST + 1).certifiedBlock)));
        assertReplayedFrom(LATEST);
    }

    /** It is linked to the chain, and sets up a view that has no members */
    @Test
    public void takesTheNextAnchorWhenOneSetsUpNoView() {
        var body = Reconfigure.getDefaultInstance();
        var previous = block(LATEST);
        var forged = Block.newBuilder()
                          .setHeader(HashedBlock.buildHeader(ALGO, body, previous.hash, ULong.valueOf(LATEST + 1),
                                                             previous.height(), previous.hash, ULong.valueOf(8),
                                                             block(8).hash))
                          .setReconfigure(body)
                          .build();
        joinWith(List.of(new HashedCertifiedBlock(ALGO, CertifiedBlock.newBuilder().setBlock(forged).build()),
                         block(LAST)));
        assertReplayedFrom(LATEST);
    }

    /** A member has the block that a made-up anchor names, and that block names one by a digest that does not exist */
    @Test
    public void takesTheNextAnchorWhenTheChainOfOneDoesNotParse() {
        voters.values().forEach(v -> v.reached(PRECEDING));
        var malformed = block(PRECEDING + 2).certifiedBlock.toBuilder();
        malformed.getBlockBuilder().getHeaderBuilder().setPrevious(MALFORMED);
        var below = new HashedCertifiedBlock(ALGO, malformed.build());
        var forged = block(PRECEDING + 3).certifiedBlock.toBuilder();
        forged.getBlockBuilder().getHeaderBuilder().setPrevious(below.hash.toDigeste());
        var anchor = new HashedCertifiedBlock(ALGO, forged.build());
        voters.values().forEach(v -> v.anchorChain = b -> {
            var held = joiner.getBlockStore();
            if (!anchor.hash.equals(held.hash(anchor.height()))) {
                return b;
            }
            var next = below.hash.equals(held.hash(below.height())) ? block(PRECEDING + 1) : below;
            return Blocks.newBuilder().addBlocks(next.certifiedBlock).build();
        });
        joinWith(List.of(anchor, block(LAST)));
        assertReplayedFrom(PRECEDING);
    }

    /**
     * A bootstrap that was cancelled neither goes on to ask the members nor has a say in what becomes of the joiner. No
     * member has the certifications of a block until the first one is cancelled.
     */
    @Test
    public void cancelledBootstrapEnds() {
        gossipEvery(Duration.ofMillis(100));
        var asked = new AtomicInteger();
        var lacking = new AtomicBoolean(true);
        voters.values().forEach(v -> v.anchorChain = b -> !lacking.get() ? b : each(b, cb ->
        cb.getBlock().getHeader().getHeight() == LATEST + 1 ? cb.toBuilder().clearCertifications().build() : cb));
        voters.values().forEach(v -> v.requested = r -> {
            if (r.getFrom() == LATEST + 1 && r.getTo() == LATEST + 1) {
                asked.incrementAndGet();
            }
        });
        joinWith(List.of(block(LATEST + 1)));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> asked.get() > 0), joiner.logState());
        joiner.recover(block(LAST));
        lacking.set(false);
        var cancelled = asked.get();
        assertReplayedFrom(LATEST);
        assertTrue(asked.get() <= cancelled + 1, "asked: " + asked.get() + " when cancelled: " + cancelled);
    }

    /** A node that is stopped while it joins has not failed */
    @Test
    public void stoppedBootstrapIsNoFailure() {
        gossipEvery(Duration.ofMillis(100));
        joinWith(List.of(forgedAnchor(block(LATEST + 1).certifiedBlock)));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> joiner.asyncOperationState().getBootstrapFuture()
        != null));
        var bootstrap = joiner.asyncOperationState().getBootstrapFuture();
        joiner.stop();
        assertTrue(bootstrap.isCancelled());
        assertFalse(failed());
        assertFalse(joiner.params().onFailure().isDone());
    }

    /** A committee is not replaced when the node cannot synchronize */
    @Test
    public void refusedRecoveryLeavesTheCommitteeAlone() {
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        var committee = joiner.committeeState().getCommittee();
        var combiner = new CombinerFSM(joiner, LoggerFactory.getLogger(JoinFromCheckpointTest.class));
        assertThrows(IllegalStateException.class, () -> combiner.recover(block(LAST)));
        assertSame(committee, joiner.committeeState().getCommittee());
    }

    /** The genuine body and the genuine link to the chain, with a header that no one has signed */
    private static HashedCertifiedBlock forgedAnchor(CertifiedBlock original) {
        var forged = original.toBuilder().clearCertifications();
        forged.getBlockBuilder().getHeaderBuilder().setLastCheckpoint(PRECEDING);
        return new HashedCertifiedBlock(ALGO, forged.build());
    }

    /**
     * Anyone can gossip a block, and the lowest the joiner has is its anchor. One that no member certifies, or that is
     * not in the chain, or that does not parse, is discarded for a later block.
     */
    @Test
    public void joinsFromLaterBlockWhenAnchorIsForged() {
        var uncertified = block(LATEST + 1).certifiedBlock.toBuilder().clearCertifications();
        uncertified.getBlockBuilder().getHeaderBuilder().setLastCheckpoint(PRECEDING);
        joinFromLaterBlockThan(uncertified.build());
    }

    @Test
    public void joinsFromLaterBlockWhenAnchorIsNotInTheChain() {
        var unlinked = block(LATEST + 1).certifiedBlock.toBuilder();
        unlinked.getBlockBuilder().getHeaderBuilder().setPrevious(ALGO.digest("forged").toDigeste());
        joinFromLaterBlockThan(unlinked.build());
    }

    @Test
    public void joinsFromLaterBlockWhenAnchorDoesNotParse() {
        var malformed = block(LATEST + 1).certifiedBlock.toBuilder();
        malformed.getBlockBuilder().getHeaderBuilder().setPrevious(MALFORMED);
        joinFromLaterBlockThan(malformed.build());
    }

    private void joinFromLaterBlockThan(CertifiedBlock anchor) {
        joinWith(List.of(new HashedCertifiedBlock(ALGO, anchor), block(LATEST + 2), block(LAST)));
        assertReplayedFrom(LATEST);
    }

    private static HashedCertifiedBlock uncertified(HashedCertifiedBlock block) {
        return new HashedCertifiedBlock(ALGO, block.certifiedBlock.toBuilder().clearCertifications().build());
    }

    private static Blocks uncertified(Blocks original) {
        return Blocks.newBuilder()
                     .addAllBlocks(original.getBlocksList()
                                           .stream()
                                           .map(b -> b.toBuilder().clearCertifications().build())
                                           .toList())
                     .build();
    }

    /** The group is at the first checkpoint. If this member joined from that it would wait for the next view */
    @Test
    public void goesOnFromTheGenesisInTheFirstInterval() {
        voters.values().forEach(v -> v.reached(1));
        joinAt(2);
        assertReplayed(List.of(), 0);
    }

    /**
     * No view change has happened when this checkpoint is made: its view is the one the genesis block sets up. Two of the
     * four members do not tell how far they are, which is too few to go on from the genesis.
     */
    @Test
    public void restoresCheckpointInGenesisView() {
        var i = new AtomicInteger();
        voters.values().forEach(v -> {
            v.reached(1);
            if (i.getAndIncrement() < 2) {
                v.initial = _ -> {
                    throw new IllegalStateException("too slow to answer");
                };
            }
        });
        joinAt(2);
        assertReplayedFrom(1);
    }

    /**
     * The blocks below the anchor and the view chain can both be complete before the state of the checkpoint is. Here
     * the members withhold the state until the joiner has validated the two.
     */
    @Test
    public void validatesChainsBeforeCheckpointIsAssembled() throws Exception {
        var validated = new CountDownLatch(2);
        Answer<?> validation = invocation -> {
            try {
                return invocation.callRealMethod();
            } finally {
                validated.countDown();
            }
        };
        voters.values().forEach(v -> v.withhold = validated);
        var joinerStore = spy(new MVBlockStore(ALGO, new MVStore.Builder().open()));
        doAnswer(validation).when(joinerStore).validateViewChain(any());
        doAnswer(validation).when(joinerStore).validate(any(), any());
        @SuppressWarnings("unchecked")
        CommonCommunications<Terminal, Concierge> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenAnswer(connect -> terminal(connect.getArgument(0, Member.class)));
        try (var scheduler = Executors.newScheduledThreadPool(CARDINALITY, Thread.ofVirtual().factory())) {
            var state = new Bootstrapper(block(LATEST + 2), params.build(runtime(members.getLast()).build()),
                                         joinerStore, comms, scheduler).synchronize()
                                                                       .get(DEADLINE_MS, TimeUnit.MILLISECONDS);
            assertEquals(block(LATEST).hash, state.lastCheckpoint().hash);
            assertEquals(0, validated.getCount());
        }
    }

    private Terminal terminal(Member to) {
        var voter = voters.getOrDefault(to, voters.get(committee.getFirst()));
        var from = members.getLast().getId();
        var client = mock(Terminal.class);
        when(client.getMember()).thenReturn(to);
        when(client.sync(any())).then(i -> voter.sync(i.getArgument(0), from));
        when(client.fetch(any())).then(i -> voter.fetch(i.getArgument(0), from));
        when(client.fetchBlocks(any())).then(i -> voter.fetchBlocks(i.getArgument(0), from));
        when(client.fetchViewChain(any())).then(i -> voter.fetchViewChain(i.getArgument(0), from));
        return client;
    }

    /** The founders can have left, or have new keys. More members report this genesis than can be faulty */
    @Test
    public void joinsThoughGenesisIsNotCertified() {
        assertEquals(0, block(0).certifiedBlock.getCertificationsCount());
        voters.values().forEach(v -> v.reached(0));
        joinAt(2);
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> failed() || applied.contains((long) LAST)),
                   joiner.logState());
        assertFalse(failed());
        assertEquals(LongStream.rangeClosed(0, LAST).boxed().toList(), List.copyOf(applied));
        assertEquals(ledger, List.copyOf(replica));
    }

    /** The joiner has a genesis block from before, and nothing else */
    @Test
    public void synchronizesOverAStoredGenesis() throws Exception {
        synchronizesOver(0);
    }

    /** It has blocks from before, the last of them made after a checkpoint */
    @Test
    public void synchronizesOverAStoredChain() throws Exception {
        synchronizesOver(PRECEDING + 1);
    }

    private void synchronizesOver(int height) throws Exception {
        var joinerStore = new MVBlockStore(ALGO, new MVStore.Builder().open());
        IntStream.rangeClosed(0, height).forEach(h -> joinerStore.put(block(h)));
        @SuppressWarnings("unchecked")
        CommonCommunications<Terminal, Concierge> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenAnswer(connect -> terminal(connect.getArgument(0, Member.class)));
        try (var scheduler = Executors.newScheduledThreadPool(CARDINALITY, Thread.ofVirtual().factory())) {
            var state = new Bootstrapper(block(LATEST + 2), params.build(runtime(members.getLast()).build()),
                                         joinerStore, comms, scheduler).synchronize()
                                                                       .get(20, TimeUnit.SECONDS);
            assertEquals(block(0).hash, state.genesis().hash);
            assertEquals(block(LATEST).hash, state.lastCheckpoint().hash);
        }
    }

    /** The joiner has blocks from before, and one of them where a made-up anchor goes */
    @Test
    public void refusedAnchorLeavesTheStoredChainAsItWas() {
        var joinerStore = new MVBlockStore(ALGO, new MVStore.Builder().open());
        IntStream.rangeClosed(0, PRECEDING + 2).forEach(h -> joinerStore.put(block(h)));
        var before = Map.copyOf(joinerStore.hashes());
        var anchor = forgedAnchor(block(PRECEDING + 2).certifiedBlock);
        try (var scheduler = Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory())) {
            var bootstrapper = new Bootstrapper(anchor, params.build(runtime(members.getLast()).build()), joinerStore,
                                                null, scheduler);
            assertEquals(anchor.hash, joinerStore.hash(anchor.height()));
            bootstrapper.abandon(null);
        }
        assertEquals(before, Map.copyOf(joinerStore.hashes()));
        assertEquals(block(PRECEDING + 2).certifiedBlock, joinerStore.getCertifiedBlock(anchor.height()));
        joinerStore.validateViewChain(ULong.valueOf(PRECEDING + 2));
    }

    /** The members are those of another group */
    @Test
    public void refusesAGenesisOtherThanTheOneStored() {
        var joinerStore = new MVBlockStore(ALGO, new MVStore.Builder().open());
        joinerStore.put(new HashedCertifiedBlock(ALGO, forged(block(0).certifiedBlock)));
        @SuppressWarnings("unchecked")
        CommonCommunications<Terminal, Concierge> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenAnswer(connect -> terminal(connect.getArgument(0, Member.class)));
        try (var scheduler = Executors.newScheduledThreadPool(CARDINALITY, Thread.ofVirtual().factory())) {
            var synchronizing = new Bootstrapper(block(LATEST + 2),
                                                 params.build(runtime(members.getLast()).build()), joinerStore, comms,
                                                 scheduler).synchronize();
            var failure = assertThrows(ExecutionException.class, () -> synchronizing.get(20, TimeUnit.SECONDS));
            assertTrue(failure.getCause().getMessage().contains("sampling failed"), failure.toString());
        }
    }

    /**
     * A member sends the missing block as the joiner finds it missing, and the joiner gets that copy in the last round
     * that a member still has it
     */
    @Test
    public void waitsAsLongAsMembersKeepTheMissingBlock() {
        gossipEvery(Duration.ofMillis(100));
        joinWith(LongStream.of(LATEST + 1, LAST));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> applied.contains(LATEST + 1L)
        && joiner.getCurrentState() == Mercantile.OPERATIONAL), joiner.logState());

        var rounds = joiner.roundScheduler();
        var sent = rounds.get();
        joiner.failUnlessAdvanced(joiner.currentHeight());
        var held = roundsHeld(block(LATEST + 2));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> rounds.get() >= sent + held));
        assertTrue(joiner.blockChainState().addPending(block(LATEST + 2)));
        assertReplayedFrom(LATEST);
    }

    /** The rounds of the broadcast time a synchronization, so they take the time set for them and not that of the ordering */
    @Test
    public void broadcastHasTheGeneralGossipDuration() {
        params.setProducer(Parameters.ProducerParameters.newBuilder().setGossipDuration(Duration.ofHours(1)).build());
        params.getProducer().ethereal().setSigner(members.getLast());
        joinWith(LongStream.of(LATEST + 1));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> joiner.roundScheduler().get() > 3));
    }

    /** The rounds after which a member still has a block that it has sent */
    private int roundsHeld(HashedCertifiedBlock block) {
        var member = members.getFirst();
        var gossip = params.build(runtime(member).build()).combine();
        var buffer = new MessageBuffer(10, 0.125, 10, 1024 * 1024, () -> gossip.getMaxAge(context),
                                       BoundedEpidemicGossip.defaultMessageAdapter(context, ALGO), null,
                                       member.getId(), context.getId(), _ -> {
        });
        buffer.send(block.certifiedBlock.toByteString(), member);
        int rounds = 0;
        for (buffer.tick(); buffer.size() > 0; buffer.tick()) {
            rounds++;
        }
        return rounds;
    }

    private void gossipEvery(Duration duration) {
        params.setGossipDuration(duration);
    }

    /** A block is refused while blocks above it wait for it */
    @Test
    public void failsWhenBlockBelowPendingNeverArrives() {
        uncertify(LATEST + 2);
        // the members have none of the blocks above to join from
        voters.values().forEach(v -> v.anchorChain = b -> Blocks.newBuilder()
                                                                .addAllBlocks(b.getBlocksList()
                                                                               .stream()
                                                                               .filter(cb -> cb.getBlock()
                                                                                               .getHeader()
                                                                                               .getHeight() <= LATEST + 1)
                                                                               .toList())
                                                                .build());
        joinAt(LATEST + 1);
        assertFails(List.of(LATEST + 1L));
    }

    /** A member started with nothing, in a quiet group. It hears no block, so it asks the members for their chain */
    @Test
    public void joinsAQuietGroup() {
        joinWith(List.of());
        assertReplayedFrom(LATEST);
    }

    /** What the members say when asked is all that tells this member that there is a chain */
    @Test
    public void waitsForAChain() {
        var asked = new AtomicInteger();
        answerWithoutAChain(voters.size(), asked);
        joinWith(List.of());
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> asked.get() >= 3 * voters.size()), joiner.logState());
        assertTrue(applied.isEmpty());

        voters.values().forEach(v -> v.initial = i -> i);
        assertReplayedFrom(LATEST);
    }

    /** The members with the chain are slow to answer */
    @Test
    public void waitsWhileTheMembersWithTheChainAreSilent() {
        var asked = new AtomicInteger();
        answerWithoutAChain(2, asked);
        joinWith(List.of());
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> asked.get() >= 3 * voters.size()), joiner.logState());
        assertTrue(applied.isEmpty());

        voters.values().forEach(v -> v.initial = i -> i);
        assertReplayedFrom(LATEST);
    }

    /**
     * Those that answer say that they have made no checkpoint, and do not have the block after the genesis. This member
     * must not go on from the genesis, as it could not join from the checkpoint then.
     */
    @Test
    public void takesNoGenesisWithoutTheBlockAfterIt() {
        var asked = new AtomicInteger();
        var i = new AtomicInteger();
        voters.values().forEach(v -> {
            var answers = i.getAndIncrement() < 2;
            v.initial = initial -> {
                asked.incrementAndGet();
                if (!answers) {
                    throw new IllegalStateException("too slow to answer");
                }
                return initial;
            };
            v.anchorChain = blocks -> blocks.toBuilder()
                                            .clearBlocks()
                                            .addAllBlocks(blocks.getBlocksList()
                                                                .stream()
                                                                .filter(b -> b.getBlock().getHeader().getHeight() != 1)
                                                                .toList())
                                            .build();
            if (answers) {
                v.reached(0);
            }
        });
        joinWith(List.of());
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> asked.get() >= 3 * voters.size()), joiner.logState());
        assertTrue(applied.isEmpty());

        voters.values().forEach(v -> {
            v.initial = initial -> initial;
            v.reached(LATEST);
        });
        assertReplayedFrom(LATEST);
    }

    /** It makes this member join, so it has to be certified by the founders, and follow the genesis */
    @Test
    public void takesNoOtherFirstBlock() throws Exception {
        answerWithoutAChain(voters.size(), new AtomicInteger());
        joinWith(List.of());
        assertEquals(block(1).hash, joiner.askForFirstBlock(block(0)).get(10, TimeUnit.SECONDS).orElseThrow().hash);
        assertTrue(joiner.askForFirstBlock(new HashedCertifiedBlock(ALGO, forged(block(0).certifiedBlock)))
                         .get(10, TimeUnit.SECONDS)
                         .isEmpty());

        voters.values().forEach(v -> v.anchorChain = b -> uncertified(b));
        assertTrue(joiner.askForFirstBlock(block(0)).get(10, TimeUnit.SECONDS).isEmpty());
        voters.values().forEach(v -> v.anchorChain = b -> forged(b));
        assertTrue(joiner.askForFirstBlock(block(0)).get(10, TimeUnit.SECONDS).isEmpty());
        voters.values().forEach(v -> v.anchorChain = _ -> Blocks.newBuilder().addBlocks(block(2).certifiedBlock).build());
        assertTrue(joiner.askForFirstBlock(block(0)).get(10, TimeUnit.SECONDS).isEmpty());
    }

    /** One member cannot send this one after a chain that nobody else has */
    @Test
    public void aGenesisHeardByGossipIsNoAnchor() {
        joinWith(List.of(new HashedCertifiedBlock(ALGO, forged(block(0).certifiedBlock))));
        assertReplayedFrom(LATEST);
    }

    /** So many members answer that they have no chain, and the rest do not answer */
    private void answerWithoutAChain(int answering, AtomicInteger asked) {
        var i = new AtomicInteger();
        voters.values().forEach(v -> {
            var answers = i.getAndIncrement() < answering;
            v.initial = _ -> {
                asked.incrementAndGet();
                if (!answers) {
                    throw new IllegalStateException("too slow to answer");
                }
                return Initial.getDefaultInstance();
            };
        });
    }

    /** A node that is refused recovery, since it has no block to recover from, goes on with the bootstrap it is in */
    @Test
    public void refusedRecoveryLeavesTheBootstrapAlone() throws Exception {
        var assembled = new CountDownLatch(1);
        voters.values().forEach(v -> v.withhold = assembled);
        joinAt(LATEST + 1);
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> voters.values().stream().anyMatch(v -> v.asked)),
                   "Never asked for the checkpoint: " + joiner.logState());
        recoverFromStall(new StallRecoveryStrategy.ResyncRecovery(), StallCause.CONSENSUS_SLOW);
        recoverFromStall(new StallRecoveryStrategy.ReconnectRecovery(), StallCause.PARTITION);
        assembled.countDown();
        assertReplayedFrom(LATEST);
    }

    /** Synchronizing builds the state of a node that has none, and cannot be done over the state of a live one */
    @Test
    public void stallOfLiveMemberIsNotReportedAsRecovered() throws Exception {
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        var resync = new StallRecoveryStrategy.ResyncRecovery();
        for (int i = 0; i < 3; i++) {
            recoverFromStall(resync, StallCause.CONSENSUS_SLOW);
        }
        assertEquals(CircuitBreaker.State.OPEN, resync.getCircuitState());
        var current = joiner.blockChainState().getHead();
        assertThrows(IllegalStateException.class, () -> joiner.recover(current));

        transaction();
        assertTrue(joiner.blockChainState().addPending(head));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> applied.contains(LAST + 1L)), joiner.logState());
        assertEquals(ledger, List.copyOf(replica));
    }

    /** No blocks are made while nothing is submitted. A member that hears from the others is not stalled then */
    @Test
    public void idleMemberOfHealthyGroupIsNotStalled() {
        IntStream.range(0, committee.size()).forEach(this::gossipFrom);
        takeTransactions();
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        var log = new StallLog();
        try {
            assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> log.idle.get() > 25 || !log.stalls.isEmpty()));
            assertEquals(List.of(), log.stalls);

            // It waits for a transaction now, which a member has taken and which is in no block
            var taken = joiner.getSession().submit(StringValue.of("taken"), Duration.ofMillis(DEADLINE_MS));
            assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> !log.stalls.isEmpty()), "submitted, no stall");
            taken.cancel(true);
        } catch (InvalidTransaction e) {
            throw new IllegalStateException(e);
        } finally {
            log.detach();
        }
    }

    /**
     * The members gossiped a block while the joiner was cut off, and do so no longer. Now that it hears from them again
     * nothing tells it that it is behind.
     */
    @Test
    public void idleMemberGetsTheBlockItMissed() {
        IntStream.range(0, committee.size()).forEach(this::gossipFrom);
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        var log = new StallLog();
        try {
            assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> log.idle.get() > 12)); // it has asked, for nothing
            transaction();
            assertAppliesGenuineHead();
            assertEquals(List.of(), log.stalls);
        } finally {
            log.detach();
        }
    }

    @Test
    public void memberThatHearsFromNoOtherIsStalled() {
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        var log = new StallLog();
        try {
            assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> !log.stalls.isEmpty()));
            assertEquals(0, log.idle.get());
        } finally {
            log.detach();
        }
    }

    /** Whatever becomes of a submission, the member waits for it no longer once that is known */
    @Test
    public void idleMemberIsNotStalledAfterFailedSubmission() throws Exception {
        IntStream.range(0, committee.size()).forEach(this::gossipFrom);
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        var refused = joiner.getSession().submit(StringValue.of("refused"), Duration.ofSeconds(1));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, refused::isCompletedExceptionally));
        var log = new StallLog();
        try {
            assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> log.idle.get() > 25 || !log.stalls.isEmpty()));
            assertEquals(List.of(), log.stalls);
        } finally {
            log.detach();
        }
    }

    /** One member that answers may be faulty, and keep to itself that there are later blocks */
    @Test
    public void memberThatHearsFromOneOtherIsStalled() {
        gossipFrom(partner());
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        assertStalls("PARTITION");
    }

    /** The joiner and one other are cut off from the rest. They still hear from each other. */
    @Test
    public void membersCutOffTogetherAreStalled() {
        IntStream.range(0, committee.size()).forEach(this::gossipFrom);
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        var log = new StallLog();
        try {
            assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> log.idle.get() > 3));
            assertEquals(List.of(), log.stalls);
        } finally {
            log.detach();
        }
        var other = gossips.get(partner());
        gossips.stream().filter(g -> g != other).forEach(BoundedEpidemicGossip::stop);
        assertStalls("PARTITION");
    }

    /** The others are heard from after the stall has begun, and no longer when it is diagnosed */
    @Test
    public void membersCutOffDuringTheStallAreOutOfReach() {
        IntStream.range(0, committee.size()).forEach(this::gossipFrom);
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        var log = new StallLog();
        try {
            assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> log.idle.get() > 3));
            var other = gossips.get(partner());
            gossips.stream().filter(g -> g != other).forEach(BoundedEpidemicGossip::stop);
            // all of them were heard from within the duration of this stall
            var stall = new StallDetectedEvent(joiner.currentHeight(), Duration.ofHours(1), 10, context);
            assertTrue(Utils.waitForCondition(10_000, 50, () -> {
                joiner.handleStallDetected(stall);
                return log.ofThisThread.stream().anyMatch(m -> m.contains("Stall diagnosed as PARTITION"));
            }), log.ofThisThread::toString);
        } finally {
            log.detach();
        }
    }

    /** Synchronizing would restore a checkpoint over the state of this node, so no strategy tries to */
    @Test
    public void aStalledNodeWithStateIsNotSynchronizedAgain() {
        IntStream.range(0, committee.size()).forEach(this::gossipFrom);
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        var log = new StallLog();
        try {
            for (int i = 0; i < 4; i++) {
                joiner.handleStallDetected(new StallDetectedEvent(joiner.currentHeight(), Duration.ofSeconds(6), 10,
                                                                  context));
            }
            assertTrue(log.stalls.stream().noneMatch(m -> m.contains("is unresolved") || m.contains("breaker OPEN")),
                       log.stalls::toString);
            assertEquals(Mercantile.OPERATIONAL, joiner.getCurrentState());
        } finally {
            log.detach();
        }
    }

    /** The members say that they have taken a transaction, and do nothing with it */
    private void takeTransactions() {
        Submitter submitter = (_, _) -> SubmitResult.newBuilder().setResult(SubmitResult.Result.PUBLISHED).build();
        for (int i = 0; i < committee.size(); i++) {
            var router = routers.get(i);
            router.create(committee.get(i), context.getId(), submitter, TransSubmission.class.getCanonicalName(),
                          r -> new TxnSubmitServer(router.getClientIdentityProvider(), null, r),
                          TxnSubmitClient.getCreate(null), TxnSubmission.getLocalLoopback(committee.get(i), submitter));
        }
    }

    /** A member the joiner gossips with */
    private int partner() {
        return committee.indexOf(context.successors(members.getLast().getId(), _ -> true, members.getLast())
                                        .getFirst()
                                        .m());
    }

    private void assertStalls(String cause) {
        var log = new StallLog();
        try {
            assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> log.stalls.stream()
                                                                              .anyMatch(m -> m.contains(
                                                                              "Stall diagnosed as " + cause))),
                       () -> "idle: " + log.idle.get() + " stalls: " + log.stalls);
        } finally {
            log.detach();
        }
    }

    /** What the nodes in this process log about stalls */
    private static class StallLog extends AppenderBase<ILoggingEvent> {
        private final Logger        choam        = (Logger) LoggerFactory.getLogger(CHOAM.class.getPackageName());
        private final Logger        processor    = (Logger) LoggerFactory.getLogger(BlockProcessorImpl.class);
        private final AtomicInteger idle         = new AtomicInteger();
        private final List<String>  stalls       = new CopyOnWriteArrayList<>();
        private final Thread        thread       = Thread.currentThread();
        /** Of the stalls, those that the thread which made this log reports itself */
        private final List<String>  ofThisThread = new CopyOnWriteArrayList<>();

        private StallLog() {
            start();
            processor.setLevel(Level.TRACE);
            choam.addAppender(this);
        }

        @Override
        protected void append(ILoggingEvent event) {
            var message = event.getFormattedMessage();
            if (message.startsWith("Idle at height")) {
                idle.incrementAndGet();
            } else if (event.getLevel().isGreaterOrEqual(Level.WARN) && (message.toLowerCase().contains("stall")
            || message.contains("recovery aborted"))) {
                stalls.add(event.getLevel() + " " + message);
                if (Thread.currentThread() == thread) {
                    ofThisThread.add(message);
                }
            }
        }

        private void detach() {
            choam.detachAppender(this);
            processor.setLevel(null);
        }
    }

    private void recoverFromStall(StallRecoveryStrategy strategy, StallCause cause) {
        strategy.recover(joiner, new StallDetectedEvent(joiner.blockChainState().getHead().height(),
                                                        Duration.ofSeconds(6), 10, context), cause);
    }

    @Test
    public void restartsWithPersistedGenesis(@TempDir Path directory) {
        restartsWithChainTo(0, directory);
        assertReplayed(List.of(), 0);
    }

    @Test
    public void restartsWithChainPersistedToEarlierCheckpoint(@TempDir Path directory) {
        restartsWithChainTo(PRECEDING + 1, directory);
        assertReplayed(List.of(1L), 2);
    }

    @Test
    public void restartsWithChainPersistedToAnchor(@TempDir Path directory) {
        restartsWithChainTo(LATEST + 1, directory);
        assertReplayed(List.of(1L), 2);
    }

    /**
     * The node has run before, and its block store holds the chain up to this height. It goes on from there, and has the
     * state of the first checkpoint only, which is empty
     */
    private void restartsWithChainTo(int height, Path directory) {
        persist(directory, LongStream.rangeClosed(0, height).mapToObj(this::block).toList());
        joinAt(LATEST + 2);
    }

    /** The members this node can reach are on another chain than the one it ran on */
    @Test
    public void failsWhenPersistedGenesisIsNotThatOfTheMembers(@TempDir Path directory) {
        var other = block(0).certifiedBlock.toBuilder();
        other.getBlockBuilder().getGenesisBuilder().addInitialize(Transaction.getDefaultInstance());
        other.getBlockBuilder()
             .getHeaderBuilder()
             .setBodyHash(HashedBlock.hashBody(other.getBlock(), ALGO).toDigeste());
        persist(directory, List.of(new HashedCertifiedBlock(ALGO, other.build())));
        joinAt(LATEST + 2);
        assertFails(List.of(0L)); // its own genesis, and nothing of theirs
    }

    /** The store of this node is damaged, or was tampered with */
    @Test
    public void doesNotStartWithAStoredGenesisWhoseBodyIsNotItsOwn(@TempDir Path directory) {
        persist(directory, List.of(new HashedCertifiedBlock(ALGO, forged(block(0).certifiedBlock))));
        assertThrows(IllegalStateException.class, () -> joinAt(LATEST + 2));
        assertEquals(List.of(), List.copyOf(applied));
    }

    private void persist(Path directory, List<HashedCertifiedBlock> blocks) {
        var file = directory.resolve("blocks").toFile();
        params.getMvBuilder().setFileName(file);
        try (var mvStore = params.getMvBuilder().build()) {
            var persisted = new MVBlockStore(ALGO, mvStore);
            blocks.forEach(persisted::put);
        }
    }

    /**
     * The certifications of a block sign its header, so they hold for any body put under that header. A member passes on
     * such a forgery, and later the genuine block.
     */
    @Test
    public void refusesForgedBodyFromGossip() {
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        transaction();
        gossip(withBody("forged", head.certifiedBlock));
        assertFalse(applied.contains(LAST + 1L), "applied the forged body: " + replica);
        gossiped.add(head.certifiedBlock);
        assertAppliesGenuineHead();
    }

    /**
     * Forgeries with the body and the signatures of the genuine block get past gossip, and only the committee refuses
     * them. Gossip must not take the genuine block for another copy of one.
     */
    @Test
    public void acceptsGenuineBlockGossipedWithForgeries() {
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        transaction();
        var genuine = head.certifiedBlock;
        var forgedHeader = genuine.toBuilder();
        forgedHeader.getBlockBuilder().getHeaderBuilder().setLastCheckpoint(PRECEDING);
        var forgedWitnesses = genuine.toBuilder();
        for (int i = 0; i < genuine.getCertificationsCount(); i++) {
            var next = genuine.getCertifications((i + 1) % genuine.getCertificationsCount());
            forgedWitnesses.getCertificationsBuilder(i).setId(next.getId());
        }
        gossip(forgedHeader.build(), forgedWitnesses.build(), withBody("forged", genuine));
        gossiped.add(genuine);
        assertAppliesGenuineHead();
    }

    /**
     * A forger picks certifications whose digests combine to those of the genuine ones. With the exclusive or, any 256
     * bit value can be had from a few hundred certifications of its own making.
     */
    @Test
    public void acceptsGenuineBlockGossipedWithForgedCombination() {
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        transaction();
        var genuine = head.certifiedBlock;
        var target = genuine.getCertificationsList()
                            .stream()
                            .map(c -> ALGO.digest(c.toByteString()))
                            .reduce(Digest::xor)
                            .orElseThrow();
        gossip(genuine.toBuilder().clearCertifications().addAllCertifications(combiningTo(target)).build());
        gossiped.add(genuine);
        assertAppliesGenuineHead();
    }

    /** Certifications by nobody, the digests of which have this exclusive or. Solves for it by elimination */
    private static List<Certification> combiningTo(Digest target) {
        var candidates = IntStream.range(0, ALGO.digestLength() * 8 + 64)
                                  .mapToObj(i -> Certification.newBuilder()
                                                              .setId(ALGO.digest("nobody " + i).toDigeste())
                                                              .build())
                                  .toList();
        // by the highest bit of the combined digest: that digest, and the candidates it is combined from
        var basis = new TreeMap<Integer, Map.Entry<BitSet, BitSet>>();
        for (int i = 0; i < candidates.size(); i++) {
            var digest = BitSet.valueOf(ALGO.digest(candidates.get(i).toByteString()).getLongs());
            var from = new BitSet();
            from.set(i);
            reduce(digest, from, basis);
            if (!digest.isEmpty()) {
                basis.put(digest.length() - 1, Map.entry(digest, from));
            }
        }
        var remaining = BitSet.valueOf(target.getLongs());
        var chosen = new BitSet();
        reduce(remaining, chosen, basis);
        assertTrue(remaining.isEmpty(), "no such combination");
        return chosen.stream().mapToObj(candidates::get).toList();
    }

    private static void reduce(BitSet digest, BitSet from, Map<Integer, Map.Entry<BitSet, BitSet>> basis) {
        for (int bit = digest.length() - 1; bit >= 0; bit = digest.previousSetBit(bit - 1)) {
            var row = basis.get(bit);
            if (row != null) {
                digest.xor(row.getKey());
                from.xor(row.getValue());
            }
            if (bit == 0) {
                break;
            }
        }
    }

    @Test
    public void malformedGossipDoesNotLoseTheRest() {
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        transaction();
        // the block it should hold is a varint that does not end
        var malformed = UnknownFieldSet.Field.newBuilder()
                                             .addLengthDelimited(ByteString.copyFrom(new byte[] { -1 }))
                                             .build();
        gossip(Empty.newBuilder()
                    .setUnknownFields(UnknownFieldSet.newBuilder().addField(1, malformed).build())
                    .build());
        gossiped.add(head.certifiedBlock);
        assertAppliesGenuineHead();
    }

    /** A forgery that did not come by gossip, and is the first of its height that the block processor gets to */
    @Test
    public void refusesPendingBlockWithForgedBody() {
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        transaction();
        assertTrue(joiner.blockChainState().addPending(forgedBody(head)));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> joiner.blockChainState().getPendingSize() == 0));
        assertTrue(joiner.blockChainState().addPending(head));
        assertAppliesGenuineHead();
    }

    @Test
    public void takesTheNextAnchorWhenOneHasAForgedBody() {
        joinWith(List.of(forgedBody(block(LATEST + 1)), block(LATEST + 2), block(LAST)));
        assertReplayedFrom(LATEST);
    }

    @Test
    public void joinsFromLaterBlockWhenAnchorHasForgedBody() {
        joinFromLaterBlockThan(forgedBody(block(LATEST + 1)).certifiedBlock);
    }

    /**
     * The first member asked for the blocks below the anchor answers with the genuine headers over other bodies. The
     * hash of a block covers its body, so these are not the blocks that the chain names, whatever is checked of a body
     * against its header. The test guards that link, and does not show that the check is there.
     */
    @Test
    public void ignoresForgedBodiesInAnchorChain() {
        var first = new AtomicBoolean(true);
        voters.values().forEach(v -> v.anchorChain = b -> first.compareAndSet(true, false) ? forgedBodies(b) : b);
        joinAt(LATEST + 2);
        assertReplayedFrom(LATEST);
        assertFalse(first.get());
    }

    /**
     * A block far above the head, under the view of the joiner, that its committee has not certified. No block will
     * ever come that leads up to it, and it is no sign that the joiner has missed one.
     */
    @Test
    public void idleMemberIsNotStalledByAForgeryItCannotReach() {
        IntStream.range(0, committee.size()).forEach(this::gossipFrom);
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        var body = Executions.newBuilder()
                             .addAllExecutions(CHOAM.toGenesisData(List.of(StringValue.of("forged"))))
                             .build();
        var forged = Block.newBuilder().setHeader(header(body)).setExecutions(body);
        forged.getHeaderBuilder().setHeight(LAST + 100);
        var log = new StallLog();
        try {
            assertTrue(joiner.blockChainState()
                             .addPending(certify(forged.build(), Map.of(committee.getFirst(),
                                                                        keys.get(committee.getFirst())))));
            assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> log.idle.get() > 25 || !log.stalls.isEmpty()));
            assertEquals(List.of(), log.stalls);
            assertEquals(0, joiner.blockChainState().getPendingSize());
        } finally {
            log.detach();
        }
    }

    /**
     * The same block with the certifications of its committee is a sign that the joiner has missed some. It asks for them at
     * once, and is stalled if no member gives it any.
     */
    @Test
    public void memberThatHasMissedABlockIsStalled() {
        IntStream.range(0, committee.size()).forEach(this::gossipFrom);
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        transaction();
        var missed = head;
        transaction();
        var asked = new AtomicInteger();
        voters.values().forEach(v -> v.requested = _ -> {
            asked.incrementAndGet();
            throw new IllegalStateException("has none");
        });
        assertTrue(joiner.blockChainState().addPending(head));
        assertStalls("CONSENSUS_SLOW");
        assertTrue(asked.get() > 0, "has not asked");
        assertTrue(joiner.blockChainState().addPending(missed));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> applied.contains(LAST + 2L)), joiner.logState());
        assertEquals(ledger, List.copyOf(replica));
    }

    private void assertAppliesGenuineHead() {
        // the height is recorded when the block begins, its transactions as they execute
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5,
                                          () -> applied.contains(LAST + 1L) && replica.size() >= ledger.size()),
                   joiner.logState());
        assertEquals(head.hash, joiner.blockChainState().getHead().hash);
        assertEquals(ledger, List.copyOf(replica));
    }

    /**
     * Have a member gossip these messages for some rounds. It sends them, and those added to {@link #gossiped} later,
     * anew in every round, and knows each by its whole content.
     */
    private void gossip(Message... messages) {
        gossiped.addAll(List.of(messages));
        gossipFrom(0);
    }

    private void gossipFrom(int index) {
        var member = committee.get(index);
        var gossip = new BoundedEpidemicGossip(context, member, params.build(runtime(member).build()).combine(),
                                               routers.get(index), null,
                                               new MessageAdapter(_ -> true, any -> ALGO.digest(any), _ -> List.of(),
                                                                  (_, any) -> any, AgedMessageOrBuilder::getContent));
        gossips.add(gossip);
        gossip.register(_ -> gossiped.forEach(gossip::publish));
        gossip.start(Duration.ofMillis(5));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> gossip.getRound() > 5));
    }

    private static Blocks forgedBodies(Blocks original) {
        return Blocks.newBuilder()
                     .addAllBlocks(original.getBlocksList().stream().map(b -> withBody("forged", b)).toList())
                     .build();
    }

    private static HashedCertifiedBlock forgedBody(HashedCertifiedBlock original) {
        return new HashedCertifiedBlock(ALGO, withBody("forged", original.certifiedBlock));
    }

    private static CertifiedBlock withBody(String txn, CertifiedBlock original) {
        var forged = original.toBuilder();
        forged.getBlockBuilder()
              .setExecutions(
              Executions.newBuilder().addAllExecutions(CHOAM.toGenesisData(List.of(StringValue.of(txn)))));
        return forged.build();
    }

    /** One member certifies a block of its own making, and lists its certification as often as a quorum needs */
    @Test
    public void refusesOneCertificationRepeated() {
        joinAt(LATEST + 1);
        assertReplayedFrom(LATEST);
        var body = Executions.newBuilder()
                             .addAllExecutions(CHOAM.toGenesisData(List.of(StringValue.of("forged"))))
                             .build();
        var signer = committee.getFirst();
        var forged = certify(Block.newBuilder().setHeader(header(body)).setExecutions(body).build(),
                             Map.of(signer, keys.get(signer))).certifiedBlock.toBuilder();
        for (int i = 0; i < context.toleranceLevel(); i++) {
            forged.addCertifications(forged.getCertifications(0));
        }
        assertTrue(joiner.blockChainState().addPending(new HashedCertifiedBlock(ALGO, forged.build())));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> joiner.blockChainState().getPendingSize() == 0));
        transaction();
        assertTrue(joiner.blockChainState().addPending(head));
        assertAppliesGenuineHead();
    }

    /** Gossip goes on relaying a block when this check throws */
    @Test
    public void headerThatNamesNoDigestNamesNoBody() {
        var block = block(LAST).block.toBuilder();
        block.getHeaderBuilder().setBodyHash(MALFORMED);
        assertFalse(HashedBlock.hasOwnBody(block.build(), ALGO));
    }

    @Test
    public void headerNamesTheBodyOfEveryKindOfBlock() {
        var blocks = new ArrayList<Block>();
        LongStream.rangeClosed(0, LAST).forEach(h -> blocks.add(block(h).block));
        blocks.add(BlockBuilders.assembly(null, View.newBuilder().setMajority(3).build(), head, view,
                                          params.build(runtime(members.getFirst()).build()), block(LATEST)));
        assertEquals(EnumSet.complementOf(EnumSet.of(Block.BodyCase.BODY_NOT_SET)),
                     blocks.stream().map(Block::getBodyCase).collect(Collectors.toSet()));
        for (var block : blocks) {
            assertEquals(Digest.from(block.getHeader().getBodyHash()), HashedBlock.hashBody(block, ALGO),
                         block.getBodyCase().name());
        }
    }

    /**
     * An attempt which cannot get or verify what it needs is abandoned for another, from a later block. Keep offering the
     * last block until the joiner has used its attempts.
     */
    private void assertFails(List<Long> heights) {
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 100, () -> {
            if (!failed()) {
                joiner.blockChainState().addPending(offered);
            }
            return failed();
        }), "Neither joined nor failed, applied: " + applied + " " + joiner.logState());
        assertEquals(heights, List.copyOf(applied));
    }

    /** The joiner has given up every block it had to synchronize from, and waits for another */
    private void assertRefusesAnchors() {
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> failed()
        || joiner.getCurrentState() == Mercantile.RECOVERING && joiner.blockChainState().getPendingSize() == 0
        && joiner.committeeState().getCommittee() == null), joiner.logState());
        assertFalse(failed(), "Protocol failure");
        assertEquals(List.of(), List.copyOf(applied));
        assertEquals(List.of(), List.copyOf(restored));
    }

    private void uncertify(int height) {
        store.put(uncertified(block(height)));
    }

    private static CertifiedBlock forged(CertifiedBlock original) {
        var forged = original.toBuilder();
        forged.getBlockBuilder().getHeaderBuilder().setBodyHash(ALGO.digest("forged").toDigeste());
        return forged.build();
    }

    private static Blocks each(Blocks original, UnaryOperator<CertifiedBlock> change) {
        return Blocks.newBuilder().addAllBlocks(original.getBlocksList().stream().map(change).toList()).build();
    }

    private static Blocks forged(Blocks original) {
        return Blocks.newBuilder()
                     .addAllBlocks(original.getBlocksList().stream().map(b -> forged(b)).toList())
                     .build();
    }

    /** Queue the blocks the joiner has from gossip, the lowest of which becomes its anchor, and start it */
    private void joinAt(int anchor) {
        joinWith(LongStream.rangeClosed(anchor, LAST));
    }

    private void joinWith(LongStream heights) {
        joinWith(heights.mapToObj(this::block).toList());
    }

    private void joinWith(List<HashedCertifiedBlock> blocks) {
        // built here, so that it opens the block store a test has prepared
        joiner = new CHOAM(params.build(runtime(members.getLast()).setCommunications(joinerRouter)
                                                                  .setProcessor(new Replica())
                                                                  .setRestorer(this::restore)
                                                                  .build()));
        blocks.forEach(b -> assertTrue(joiner.blockChainState().addPending(b)));
        offered = blocks.isEmpty() ? null : blocks.getLast();
        joiner.start();
    }

    private void assertReplayedFrom(int checkpoint) {
        assertReplayed(List.of((long) checkpoint), checkpoint + 1);
    }

    private void assertReplayed(List<Long> restored, long first) {
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> failed() || applied.contains((long) LAST)),
                   "Did not reach: " + LAST + " applied: " + applied + " " + joiner.logState());
        assertFalse(failed(), "Protocol failure, applied: " + applied);
        assertEquals(block(0).hash, joiner.blockChainState().getGenesis().hash, "genesis");
        assertEquals(restored, this.restored, "restored checkpoint");
        assertEquals(LongStream.rangeClosed(first, LAST).boxed().toList(), List.copyOf(applied),
                     "heights applied after the restore");
        assertEquals(ledger, List.copyOf(replica), "replicated state");
        assertEquals(LAST, joiner.currentHeight().longValue());
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, joiner::active), joiner.logState());
    }

    private boolean failed() {
        return joiner.getCurrentState() == Mercantile.PROTOCOL_FAILURE;
    }

    private HashedCertifiedBlock block(long height) {
        return new HashedCertifiedBlock(ALGO, store.getCertifiedBlock(ULong.valueOf(height)));
    }

    private void restore(HashedBlock block, CheckpointState state) {
        restored.add(block.height().longValue());
        try (var is = state.assembled()) {
            new String(is.readAllBytes(), StandardCharsets.UTF_8).lines().forEach(replica::add);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private Router router(String prefix, SigningMember member) {
        var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(30), executor);
        routers.add(router);
        return router;
    }

    private RuntimeParameters.Builder runtime(SigningMember member) {
        return RuntimeParameters.newBuilder()
                                .setContext(context)
                                .setMember(member)
                                .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                .setRestorer(RuntimeParameters.NOOP_RESTORER);
    }

    /** The joins of the first view, which name it */
    private Map<Digest, Join> founders(Digest founding) {
        var joins = joins(keys);
        joins.replaceAll((_, j) -> {
            var join = j.toBuilder();
            join.getMemberBuilder().getVmBuilder().setView(founding.toDigeste());
            return join.build();
        });
        return joins;
    }

    private static Map<Digest, Join> joins(Map<Member, KeyPair> keys) {
        var joins = new HashMap<Digest, Join>();
        keys.forEach((m, k) -> joins.put(m.getId(), Join.newBuilder()
                                                        .setMember(SignedViewMember.newBuilder()
                                                                                   .setVm(ViewMember.newBuilder()
                                                                                                    .setId(m.getId()
                                                                                                            .toDigeste())
                                                                                                    .setConsensusKey(
                                                                                                    bs(k.getPublic()))))
                                                        .build()));
        return joins;
    }

    private void transaction() {
        var txn = "txn-" + ledger.size();
        ledger.add(txn);
        var body = Executions.newBuilder()
                             .addAllExecutions(CHOAM.toGenesisData(List.of(StringValue.of(txn))))
                             .build();
        accept(Block.newBuilder().setHeader(header(body)).setExecutions(body).build());
    }

    private void viewChange() {
        var body = CHOAM.reconfigure(ALGO.digest("view-" + head.height()), joins(keys), 0);
        accept(Block.newBuilder().setHeader(header(body)).setReconfigure(body).build());
        view = head;
    }

    private void checkpoint() throws IOException {
        var file = File.createTempFile("ledger-", ".txt");
        file.deleteOnExit();
        Files.write(file.toPath(), ledger);
        var body = checkpoints.createCheckpointAndGet(head.height().add(1), file);
        accept(Block.newBuilder().setHeader(header(body)).setCheckpoint(body).build());
        checkpoints.updateCheckpoint(head);
    }

    private Header header(Message body) {
        var checkpoint = checkpoints.currentCheckpoint();
        return HashedBlock.buildHeader(ALGO, body, head.hash, head.height().add(1), checkpoint.height(),
                                       checkpoint.hash, view.height(), view.hash);
    }

    private void accept(Block block) {
        head = certify(block, keys);
        store.put(head);
    }

    private static HashedCertifiedBlock certify(Block block, Map<Member, KeyPair> keys) {
        var certified = CertifiedBlock.newBuilder().setBlock(block);
        keys.forEach((m, k) -> {
            Signer signer = new SignerImpl(k.getPrivate(), ULong.MIN);
            certified.addCertifications(Certification.newBuilder()
                                                     .setId(m.getId().toDigeste())
                                                     .setSignature(
                                                     signer.sign(block.getHeader().toByteString()).toSig()));
        });
        return new HashedCertifiedBlock(ALGO, certified.build());
    }

    /** The joiner's state machine */
    private class Replica implements TransactionExecutor {
        @Override
        public void beginBlock(ULong height, Digest hash) {
            applied.add(height.longValue());
        }

        @Override
        @SuppressWarnings("rawtypes")
        public void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete) {
            try {
                replica.add(StringValue.parseFrom(tx.getContent()).getValue());
            } catch (InvalidProtocolBufferException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void genesis(Digest hash, List<Transaction> initialization) {
            applied.add(0L);
        }
    }

    /** A member, answering from the chain with the checkpoint it has reached */
    private class Voter implements Concierge {
        private final CheckpointManagerImpl reached;
        private final RecoveryCoordinator   recovery;
        private final Parameters            params;
        private       UnaryOperator<Initial> initial     = i -> i;
        private       UnaryOperator<Initial> forgery     = i -> i;
        private       UnaryOperator<Blocks>  anchorChain = b -> b;
        private       UnaryOperator<Blocks>  viewChain   = b -> b;
        private       UnaryOperator<CheckpointSegments> sent = s -> s;
        private       CheckpointManagerImpl  segments    = checkpoints;
        private       CountDownLatch         withhold    = new CountDownLatch(0);
        private volatile boolean             asked;
        private volatile Consumer<BlockReplication> requested = _ -> {
        };
        private volatile long                evicted     = -1;
        private          Runnable            onEvicted   = () -> {
        };

        private Voter(Parameters params) {
            this.params = params;
            reached = new CheckpointManagerImpl(store, params);
            recovery = new RecoveryCoordinator(chainState, reached, store, params.runtime(), null, null, null,
                                               LoggerFactory.getLogger(JoinFromCheckpointTest.class), ALGO, null, Runnable::run);
        }

        private void reached(int checkpoint) {
            reached.updateCheckpoint(block(checkpoint));
        }

        /** Offer a checkpoint at this height, in a view whose members have other keys */
        private void fabricate(int height) throws IOException {
            var forgedKeys = new HashMap<Member, KeyPair>();
            keys.keySet().forEach(m -> forgedKeys.put(m, SignatureAlgorithm.DEFAULT.generateKeyPair()));
            var genuine = block(LATEST);
            var reconfigure = CHOAM.reconfigure(ALGO.digest("forged view"), joins(forgedKeys), 0);
            var forgedView = certify(Block.newBuilder()
                                          .setHeader(HashedBlock.buildHeader(ALGO, reconfigure, ALGO.getOrigin(),
                                                                             ULong.valueOf(8), ULong.valueOf(PRECEDING),
                                                                             block(PRECEDING).hash, ULong.valueOf(3),
                                                                             block(3).hash))
                                          .setReconfigure(reconfigure)
                                          .build(), forgedKeys);
            segments = new CheckpointManagerImpl(new MVBlockStore(ALGO, new MVStore.Builder().open()), params);
            segments.updateCheckpoint(genuine);
            var file = File.createTempFile("forged-", ".txt");
            file.deleteOnExit();
            Files.writeString(file.toPath(), "forged state");
            var body = segments.createCheckpointAndGet(ULong.valueOf(height), file);
            var forged = certify(Block.newBuilder()
                                      .setHeader(HashedBlock.buildHeader(ALGO, body, genuine.hash,
                                                                         ULong.valueOf(height), genuine.height(),
                                                                         genuine.hash, forgedView.height(),
                                                                         forgedView.hash))
                                      .setCheckpoint(body)
                                      .build(), forgedKeys);
            forgery = i -> i.toBuilder()
                            .setCheckpoint(forged.certifiedBlock)
                            .setCheckpointView(forgedView.certifiedBlock)
                            .build();
        }

        @Override
        public CheckpointSegments fetch(CheckpointReplication request, Digest from) {
            asked = true;
            try {
                assertTrue(withhold.await(DEADLINE_MS, TimeUnit.MILLISECONDS));
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            if (request.getCheckpoint() == evicted) {
                onEvicted.run();
                return CheckpointSegments.getDefaultInstance();
            }
            var state = segments.getCheckpointState(ULong.valueOf(request.getCheckpoint()));
            if (state == null) {
                state = checkpoints.getCheckpointState(ULong.valueOf(request.getCheckpoint()));
            }
            if (state == null) {
                return CheckpointSegments.getDefaultInstance();
            }
            return sent.apply(CheckpointSegments.newBuilder()
                                                .addAllSegments(state.fetchSegments(
                                                BloomFilter.from(request.getCheckpointSegments()), 10))
                                                .build());
        }

        @Override
        public FoundingAnswer found(FoundingQuery query, Digest from) {
            return FoundingAnswer.getDefaultInstance();
        }

        @Override
        public Blocks fetchBlocks(BlockReplication request, Digest from) {
            requested.accept(request);
            var blocks = Blocks.newBuilder();
            store.fetchBlocks(BloomFilter.from(request.getBlocksBff()), blocks, 100, ULong.valueOf(request.getFrom()),
                              ULong.valueOf(request.getTo()), request.getLowestFirst());
            return anchorChain.apply(blocks.build());
        }

        @Override
        public Blocks fetchViewChain(BlockReplication request, Digest from) {
            var blocks = Blocks.newBuilder();
            store.fetchViewChain(BloomFilter.from(request.getBlocksBff()), blocks, 100,
                                 ULong.valueOf(request.getFrom()), ULong.valueOf(request.getTo()));
            return viewChain.apply(blocks.build());
        }

        @Override
        public Empty join(SignedViewMember nextView, Digest from) {
            return Empty.getDefaultInstance();
        }

        @Override
        public Initial sync(Synchronize request, Digest from) {
            return initial.apply(recovery.buildSyncState(request, from));
        }
    }
}
