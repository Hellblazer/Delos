/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.TransactionExecutor;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.File;
import java.sql.SQLException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static com.hellblazer.delos.state.Mutator.batch;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The checkpoint of a member and the blocks after it, replayed into an empty state machine in this process, give the
 * state the member has. The statement under test adds 1 to a row, so an execution too many or too few shows in the value.
 * No member joins over the network here.
 * <p>
 * The test also checks that no transaction is in two blocks. That part is a smoke test: with the Ethereal defect that
 * ordered units twice, it failed in one of ten runs. UnitOrderedOnceTest in the ethereal module is the regression test.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class ReplayFromCheckpointTest extends AbstractLifecycleTest {
    private static final int    MAX_CHECKPOINTS = 10;
    private static final int    MAX_SUBMISSIONS = 100;
    private static final String ADD_ONE         = "update books set price = price + 1 where id = 1005";

    private static final float  GENESIS_PRICE   = 55.55f;

    /** member id -> transaction hash -> heights of the blocks that executed it */
    private final Map<Digest, Map<Digest, List<ULong>>> executed = new ConcurrentHashMap<>();
    /** the hashes of the transactions that carry ADD_ONE */
    private final Set<Digest>                           additions = ConcurrentHashMap.newKeySet();

    @Test
    public void theReplayedStateIsTheStateOfTheMember() throws Exception {
        pre();
        var mutator = updaters.get(members.getLast()).getMutator(choams.get(members.getLast().getId()).getSession());
        var confirmed = 0;
        Recovered recovered = null;
        for (int i = 0; i < MAX_CHECKPOINTS && recovered == null; i++) {
            confirmed += submitToNextCheckpoint(mutator);
            confirmed += submit(mutator, 3);
            recovered = recover();
        }
        assertNotNull(recovered, "no member had a checkpoint and the blocks after it");
        assertEquals(recovered.expected(), recovered.effects(), "a member restored from a checkpoint differs");

        assertTrue(Utils.waitForCondition(60_000, 100, this::settled), "members did not settle: " + counts());
        for (var entry : executed.entrySet()) {
            for (var txn : entry.getValue().entrySet()) {
                assertEquals(1, txn.getValue().size(),
                             "transaction: " + txn.getKey() + " executed at heights: " + txn.getValue() + " on: "
                             + entry.getKey());
            }
        }
        // the statement is the same every time, and each submission of it counts
        assertTrue(additions.size() >= confirmed, additions.size() + " executed, confirmed: " + confirmed);
        assertTrue(Utils.waitForCondition(30_000, 100, () -> members.stream().allMatch(m -> count(m) == additions.size())),
                   "transactions executed: " + additions.size() + " effects: " + counts());
    }

    @Override
    protected int checkpointBlockSize() {
        return 3;
    }

    @Override
    protected byte disc() {
        return 7;
    }

    @Override
    protected TransactionExecutor processor(SigningMember member, SqlStateMachine stateMachine) {
        var delegate = stateMachine.getExecutor();
        var ledger = executed.computeIfAbsent(member.getId(), _ -> new ConcurrentHashMap<>());
        return new TransactionExecutor() {
            private volatile ULong height;

            @Override
            public void beginBlock(ULong height, Digest hash) {
                this.height = height;
                delegate.beginBlock(height, hash);
            }

            @Override
            public void endBlock(ULong height, Digest hash) {
                delegate.endBlock(height, hash);
            }

            @Override
            @SuppressWarnings("rawtypes")
            public void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete) {
                ledger.computeIfAbsent(hash, _ -> new CopyOnWriteArrayList<>()).add(height);
                if (tx.getContent().toStringUtf8().contains(ADD_ONE)) {
                    additions.add(hash);
                }
                delegate.execute(index, hash, tx, onComplete);
            }

            @Override
            public void genesis(Digest hash, List<Transaction> initialization) {
                delegate.genesis(hash, initialization);
            }
        };
    }

    /** the last checkpoint of a member, 0 before the first */
    private ULong checkpointOf(Member member) {
        var checkpoint = choams.get(member.getId()).getCheckpointManager().currentCheckpoint();
        return checkpoint == null ? ULong.valueOf(0) : checkpoint.height();
    }

    /**
     * Do what a joining member does with the state of another one: restore its last checkpoint into an empty state
     * machine, and execute the blocks after it. Answers null if no member has a checkpoint with additions in it and
     * additions in the blocks after it.
     */
    private Recovered recover() throws Exception {
        for (var member : members) {
            var choam = choams.get(member.getId());
            var checkpoint = choam.getCheckpointManager().currentCheckpoint();
            var state = checkpoint == null ? null : choam.getCheckpointManager().getCheckpointState(checkpoint.height());
            if (state == null) {
                continue;
            }
            var ledger = executed.get(member.getId());
            var head = updaters.get(member).getCurrentBlock().height();
            var blocks = new ArrayList<HashedCertifiedBlock>();
            for (var h = checkpoint.height().add(1); h.compareTo(head) <= 0; h = h.add(1)) {
                var block = choam.getBlockStore().getCertifiedBlock(h);
                if (block != null) {
                    blocks.add(new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, block));
                }
            }
            var before = additions(ledger, checkpoint.height());
            var expected = additions(ledger, head);
            if (before == 0 || expected == before || blocks.size() != head.subtract(checkpoint.height()).intValue()) {
                continue;
            }
            var name = "restored-" + UUID.randomUUID();
            var fresh = new SqlStateMachine(member.getId(), "jdbc:h2:mem:" + name, new Properties(),
                                            new File("target/" + name));
            try {
                fresh.getBootstrapper().accept(checkpoint, state);
                assertEquals(before, count(fresh), "the checkpoint at: " + checkpoint.height());
                blocks.forEach(block -> replay(block, fresh.getExecutor()));
                return new Recovered(expected, count(fresh));
            } finally {
                fresh.close();
            }
        }
        return null;
    }

    private void replay(HashedCertifiedBlock block, TransactionExecutor executor) {
        executor.beginBlock(block.height(), block.hash);
        if (block.block.hasExecutions()) {
            var transactions = block.block.getExecutions().getExecutionsList();
            for (int i = 0; i < transactions.size(); i++) {
                executor.execute(i, CHOAM.hashOf(transactions.get(i), DigestAlgorithm.DEFAULT), transactions.get(i),
                                 null);
            }
        }
        executor.endBlock(block.height(), block.hash);
    }

    /** how many different additions the ledger has up to the height */
    private long additions(Map<Digest, List<ULong>> ledger, ULong height) {
        return ledger.entrySet()
                     .stream()
                     .filter(e -> additions.contains(e.getKey()))
                     .filter(e -> e.getValue().getFirst().compareTo(height) <= 0)
                     .count();
    }

    private int submitToNextCheckpoint(Mutator mutator) {
        var last = checkpointOf(members.getLast());
        int confirmed = 0;
        for (int i = 0; i < MAX_SUBMISSIONS && checkpointOf(members.getLast()).equals(last); i++) {
            confirmed += submit(mutator, 1);
        }
        return confirmed;
    }

    private long count(Member member) {
        return count(updaters.get(member));
    }

    private long count(SqlStateMachine stateMachine) {
        try (var connection = stateMachine.newConnection(); var statement = connection.createStatement();
             var results = statement.executeQuery("select price from books where id = 1005")) {
            return results.next() ? Math.round(results.getFloat(1) - GENESIS_PRICE) : -1;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<Digest, Long> counts() {
        var counts = new HashMap<Digest, Long>();
        members.forEach(m -> counts.put(m.getId(), count(m)));
        return counts;
    }

    /** All members are at the same height. The futures of this test are done by then, submit() waits for each. */
    private boolean settled() {
        return members.stream().map(m -> choams.get(m.getId())).map(CHOAM::currentHeight).distinct().count() == 1;
    }

    /**
     * Submit the statement, one transaction each time, until this many are confirmed. The outcome of a failed submission
     * is unknown, it may have been executed.
     */
    private int submit(Mutator mutator, int count) {
        for (int i = 0; i < count; i++) {
            assertTrue(Utils.waitForCondition(60_000, 50, () -> isConfirmed(mutator)),
                       "no submission is confirmed, effects: " + counts());
        }
        return count;
    }

    private boolean isConfirmed(Mutator mutator) {
        try {
            mutator.execute(batch(ADD_ONE), 0, Duration.ofSeconds(30)).get(60, TimeUnit.SECONDS);
            return true;
        } catch (ExecutionException | CancellationException e) {
            return false;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** the additions that a restored state machine should show, and those that it does show */
    private record Recovered(long expected, long effects) {
    }
}
