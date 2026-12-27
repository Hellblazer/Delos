/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.choam.TransactionExecutor;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.state.proto.Txn;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A view that is taken up without the blocks before it cancels an in-flight keyed write that may be committed all the same. The session resubmits it, and every
 * replica applies the write once.
 * <p>
 * The committee decides whether the cancelled attempt is committed, and whether it or the resubmission is ordered first.
 * The test repeats the scenario with a new write until both attempts have been committed, and holds every write to having
 * been applied once.
 *
 * @author hal.hildebrand
 */
public class IdempotentRetryClusterTest extends AbstractLifecycleTest {

    private static final int      ROUNDS  = 10;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final Map<Member, KeyedExecutor> executors = new ConcurrentHashMap<>();

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    public void aCancelledWriteThatCommitsIsAppliedOnce() throws Exception {
        pre();
        var submitter = members.getLast();
        var choam = choams.get(submitter.getId());
        var session = choam.getSession();
        var mutator = updaters.get(submitter).getMutator(session);
        var executor = executors.get(submitter);

        mutator.execute(Mutator.idempotencyConfig(0), TIMEOUT).get(30, TimeUnit.SECONDS);
        // Without a key, so a retry can have it executed twice
        mutator.execute(mutator.batch("create table if not exists probe(id int primary key, v int)",
                                      "merge into probe values (1, 0)"), TIMEOUT).get(30, TimeUnit.SECONDS);

        for (int round = 1; round <= ROUNDS; round++) {
            var key = IdempotencyKey.random();
            // Hold the submitter's block processing so that the write is still in flight when the view changes
            var release = executor.hold();
            var result = mutator.execute(mutator.batch("update probe set v = v + 1"), 5, TIMEOUT, key);
            var view = choam.blockChainState().getView().hash;
            try {
                // Cancelled before it is in a block, the committee may drop it
                var others = members.stream().filter(m -> !m.equals(submitter)).toList();
                assertTrue(Utils.waitForCondition(10_000, 10, () -> others.stream()
                                                                          .noneMatch(m -> executors.get(m)
                                                                                                   .attempts(key)
                                                                                                   .isEmpty())
                || others.stream().anyMatch(m -> !view.equals(viewOf(m)))), "the others execute it, round: " + round);
                if (others.stream().anyMatch(m -> !view.equals(viewOf(m)))) {
                    // The block held may be the one of the next view. The others then no longer take what is of this one,
                    // and the write is submitted again once the submitter has come to that view
                    release.countDown();
                    assertArrayEquals(new int[] { 1 }, result.get(60, TimeUnit.SECONDS), "round: " + round);
                    continue;
                }
                var height = updaters.get(submitter).getCurrentBlock().height().longValue() + 1;
                session.setView(new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder()
                                                                                                .setBlock(
                                                                                                Block.newBuilder()
                                                                                                     .setHeader(
                                                                                                     Header.newBuilder()
                                                                                                           .setHeight(
                                                                                                           height)))
                                                                                                .build()));
                // the committee takes what is of the view it is in
                session.enter(choam.blockChainState().getView());
            } finally {
                release.countDown();
            }

            assertArrayEquals(new int[] { 1 }, result.get(60, TimeUnit.SECONDS), "round: " + round);

            var twiceEverywhere = Utils.waitForCondition(10_000, 100, () -> members.stream()
                                                                                   .allMatch(m -> executors.get(m)
                                                                                                           .attempts(key)
                                                                                                           .size() >= 2));
            if (!twiceEverywhere) {
                continue; // the committee dropped the cancelled attempt: nothing for the replicas to recognise
            }

            var attempts = List.copyOf(executor.attempts(key));
            // The cancelling has a thread of its own. The block released can be quicker, and then has the attempt before that
            assertTrue(attempts.stream().anyMatch(a -> a.completion() == null || a.completion().isCancelled()),
                       "the view change must have cancelled an attempt that was executed");
            assertEquals(attempts.size(), attempts.stream().map(Attempt::hash).distinct().count(),
                         "a resubmission is a new transaction");
            for (var attempt : attempts) {
                var completion = attempt.completion();
                if (completion != null && completion.isCompletedExceptionally() && !completion.isCancelled()) {
                    var failure = assertThrows(ExecutionException.class, () -> completion.get(10, TimeUnit.SECONDS));
                    assertInstanceOf(AlreadyAppliedException.class, failure.getCause());
                }
            }
            for (var member : members) {
                assertEquals(round, value(member), "a write was applied more than once on: " + member.getId());
            }
            return;
        }
        fail("no write had both of its attempts committed in " + ROUNDS + " rounds: " + choam.logState());
    }

    @Override
    protected int checkpointBlockSize() {
        return 10;
    }

    @Override
    protected byte disc() {
        return 3;
    }

    @Override
    protected TransactionExecutor processor(SigningMember member, SqlStateMachine machine) {
        var executor = new KeyedExecutor(machine.getExecutor());
        executors.put(member, executor);
        return executor;
    }

    private Digest viewOf(Member member) {
        return choams.get(member.getId()).blockChainState().getView().hash;
    }

    private int value(Member member) throws SQLException {
        try (var connection = updaters.get(member).newConnection();
             var statement = connection.createStatement();
             var results = statement.executeQuery("select v from probe where id = 1")) {
            assertTrue(results.next());
            return results.getInt(1);
        }
    }

    @SuppressWarnings("rawtypes")
    private record Attempt(Digest hash, CompletableFuture completion) {
    }

    // Records the executions of keyed transactions, and can hold the start of the next block
    private static class KeyedExecutor implements TransactionExecutor {
        private final Map<ByteString, List<Attempt>>  keyed = new ConcurrentHashMap<>();
        private final AtomicReference<CountDownLatch> gate  = new AtomicReference<>();
        private final TransactionExecutor             delegate;

        private KeyedExecutor(TransactionExecutor delegate) {
            this.delegate = delegate;
        }

        @Override
        public void beginBlock(ULong height, Digest hash) {
            var held = gate.get();
            if (held != null) {
                try {
                    if (!held.await(30, TimeUnit.SECONDS)) {
                        LoggerHolder.LOG.error("Block: {} was never released", height);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            delegate.beginBlock(height, hash);
        }

        @Override
        public void endBlock(ULong height, Digest hash) {
            delegate.endBlock(height, hash);
        }

        @SuppressWarnings("rawtypes")
        @Override
        public void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete) {
            delegate.execute(index, hash, tx, onComplete);
            // recorded after the execution, so that a recorded attempt is one the replica is done with
            try {
                var key = Txn.parseFrom(tx.getContent()).getIdempotencyKey();
                if (!key.isEmpty()) {
                    keyed.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(new Attempt(hash, onComplete));
                }
            } catch (InvalidProtocolBufferException e) {
                LoggerHolder.LOG.error("Unreadable transaction: {}", hash, e);
            }
        }

        @Override
        public void genesis(Digest hash, List<Transaction> initialization) {
            delegate.genesis(hash, initialization);
        }

        private List<Attempt> attempts(IdempotencyKey key) {
            return keyed.getOrDefault(key.bytes(), List.of());
        }

        private CountDownLatch hold() {
            var latch = new CountDownLatch(1);
            gate.set(latch);
            return latch;
        }
    }

    private static final class LoggerHolder {
        private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(IdempotentRetryClusterTest.class);
    }
}
