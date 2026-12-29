/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.support.TransactionFailed;
import com.hellblazer.delos.choam.support.InvalidTransaction;
import com.hellblazer.delos.choam.support.TxDataSource;
import com.google.protobuf.ByteString;
import com.sun.management.HotSpotDiagnosticMXBean;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.BootstrapParameters;
import com.hellblazer.delos.choam.Parameters.MvStoreBuilder;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.proto.BlockReplication;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.choam.consensus.EtherealConsensusOracle;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.ethereal.Ethereal;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashSet;
import java.util.ArrayList;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A group gets one genesis, whatever its members see of each other while it is formed. Each member has a view of its own
 * here, and a block store in a file.
 *
 * @author hal.hildebrand
 */
public class FoundingClusterTest {
    private static final int  FOUNDERS = 4;
    private static final int  MOST     = 13;
    private static final int  PATIENCE = 90_000;

    private final Map<Integer, Node> nodes  = new ConcurrentHashMap<>();
    private final Digest             origin = DigestAlgorithm.DEFAULT.getOrigin();
    private final String             prefix = UUID.randomUUID().toString();
    @TempDir
    private       Path               directory;
    private       ExecutorService    executor;
    private       int                epochs = 12; // of the consensus of a view
    private       Duration           pace   = Duration.ZERO; // of members with nothing to order, zero for no rest
    private       List<Member>       members;
    private       int                views  = 180; // from one checkpoint to the next, and one more
    private       int                epochsHeld = 30; // by a member
    private       int                cycles = 10; // of the wait for the members, or for a block

    @BeforeEach
    public void before() throws Exception {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        members = IntStream.range(0, MOST)
                           .mapToObj(_ -> (Member) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                           .toList();
    }

    @AfterEach
    public void after() {
        nodes.values().forEach(Node::stop);
        executor.shutdown();
        FeatureFlagManager.getInstance().resetAll();
    }

    /**
     * The newcomers are there first, and ask for the chain all the time. Each founder sees another number of them, and one
     * founder comes late. With nine of them they can have all the seats of a committee picked from the view.
     */
    @ParameterizedTest
    @ValueSource(ints = { 3, 9 })
    public void newcomersFormNoGenesis(int newcomers) throws Exception {
        int all = FOUNDERS + newcomers;
        for (int i = FOUNDERS; i < all; i++) {
            new Node(i, all).start();
        }
        for (int i = 0; i < FOUNDERS - 1; i++) {
            new Node(i, FOUNDERS + i * newcomers / 2).start();
        }
        Thread.sleep(1_000);
        assertTrue(nodes.values().stream().allMatch(n -> n.genesis() == null), "a genesis without a founder");
        // two changes in a row, and the late founder hears of one
        nodes.values().forEach(n -> n.see(all - 1));
        nodes.values().forEach(n -> n.see(all));
        new Node(FOUNDERS - 1, all).start();

        assertOneChain(nodes.values());
    }

    /** One has the genesis. Two of the others stop and come back with what they have kept */
    @Test
    public void foundersThatRestart() throws Exception {
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertTrue(Utils.waitForCondition(PATIENCE, 1, () -> nodes.values().stream().anyMatch(n -> n.genesis() != null)),
                   this::states);
        var first = nodes.values().stream().filter(n -> n.genesis() != null).findFirst().orElseThrow();
        var restarted = nodes.values().stream().filter(n -> n != first).limit(2).toList();
        restarted.forEach(Node::stop);
        for (var n : restarted) {
            n.restarted().start();
        }

        assertOneChain(nodes.values());
    }

    /** All of them stop, as soon as one has the genesis */
    @Test
    public void allFoundersRestart() throws Exception {
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertTrue(Utils.waitForCondition(PATIENCE, 1, () -> nodes.values().stream().anyMatch(n -> n.genesis() != null)),
                   this::states);
        var genesis = nodes.values().stream().map(Node::genesis).filter(Objects::nonNull).findFirst().orElseThrow();
        var stopped = List.copyOf(nodes.values());
        stopped.forEach(Node::stop);
        for (var n : stopped) {
            n.restarted().start();
        }

        assertOneChain(nodes.values());
        assertEquals(genesis, nodes.get(0).genesis());
    }

    /** The first to have the genesis is gone at once. The others go on without it, and newcomers join them */
    @Test
    public void theFirstWithTheGenesisStops() throws Exception {
        int all = FOUNDERS + 3;
        for (int i = 0; i < all; i++) {
            new Node(i, all).start();
        }
        assertTrue(Utils.waitForCondition(PATIENCE, 1, () -> nodes.values().stream().anyMatch(n -> n.genesis() != null)),
                   this::states);
        var first = nodes.values().stream().filter(n -> n.genesis() != null).findFirst().orElseThrow();
        first.stop();

        assertOneChain(nodes.values().stream().filter(n -> n != first).toList());
    }

    /**
     * It has lost its files, and the blocks after the genesis are gone. The others say so, and it joins as any member does.
     */
    @Test
    public void aFounderThatComesBackAfterCheckpoints() throws Exception {
        epochs = 2;
        views = 1;
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertOneChain(nodes.values());
        var gone = nodes.get(3);
        gone.stop();
        var others = List.of(nodes.get(0), nodes.get(1), nodes.get(2));
        assertTrue(Utils.waitForCondition(PATIENCE, 50, () -> others.stream().allMatch(Node::lacksEarlyBlocks)),
                   this::states);

        var back = new Node(3, FOUNDERS, directory.resolve("empty"));
        back.start();
        assertTrue(Utils.waitForCondition(PATIENCE, 50, () -> back.checkpoint() > 0), this::states);
        assertTrue(back.lacksEarlyBlocks());
        assertOneChain(nodes.values());
    }

    /** It has lost its files, and with them the key for its seat in this view. The others execute what it submits */
    @Test
    public void aFounderWithAnEmptyStoreSubmits() throws Exception {
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertOneChain(nodes.values());
        var view = nodes.get(0).choam.blockChainState().getView().hash;
        nodes.get(3).stop();
        var back = new Node(3, FOUNDERS, directory.resolve("empty"));
        back.start();
        assertTrue(Utils.waitForCondition(PATIENCE, 50, () -> back.choam.active()), this::states);

        var message = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("from the one without a seat")).build();
        back.choam.getSession().submit(message, Duration.ofSeconds(60)).get(90, TimeUnit.SECONDS);
        assertNull(producer(back));
        assertEquals(view, back.choam.blockChainState().getView().hash, "it is of a later view");
        for (var n : nodes.values()) {
            assertTrue(Utils.waitForCondition(PATIENCE, 50, () -> contents(n).contains(message.toByteString())),
                       this::states);
            assertEquals(1, contents(n).stream().filter(message.toByteString()::equals).count());
        }
    }

    /** The two that are left give them the chain, as its blocks are certified. They are too few to go on with it */
    @Test
    public void twoFoundersWithEmptyStoresGetTheChainAndNoMore() throws Exception {
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertOneChain(nodes.values());
        nodes.get(2).stop();
        nodes.get(3).stop();
        var left = List.of(nodes.get(0), nodes.get(1));
        var back = List.of(new Node(2, FOUNDERS, directory.resolve("empty-2")),
                           new Node(3, FOUNDERS, directory.resolve("empty-3")));
        back.forEach(Node::start);
        // Those that have stopped may have signed one more block before that, and the two that are left still publish it
        var last = new AtomicReference<Set<ULong>>();
        var since = new AtomicLong();
        assertTrue(Utils.waitForCondition(PATIENCE, 50, () -> {
            var heights = nodes.values().stream().map(n -> n.choam.currentHeight()).collect(Collectors.toSet());
            if (!heights.equals(last.getAndSet(heights))) {
                since.set(System.nanoTime());
            }
            return heights.size() == 1 && System.nanoTime() - since.get() > TimeUnit.SECONDS.toNanos(5);
        }), this::states);
        assertEquals(1, nodes.values().stream().map(Node::genesis).distinct().count());

        var height = left.getFirst().choam.currentHeight();
        var message = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("too few")).build();
        for (var n : nodes.values()) {
            var failure = assertThrows(ExecutionException.class, () -> n.choam.getSession()
                                                                              .submit(message, Duration.ofSeconds(3))
                                                                              .get(60, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof TimeoutException || failure.getCause() instanceof TransactionFailed,
                       () -> failure.getCause().toString());
        }
        nodes.values().forEach(n -> assertEquals(height, n.choam.currentHeight(), states()));
        back.forEach(n -> assertNull(producer(n)));
    }

    /** It has no genesis when the others make the first blocks. Then another one is gone, and its seat is needed */
    @Test
    public void aFounderThatIsALittleLateTakesItsSeat() throws Exception {
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertTrue(Utils.waitForCondition(PATIENCE, 1, () -> nodes.values().stream().anyMatch(n -> n.genesis() != null)),
                   this::states);
        var late = nodes.values().stream().filter(n -> n.genesis() == null).findFirst().orElse(nodes.get(3));
        late.stop();
        var others = nodes.values().stream().filter(n -> n != late).toList();
        assertTrue(Utils.waitForCondition(PATIENCE, 1, () -> others.stream().allMatch(n -> n.checkpoint() == 1)),
                   this::states);
        var back = late.restarted();
        back.start();
        assertTrue(Utils.waitForCondition(PATIENCE, 1, () -> back.checkpoint() == 1), this::states);
        others.getFirst().stop();

        assertOneChain(List.of(others.get(1), others.get(2), back));
    }

    /**
     * The others hold the first epochs of the view no more when it comes, and the view does not end. Then another one is
     * gone: without the blocks of the late one, the same as those of the others, none gets enough signatures
     */
    @Test
    public void aFounderThatLacksTheFirstEpochsMakesTheSameBlocks() throws Exception {
        epochs = 5_000;
        epochsHeld = 3;
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertTrue(Utils.waitForCondition(PATIENCE, 1, () -> nodes.values().stream().anyMatch(n -> n.genesis() != null)),
                   this::states);
        var late = nodes.values().stream().filter(n -> n.genesis() == null).findFirst().orElse(nodes.get(3));
        late.stop();
        var others = nodes.values().stream().filter(n -> n != late).toList();
        assertOneChain(others);
        assertTrue(Utils.waitForCondition(PATIENCE, 10, () -> others.stream().allMatch(n -> epoch(n) > 4 * epochsHeld)),
                   this::states);
        var view = others.getFirst().choam.blockChainState().getView().hash;

        var back = late.restarted();
        back.start();
        assertTrue(Utils.waitForCondition(PATIENCE, 10, () -> epoch(back) > 4 * epochsHeld), this::states);
        others.getFirst().stop();

        assertOneChain(List.of(others.get(1), others.get(2), back));
        assertEquals(view, back.choam.blockChainState().getView().hash, "the view has ended");
    }

    /** The others have made blocks and gossip them no more. The end of the view tells it that it lacks some */
    @Test
    public void aFounderThatIsLateGetsTheBlocksItMissed() throws Exception {
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertTrue(Utils.waitForCondition(PATIENCE, 1, () -> nodes.values().stream().anyMatch(n -> n.genesis() != null)),
                   this::states);
        var late = nodes.values().stream().filter(n -> n.genesis() == null).findFirst().orElse(nodes.get(3));
        late.stop();
        assertOneChain(nodes.values().stream().filter(n -> n != late).toList());
        Thread.sleep(5_000); // until the last block is gossiped no more

        var back = late.restarted();
        back.start();
        assertTrue(Utils.waitForCondition(PATIENCE, 10, () -> !back.executed.isEmpty()), this::states);
    }

    /**
     * Most of those that the members can choose from for the next committee are not there. Whatever is written in the
     * epochs until they come is kept, so after some attempts the epochs come slowly. The change is made when they come
     */
    @Test
    public void aCommitteeThatWaitsForOthersRests() throws Exception {
        epochs = 2;
        pace = Duration.ofSeconds(1);
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertOneChain(nodes.values());
        var founders = List.copyOf(nodes.values());
        founders.forEach(n -> n.see(MOST));
        assertTrue(Utils.waitForCondition(4 * PATIENCE, 50, () -> founders.stream().allMatch(FoundingClusterTest::waitsLong)),
                   this::states);
        var view = founders.getFirst().choam.blockChainState().getView().hash;
        Thread.sleep(2_000); // what was under way
        var before = founders.stream().mapToInt(FoundingClusterTest::epoch).max().orElseThrow();
        Thread.sleep(22_000);
        var after = founders.stream().mapToInt(FoundingClusterTest::epoch).max().orElseThrow();
        assertTrue(after - before <= 3, "an epoch has 11 levels, of a second each. From: " + before + " to: " + after);
        assertEquals(view, founders.getFirst().choam.blockChainState().getView().hash);

        for (int i = FOUNDERS; i < MOST - 1; i++) { // one does not come, and can be in the committee
            new Node(i, MOST).start();
        }

        assertTrue(Utils.waitForCondition(2 * PATIENCE, 50, () -> founders.stream().noneMatch(
        n -> n.choam.blockChainState().getView().hash.equals(view))), this::states);
        assertOneChain(nodes.values());
    }

    /** The members change to a view at different times. What the one before did not execute is submitted in it again */
    @Test
    public void eachSubmissionIsExecutedOnceAcrossViews() throws Exception {
        epochs = 2;
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertOneChain(nodes.values());
        var node = nodes.get(0);
        var views = new HashSet<Digest>();
        var submitted = new ArrayList<ByteString>();
        var results = new ArrayList<CompletableFuture<?>>();
        var deadline = System.currentTimeMillis() + PATIENCE;
        while (views.size() < 5) {
            assertTrue(System.currentTimeMillis() < deadline, this::states);
            views.add(node.choam.blockChainState().getView().hash);
            var content = ByteString.copyFromUtf8("submission " + submitted.size());
            var message = ByteMessage.newBuilder().setContents(content).build();
            submitted.add(message.toByteString());
            results.add(node.choam.getSession().submit(message, Duration.ofSeconds(60)));
            Thread.sleep(20);
        }
        for (var result : results) {
            result.get(90, TimeUnit.SECONDS);
        }
        for (var n : nodes.values()) {
            assertTrue(Utils.waitForCondition(PATIENCE, 50, () -> contents(n).containsAll(submitted)), this::states);
            assertEquals(submitted.size(), contents(n).stream().filter(submitted::contains).count(), "executed twice");
        }
    }

    /**
     * It goes through the consensus of the view again from what it has kept. The others make no block without it, as one of
     * them is gone.
     */
    @Test
    public void aMemberThatRestartsLeavesOutWhatWasOrderedBefore() throws Exception {
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertOneChain(nodes.values());
        var first = nodes.get(0);
        var view = first.choam.blockChainState().getView().hash;
        var transaction = first.transactions.stream().toList().getLast();
        assertEquals(view.toDigeste(), transaction.getView());
        nodes.get(3).stop();
        var back = nodes.get(3).restarted();
        back.start();
        assertTrue(Utils.waitForCondition(PATIENCE, 50, () -> contents(back).contains(transaction.getContent())),
                   this::states);
        assertTrue(Utils.waitForCondition(PATIENCE, 50, () -> producer(back) != null), this::states);
        nodes.get(2).stop();
        var group = List.of(first, nodes.get(1), back);

        for (int round = 0; round < 3; round++) {
            for (var n : group) {
                putInAUnit(n, transaction);
            }
            var message = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("round " + round)).build();
            first.choam.getSession().submit(message, Duration.ofSeconds(60)).get(90, TimeUnit.SECONDS);
            assertTrue(Utils.waitForCondition(PATIENCE, 50, () -> group.stream()
                                                                       .allMatch(n -> contents(n).contains(
                                                                       message.toByteString()))), this::states);
        }
        assertEquals(view, first.choam.blockChainState().getView().hash, "the test took longer than the view");
        for (var n : group) {
            assertEquals(1, contents(n).stream().filter(transaction.getContent()::equals).count());
        }
    }

    /** It waits for the members of its committee and for nothing else, however long the wait without them is set to */
    @Test
    public void aMemberGoesOnFromItsStoreAsSoonAsItKnowsItsCommittee() throws Exception {
        cycles = 1_000_000;
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertOneChain(nodes.values());
        nodes.get(0).stop();

        var early = nodes.get(0).restarted(FOUNDERS - 1); // it does not know the last one yet
        early.start();
        Thread.sleep(2_000);
        assertFalse(early.choam.active(), this::states);
        early.see(FOUNDERS);
        assertOneChain(nodes.values());
        assertNotNull(producer(early), "it has its seat");

        // what is submitted to it at once is executed
        early.stop();
        var back = early.restarted();
        back.start();
        assertTrue(Utils.waitForCondition(PATIENCE, 1, () -> back.choam.active()), this::states);
        var message = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("at once")).build();
        back.choam.getSession().submit(message, Duration.ofSeconds(60)).get(90, TimeUnit.SECONDS);
    }

    /** It waits for the disk with each block. A virtual one can wait for seconds until it runs again, on a busy machine */
    @Test
    public void blocksAreAppliedByAPlatformThread() {
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        // only platform threads are among these
        assertTrue(Utils.waitForCondition(PATIENCE, 50, () -> Thread.getAllStackTraces()
                                                                    .keySet()
                                                                    .stream()
                                                                    .filter(t -> t.getName().startsWith("Linear["))
                                                                    .count() == FOUNDERS), this::states);
    }

    /** The others take its calls and don't answer, so that a round of gossip lasts until a call is given up */
    @Test
    public void aMemberGoesOnFromItsStoreWhileTheOthersDoNotAnswer() throws Exception {
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertOneChain(nodes.values());
        nodes.get(0).stop();
        var answer = new CountDownLatch(1);
        try {
            nodes.values().forEach(n -> n.silent = answer);
            var back = nodes.get(0).restarted();
            back.start();
            // less than one call may take, and the wait without the members is many rounds
            assertTrue(Utils.waitForCondition(5_000, 1, () -> back.choam.active()), this::states);
        } finally {
            answer.countDown();
        }
        assertOneChain(nodes.values());
    }

    /** One of the committee is away for good. It is waited for, and then the member goes on without it */
    @Test
    public void aMemberGoesOnFromItsStoreWithoutOneOfItsCommittee() throws Exception {
        cycles = 1;
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertOneChain(nodes.values());
        nodes.get(0).stop();
        nodes.get(FOUNDERS - 1).stop();

        var back = nodes.get(0).restarted(FOUNDERS - 1);
        back.start();
        Thread.sleep(500);
        assertFalse(back.choam.active(), "it has not waited for the last one");
        assertOneChain(List.of(back, nodes.get(1), nodes.get(2)));
    }

    /** With the same files, which the one that is closed has given up */
    @Test
    public void aMemberThatIsClosedCanComeBackInTheSameProcess() throws Exception {
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertOneChain(nodes.values());
        var closed = nodes.get(3);
        closed.stop();
        assertTrue(closed.choam.close(Duration.ofSeconds(30)), () -> atWorkNow("closed").toString());
        assertTrue(closed.choam.close(Duration.ofSeconds(30)), "closing it again does no harm");

        var back = new Node(3, FOUNDERS, closed.home);
        assertNotNull(back.choam.getBlockStore().getLastBlock(), "it has the blocks it had");
        back.start();
        var message = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("back")).build();
        nodes.get(0).choam.getSession().submit(message, Duration.ofSeconds(60)).get(90, TimeUnit.SECONDS);
        assertTrue(Utils.waitForCondition(PATIENCE, 50, () -> contents(back).contains(message.toByteString())),
                   this::states);
    }

    /** Whoever stops a member can wait until none of its threads is at work, and close what it uses */
    @Test
    public void nothingIsAtWorkOnceAMemberHasTerminated() throws Exception {
        epochs = 2;
        for (int i = 0; i < FOUNDERS; i++) {
            new Node(i, FOUNDERS).start();
        }
        assertOneChain(nodes.values());
        var first = nodes.get(0);
        assertFalse(first.choam.awaitTermination(Duration.ofMillis(100)), "it is running");
        var view = first.choam.blockChainState().getView().hash;
        assertTrue(Utils.waitForCondition(PATIENCE, 50, () -> !view.equals(first.choam.blockChainState().getView().hash)),
                   this::states);
        var release = new CountDownLatch(1);
        first.held = release;
        var message = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("under way")).build();
        nodes.values().forEach(n -> {
            try {
                n.choam.getSession().submit(message, Duration.ofSeconds(60));
            } catch (InvalidTransaction e) {
                throw new IllegalStateException(e);
            }
        });
        assertTrue(first.executing.await(PATIENCE, TimeUnit.MILLISECONDS), this::states);
        assertFalse(atWork("before").isEmpty(), "the threads of the members are not found");

        try {
            nodes.values().forEach(Node::stop);
            assertFalse(first.choam.awaitTermination(Duration.ofMillis(500)), "it executes a transaction");
        } finally {
            release.countDown();
        }
        for (var n : nodes.values()) {
            assertTrue(n.choam.awaitTermination(Duration.ofSeconds(30)), () -> "member: " + n.index + atWorkNow("late"));
        }
        assertEquals(List.of(), atWork("after"));
    }

    private List<String> atWorkNow(String name) {
        try {
            return atWork(name);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The stacks of all threads, virtual ones too, that are in the consensus or the chain, but for those of this test */
    private List<String> atWork(String name) throws IOException {
        var dump = directory.resolve(name + ".threads").toAbsolutePath();
        ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
                         .dumpThreads(dump.toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.TEXT_PLAIN);
        return Arrays.stream(Files.readString(dump).split("\n\\s*\n"))
                     .filter(t -> t.contains("com.hellblazer.delos.choam.") || t.contains("com.hellblazer.delos.ethereal.")
                     || t.contains("com.hellblazer.delos.ring."))
                     .filter(t -> !t.contains("FoundingClusterTest.nothingIsAtWork"))
                     .toList();
    }

    private static List<ByteString> contents(Node node) {
        return node.transactions.stream().map(Transaction::getContent).toList();
    }

    // as a member that does not check would
    private static void putInAUnit(Node node, Transaction transaction) throws ReflectiveOperationException {
        var source = Producer.class.getDeclaredField("ds");
        source.setAccessible(true);
        ((TxDataSource) source.get(producer(node))).offer(transaction);
    }

    private static boolean waitsLong(Node node) {
        try {
            var producer = producer(node);
            if (producer == null) {
                return false;
            }
            var assembly = Producer.class.getDeclaredField("assembly");
            assembly.setAccessible(true);
            return ((ViewAssembly) assembly.get(producer)).isWaitingLong();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return the epoch of the consensus in which the member is, -1 if none */
    private static int epoch(Node node) {
        try {
            var producer = producer(node);
            if (producer == null) {
                return -1;
            }
            var oracle = Producer.class.getDeclaredField("consensusOracle");
            oracle.setAccessible(true);
            var ethereal = EtherealConsensusOracle.class.getDeclaredField("ethereal");
            ethereal.setAccessible(true);
            var current = Ethereal.class.getDeclaredField("currentEpoch");
            current.setAccessible(true);
            return ((AtomicInteger) current.get(ethereal.get(oracle.get(producer)))).get();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return null if the member has no seat, or not taken it yet */
    private static Producer producer(Node node) {
        try {
            var producer = Associate.class.getDeclaredField("producer");
            producer.setAccessible(true);
            return node.choam.committeeState().getCommittee() instanceof Associate associate
                   ? (Producer) producer.get(associate) : null;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** All have the same genesis, take part or follow, and execute what one of them submits */
    private void assertOneChain(Collection<Node> group) throws Exception {
        assertTrue(Utils.waitForCondition(PATIENCE, 50, () -> group.stream().allMatch(n -> n.genesis() != null)),
                   this::states);
        assertEquals(1, group.stream().map(Node::genesis).distinct().count());
        assertTrue(Utils.waitForCondition(PATIENCE, 50, () -> group.stream().allMatch(n -> n.choam.active())),
                   this::states);

        group.forEach(n -> n.executed.clear());
        submit(group, System.currentTimeMillis() + PATIENCE);
        assertTrue(Utils.waitForCondition(PATIENCE, 50, () -> group.stream().noneMatch(n -> n.executed.isEmpty())),
                   this::states);
    }

    private void submit(Collection<Node> group, long deadline) throws Exception {
        var session = group.iterator().next().choam.getSession();
        var transaction = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("after the genesis")).build();
        while (true) {
            try {
                session.submit(transaction, Duration.ofSeconds(10)).get(15, TimeUnit.SECONDS);
                break;
            } catch (ExecutionException | CancellationException | TimeoutException e) {
                if (System.currentTimeMillis() > deadline) {
                    throw new AssertionError(states(), e);
                }
            }
        }
    }

    private String states() {
        return nodes.values().stream().map(n -> "\n" + n.index + " " + n.choam.logState()).toList().toString();
    }

    private Context<Member> view(int size) {
        return new StaticContext<>(origin, members.subList(0, size), (short) Math.max(FOUNDERS, Math.min(size, 7)), 3,
                                   0.99999, 0.2, size);
    }

    private class Node {
        private final CHOAM         choam;
        private final Queue<Digest> executed = new ConcurrentLinkedQueue<>();
        private final Queue<Transaction> transactions = new ConcurrentLinkedQueue<>();
        private final CountDownLatch executing = new CountDownLatch(1);
        private final Path          home;
        private final int           index;
        private final Router        router;
        private volatile CountDownLatch held; // keeps the next transaction from being executed
        private volatile CountDownLatch silent; // keeps calls to this member from being answered
        private volatile boolean    stopped;

        private Node(int index, int seen) {
            this(index, seen, directory.resolve("member-" + index));
        }

        private Node(int index, int seen, Path home) {
            this.index = index;
            this.home = home;
            home.toFile().mkdirs();
            var member = (SigningMember) members.get(index);
            router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(MOST), Executors.newThreadPerTaskExecutor(call -> Thread.ofVirtual().unstarted(() -> {
                var latch = silent;
                if (latch != null) {
                    awaitUninterruptibly(latch);
                }
                call.run();
            })));
            var params = Parameters.newBuilder()
                                   .setCheckpointBlockDelta(views)
                                   .setSynchronizationCycles(cycles)
                                   .setMvBuilder(
                                   new MvStoreBuilder().setFileName(home.resolve("blocks").toFile()))
                                   .setBootstrap(
                                   BootstrapParameters.newBuilder().setGossipDuration(Duration.ofMillis(25)).build())
                                   .setGossipDuration(Duration.ofMillis(25))
                                   .setProducer(ProducerParameters.newBuilder()
                                                                  .setGossipDuration(Duration.ofMillis(25))
                                                                  .setBatchInterval(Duration.ofMillis(50))
                                                                  .setEthereal(Config.newBuilder()
                                                                                     .setSigner(member)
                                                                                     .setNumberOfEpochs(epochs)
                                                                                     .setEpochLength(epochs == 12 ? 33 : 11)
                                                                                     .setEpochsHeld(epochsHeld)
                                                                                     // a newcomer takes part from the next
                                                                                     // view on, which comes late at rest
                                                                                     .setSlowestPace(pace))
                                                                  .build());
            var founding = Founding.of(members.subList(0, FOUNDERS), params.settings(_ -> List.of()), origin);
            if (index < FOUNDERS) {
                params.setFounding(founding);
            } else {
                params.setGenesisViewId(founding.digest(DigestAlgorithm.DEFAULT));
            }
            var processor = new TransactionExecutor() {
                @SuppressWarnings({ "unchecked", "rawtypes" })
                @Override
                public void execute(int i, Digest hash, Transaction tx, CompletableFuture onComplete) {
                    var latch = held;
                    if (latch != null) {
                        executing.countDown();
                        awaitUninterruptibly(latch);
                    }
                    executed.add(hash);
                    transactions.add(tx);
                    if (onComplete != null) {
                        onComplete.completeAsync(Object::new, executor);
                    }
                }
            };
            choam = new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                            .setMember(member)
                                                            .setCommunications(router)
                                                            .setProcessor(processor)
                                                            .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                            .setContext(view(seen))
                                                            .build()));
            nodes.put(index, this);
        }

        private long checkpoint() {
            var checkpoint = choam.getCheckpointManager().currentCheckpoint();
            return checkpoint == null || checkpoint.height() == null ? 0 : checkpoint.height().longValue();
        }

        private boolean lacksEarlyBlocks() {
            // the first is a checkpoint and stays. So do those that begin a view: that is the third if nothing was written in
            // the first view
            var all = BlockReplication.newBuilder()
                                      .setFrom(3)
                                      .setTo(2)
                                      .setBlocksBff(new BloomFilter.ULongBloomFilter(0, 1, 0.1).toBff())
                                      .build();
            return checkpoint() > 3 && choam.fetchBlocks(all)
                                            .getBlocksList()
                                            .stream()
                                            .allMatch(b -> b.getBlock().hasReconfigure());
        }

        private Digest genesis() {
            var genesis = choam.blockChainState().getGenesis();
            return genesis == null ? null : genesis.hash;
        }

        private Node restarted() throws IOException {
            return restarted(FOUNDERS);
        }

        /** With the files as they are now. A member that was stopped has them open still, as it would end with its process */
        private Node restarted(int seen) throws IOException {
            var copy = home.resolveSibling(home.getFileName() + "-restarted");
            try (var files = Files.walk(home)) {
                for (var file : files.toList()) {
                    Files.copy(file, copy.resolve(home.relativize(file)));
                }
            }
            return new Node(index, seen, copy);
        }

        private void see(int size) {
            choam.rotateViewKeys(new ViewChange(view(size), origin.prefix(size), List.of(), List.of()));
        }

        private void start() {
            router.start();
            choam.start();
        }

        private void stop() {
            if (!stopped) {
                stopped = true;
                router.close(Duration.ofSeconds(0));
                choam.stop();
            }
        }
    }
}
