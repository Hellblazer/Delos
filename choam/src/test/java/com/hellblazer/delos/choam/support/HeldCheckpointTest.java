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
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.TestChain;
import com.hellblazer.delos.choam.TransactionExecutor;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * A member that has no seat executes the checkpoint blocks that others make. It can only start again from a state it has
 * (Delos-2xsx)
 *
 * @author hal.hildebrand
 */
public class HeldCheckpointTest {
    private static final int SEGMENT = 8;

    @TempDir
    private File                  directory;
    private TestChain             chain;
    private BlockChainStateHolder chainState;
    private CheckpointManagerImpl checkpoints;
    private BlockDispatcher       dispatcher;
    private Error                 failure;
    private int                   files;
    private final List<String>    order = new ArrayList<>(); // what is asked of the state machine
    private Parameters            params;
    private String                here = "";  // the state of this member, null if it cannot be written
    private MVStore               mvStore;
    private int                   steps = Integer.MAX_VALUE; // of the removal of old blocks, then it is stopped
    private MVBlockStore          store;
    private int                   written;

    /** A checkpointer of a member without any state, as in the blocks of {@link TestChain#checkpoint()} */
    static File noState(ULong height) {
        try {
            return File.createTempFile("none-" + height, ".chk");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        List<Member> members = IntStream.range(0, 4)
                                        .mapToObj(_ -> stereotomy.newIdentifier())
                                        .map(ControlledIdentifierMember::new)
                                        .map(m -> (Member) m)
                                        .toList();
        mvStore = new MVStore.Builder().open();
        store = new MVBlockStore(DigestAlgorithm.DEFAULT, mvStore);
        chain = TestChain.certifiedBy(store, members, entropy);
        params = Parameters.newBuilder()
                           .setCheckpointSegmentSize(SEGMENT)
                           .setCrowns(2)
                           .setMaxCachedCheckpoints(1)
                           .build(RuntimeParameters.newBuilder()
                                                   .setContext(new StaticContext<>(DigestAlgorithm.DEFAULT.getOrigin(),
                                                                                   0.2, members, 3))
                                                   .setMember((SigningMember) members.getFirst())
                                                   .setCheckpointer(height -> {
                                                       written++;
                                                       order.add("write " + height);
                                                       if (failure != null) {
                                                           throw failure;
                                                       }
                                                       return here == null ? null : file(here);
                                                   })
                                                   .setProcessor(new TransactionExecutor() {
                                                       @Override
                                                       public void beginBlock(ULong height, Digest hash) {
                                                           order.add("begin " + height);
                                                       }

                                                       @Override
                                                       @SuppressWarnings("rawtypes")
                                                       public void execute(int index, Digest hash, Transaction tx,
                                                                           CompletableFuture onComplete) {
                                                       }
                                                   })
                                                   .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                   .build());
        chainState = new BlockChainStateHolder(DigestAlgorithm.DEFAULT, 100);
        checkpoints = new CheckpointManagerImpl(store, params);
        var committee = new CommitteeStateHolder();
        committee.setCommittee(mock(Committee.class));
        dispatcher = new BlockDispatcher(committee, chainState, params.runtime(), checkpoints,
                                         new OldBlocks(store, checkpoints, Runnable::run, () -> steps-- > 0,
                                                       params.member().getId()),
                                         LoggerFactory.getLogger(HeldCheckpointTest.class), () -> {}, () -> {},
                                         (_, _) -> {}, (_, _) -> {}, _ -> {}, () -> {});
        chainState.setGenesis(chain.genesis().getLastBlock());
        checkpoints.updateCheckpoint(chain.getGenesis());
    }

    @Test
    public void aMemberWithoutASeatStartsAgainAfterCheckpointsOfOthers() {
        accept("one");                         // 1
        chain.userBlocks(3).viewChange();      // 2, 3, 4 and view 5
        accept("two");                         // 6
        chain.userBlocks(3).viewChange();      // 7, 8, 9 and view 10
        var last = accept("three");            // 11
        chain.userBlocks(2);

        assertGone(2, 4);
        assertEquals(List.of("restore 11", "end 12", "end 13"), startedAgain());
        assertNotNull(checkpoints.getCheckpointState(last.height()), "it can give the state to a member that joins");
    }

    /** The first thing a state machine does in a block can change its state */
    @Test
    public void theStateIsWrittenBeforeTheBlockBegins() {
        accept("one");                         // 1
        chain.userBlocks(3).viewChange();      // 2, 3, 4 and view 5
        accept("two");                         // 6

        assertEquals(List.of("write 0", "begin 1", "write 5", "begin 6"), order);
    }

    /** Each is the whole state. A member that is started again often must not gather them */
    @Test
    public void aStartLeavesTheLastState() {
        accept("one");                         // 1
        chain.userBlocks(3).viewChange();      // 2, 3, 4 and view 5
        checkpoints = new CheckpointManagerImpl(store, params);
        checkpoints.updateCheckpoint(hashed(1));
        accept("two");                         // 6
        assertEquals(Set.of(ULong.valueOf(1), ULong.valueOf(6)), states());

        startedAgain();

        assertEquals(Set.of(ULong.valueOf(6)), states());
    }

    @Test
    public void itKeepsTheBlocksItNeedsWhileItHasNoStateOfItsOwn() {
        accept("one");                         // 1
        chain.userBlocks(3).viewChange();      // 2, 3, 4 and view 5
        here = null;
        accept("two", null);                   // 6
        chain.userBlocks(3).viewChange();      // 7, 8, 9 and view 10
        accept("three", "not that of the others"); // 11
        chain.userBlocks(3).viewChange();      // 12, 13, 14 and view 15

        IntStream.rangeClosed(1, 15).forEach(i -> assertTrue(has(i), "missing: " + i));
        assertNull(checkpoints.getCheckpointState(ULong.valueOf(11)), "it would be given to others");
        assertEquals("restore 1", startedAgain().getFirst());
        assertEquals("end 15", startedAgain().getLast());

        // the first it has again. What was kept goes with the next
        accept("four");                        // 16
        chain.userBlocks(3).viewChange();      // 17, 18, 19 and view 20
        assertTrue(has(2));
        accept("five");                        // 21
        assertGone(2, 4);
        assertGone(7, 9);
        assertGone(12, 14);
        IntStream.rangeClosed(16, 21).forEach(i -> assertTrue(has(i), "missing: " + i));
        assertEquals(List.of("restore 21"), startedAgain());
    }

    /** The removal takes three steps for these blocks */
    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 3 })
    public void aMemberStoppedWhileItRemovesOldBlocksStartsAgainAndRemovesTheRest(int done) {
        accept("one");                         // 1
        chain.userBlocks(250).viewChange();    // 2 to 251 and view 252
        accept("two");                         // 253
        chain.userBlocks(3).viewChange();      // 254, 255, 256 and view 257
        steps = done;

        accept("three");                       // 258

        assertGone(2, Math.min(251, 1 + 100 * done));
        IntStream.rangeClosed(2 + 100 * done, 258).forEach(i -> assertTrue(has(i), "missing: " + i));
        chain.userBlocks(2).viewChange();      // 259, 260 and view 261
        assertEquals(List.of("restore 258", "end 259", "end 260", "end 261"), startedAgain());

        steps = Integer.MAX_VALUE;
        accept("four");                        // 262
        assertGone(2, 251);
        assertGone(254, 256);
        IntStream.rangeClosed(257, 262).forEach(i -> assertTrue(has(i), "missing: " + i));
        assertTrue(has(1) && has(252) && has(253));
        assertEquals(List.of("restore 262"), startedAgain());
    }

    /** It has a seat, and makes each checkpoint block before that of the others comes */
    @Test
    public void aMemberWithAnotherStateKeepsTheOneItCanStartFrom() {
        accept("one");                         // 1
        for (int i = 0; i < 3; i++) {
            chain.userBlocks(3).viewChange();
            makes("another");
            accept("that of the others", "another");
        }
        chain.userBlocks(3).viewChange();
        makes("another");

        assertEquals(Set.of(ULong.valueOf(1), chain.getLastBlock().height().add(1)), states());
        assertEquals("restore 1", startedAgain().getFirst());
    }

    /** As above, but it was started again in between, and the last state it can start from was made before that */
    @Test
    public void aMemberThatWasStartedAgainKeepsTheStateItCanStartFrom() {
        accept("one");                         // 1
        chain.userBlocks(3).viewChange();      // 2, 3, 4 and view 5
        var last = accept("two", null);        // 6
        checkpoints = new CheckpointManagerImpl(store, params);
        var processor = new TransactionExecutor() {
            @Override
            @SuppressWarnings("rawtypes")
            public void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete) {
            }

            @Override
            public Executed lastExecuted() {
                return new Executed(last.height(), last.hash, -1);
            }
        };
        assertTrue(new StoredChain(store, processor, checkpoints, new BlockChainStateHolder(DigestAlgorithm.DEFAULT, 100),
                                   DigestAlgorithm.DEFAULT, params.member().getId()).restore());
        chain.userBlocks(3).viewChange();      // 7, 8, 9 and view 10

        makes("another");
        chain.userBlocks(1);
        makes("another");

        assertTrue(states().contains(ULong.valueOf(1)), () -> "has: " + states());
        assertEquals("restore 1", startedAgain().getFirst());
    }

    /** What the member made is wrong, and what it has when the block comes is right */
    @Test
    public void theStateOfTheBlockTakesThePlaceOfAnother() {
        makes("something larger that was made too early");

        var block = accept("one");

        assertEquals(block.block.getCheckpoint(), checkpoints.getCheckpoint(block.height()));
        assertEquals(List.of("restore 1"), startedAgain());
    }

    @Test
    public void aBlockIsProcessedAlsoIfTheStateCannotBeWritten() {
        accept("one");                         // 1
        chain.userBlocks(3).viewChange();      // 2, 3, 4 and view 5
        failure = new OutOfMemoryError("for the test");

        var block = accept("two");

        assertEquals(block, checkpoints.currentCheckpoint());
        failure = null;
        assertEquals("restore 1", startedAgain().getFirst());
    }

    /** It is on another thread than that which executes blocks, and can find the state of a later one */
    @Test
    public void aMemberOfTheCommitteeThatIsLateTakesNothingAway() {
        var block = accept("one");
        chain.userBlocks(1);

        var made = checkpoints.createCheckpointAndGet(block.height(), file("a later state"));

        assertEquals(block.block.getCheckpoint(), made);
        assertEquals(List.of("restore 1", "end 2"), startedAgain());
    }

    @Test
    public void aMemberOfTheCommitteeThatIsLateStoresNoLaterState() {
        accept("one");                         // 1
        chain.userBlocks(3).viewChange();      // 2, 3, 4 and view 5
        var block = accept("two", null);       // 6

        checkpoints.createCheckpointAndGet(block.height(), file("a later state"));

        assertEquals(Set.of(ULong.valueOf(1)), states());
        assertNull(checkpoints.getCheckpointState(block.height()));
    }

    @Test
    public void aMemberThatMadeTheBlockWritesItsStateOnce() {
        makes("one");

        accept("one");

        assertEquals(0, written);
        assertEquals(List.of("restore 1"), startedAgain());
    }

    /** As a member of the committee does for the next block */
    private void makes(String state) {
        assertNotNull(checkpoints.createCheckpointAndGet(chain.getLastBlock().height().add(1), file(state)));
    }

    private Set<ULong> states() {
        var prefix = "CHECKPOINT-";
        return mvStore.getMapNames()
                      .stream()
                      .filter(n -> n.startsWith(prefix))
                      .map(n -> ULong.valueOf(n.substring(prefix.length())))
                      .collect(Collectors.toSet());
    }

    private HashedCertifiedBlock accept(String state) {
        return accept(state, state);
    }

    /**
     * @param state - of those that made the block
     * @param mine  - the state here
     */
    private HashedCertifiedBlock accept(String state, String mine) {
        here = mine;
        var checkpoint = chain.checkpoint(file(state), SEGMENT).getLastBlock();
        chainState.setHead(checkpoint);
        dispatcher.processBlock();
        return checkpoint;
    }

    private void assertGone(int from, int to) {
        IntStream.rangeClosed(from, to).forEach(i -> assertFalse(has(i), "not collected: " + i));
    }

    private File file(String content) {
        try {
            return Files.writeString(new File(directory, "state-" + files++).toPath(), content).toFile();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private HashedCertifiedBlock hashed(int height) {
        return new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, store.getCertifiedBlock(ULong.valueOf(height)));
    }

    private boolean has(int height) {
        return store.containsBlock(ULong.valueOf(height));
    }

    /** What a member does that was killed, and has to replace its state */
    private List<String> startedAgain() {
        var done = new ArrayList<String>();
        var processor = new TransactionExecutor() {
            @Override
            public void endBlock(ULong height, Digest hash) {
                done.add("end " + height);
            }

            @Override
            @SuppressWarnings("rawtypes")
            public void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete) {
            }

            @Override
            public Executed lastExecuted() {
                return new Executed(ULong.valueOf(0), Digest.NONE, StoredChain.REBUILD);
            }
        };
        var runtime = RuntimeParameters.newBuilder()
                                       .setContext(params.context())
                                       .setMember(params.member())
                                       .setProcessor(processor)
                                       .setRestorer((block, _) -> done.add("restore " + block.height()))
                                       .build();
        var manager = new CheckpointManagerImpl(store, Parameters.newBuilder().build(runtime));
        assertTrue(new StoredChain(store, processor, manager, new BlockChainStateHolder(DigestAlgorithm.DEFAULT, 100),
                                   DigestAlgorithm.DEFAULT, params.member().getId()).restore());
        return done;
    }
}
