/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.Session;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.proto.SubmitResult.Result;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.SubmittedTransaction;
import com.hellblazer.delos.context.DynamicContextImpl;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.delphinius.Oracle;
import com.hellblazer.delos.delphinius.Oracle.Assertion;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.model.delphinius.ShardedOracle;
import com.hellblazer.delos.model.stereotomy.ShardedKERL;
import com.hellblazer.delos.state.Mutator;
import com.hellblazer.delos.state.SqlStateMachine;
import com.hellblazer.delos.state.proto.Txn;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The retries of ShardedOracle and ShardedKERL, when the first attempt is cancelled by a view change and committed all
 * the same
 *
 * @author hal.hildebrand
 */
public class ShardedRetryTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    @TempDir
    Path directory;

    private final AtomicLong               clock = new AtomicLong();
    private       ScheduledExecutorService scheduler;
    private       ExecutorService          callers;
    private       HeldChain                chain;
    private       ShardedOracle            oracle;
    private       Assertion                grant;

    @BeforeEach
    public void before() throws Exception {
        scheduler = Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());
        callers = Executors.newVirtualThreadPerTaskExecutor();
        chain = new HeldChain();
        oracle = new ShardedOracle(chain.dataSource(), chain.mutator, TIMEOUT,
                                   () -> ULong.valueOf(clock.incrementAndGet()));
        var ns = Oracle.namespace("my-org");
        grant = ns.subject("Users", ns.relation("member"))
                  .assertion(ns.object("123", ns.relation("View")));
    }

    @AfterEach
    public void after() {
        scheduler.shutdownNow();
        callers.shutdownNow();
        chain.machine.close();
    }

    @Test
    public void anAddWhoseFirstAttemptAppliedReportsItAsAdded() throws Exception {
        chain.holding = true;
        var added = oracle.add(grant);
        chain.viewChange();
        chain.executeNext();
        chain.executeNext();

        assertTrue(added.get(10, TimeUnit.SECONDS).added(), "this caller added the assertion");
        assertTrue(oracle.check(grant));
    }

    @Test
    public void aDeleteBetweenTheAttemptsOfAnAddStands() throws Exception {
        chain.holding = true;
        var added = oracle.add(grant);
        chain.viewChange();
        var deleted = oracle.delete(grant);
        var first = chain.next();
        var retry = chain.next();
        var delete = chain.next();

        chain.execute(first);
        chain.execute(delete);
        chain.execute(retry);

        deleted.get(10, TimeUnit.SECONDS);
        var asserted = added.get(10, TimeUnit.SECONDS);
        assertTrue(asserted.added());
        assertEquals(ULong.valueOf(1), asserted.ts(), "the time of the assertion that was applied");
        assertFalse(oracle.check(grant), "the retry of the add must not undo the delete");
    }

    @Test
    public void aGrantBetweenTheAttemptsOfADeleteStands() throws Exception {
        oracle.add(grant).get(10, TimeUnit.SECONDS);

        chain.holding = true;
        var deleted = oracle.delete(grant);
        chain.viewChange();
        var regranted = oracle.add(grant);
        var first = chain.next();
        var retry = chain.next();
        var add = chain.next();

        chain.execute(first);
        chain.execute(add);
        chain.execute(retry);

        regranted.get(10, TimeUnit.SECONDS);
        deleted.get(10, TimeUnit.SECONDS);
        assertTrue(oracle.check(grant), "the retry of the delete must not revoke the new grant");
    }

    @Test
    public void theRetryingOverloadsKeepOneKeyAcrossAllAttempts() throws Exception {
        chain.holding = true;
        var added = oracle.add(grant, 2);
        // the mutator's two attempts, then the first one of the overload's next round
        chain.viewChange();
        chain.viewChange();
        var deleted = oracle.delete(grant);

        var first = chain.next();
        var second = chain.next();
        var third = chain.next();
        var delete = chain.next();
        chain.execute(first);
        chain.execute(delete);
        chain.execute(second);
        chain.execute(third);

        deleted.get(10, TimeUnit.SECONDS);
        assertTrue(added.get(10, TimeUnit.SECONDS).added());
        assertFalse(oracle.check(grant), "no later attempt of the add may undo the delete");
    }

    @Test
    public void aRetriedKeyEventDoesNotMoveTheKeyStateBack() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 1 });
        var local = new MemKERL(DigestAlgorithm.DEFAULT);
        var identifier = new StereotomyImpl(new MemKeyStore(), local, entropy).newIdentifier();
        identifier.rotate();
        identifier.rotate();
        List<KeyEvent> events = local.kerl(identifier.getIdentifier()).stream().map(e -> e.event()).toList();
        assertEquals(3, events.size());

        var kerl = new ShardedKERL(chain.machine.newConnection(), chain.mutator, TIMEOUT, DigestAlgorithm.DEFAULT);
        kerl.append(events.get(0));

        chain.holding = true;
        var rotation = callers.submit(() -> kerl.append(events.get(1)));
        var first = chain.next();
        chain.viewChange();
        var retry = chain.next();
        chain.execute(first);
        var later = callers.submit(() -> kerl.append(events.get(2)));
        chain.execute(chain.next());
        chain.execute(retry);

        assertEquals(ULong.valueOf(1), rotation.get(10, TimeUnit.SECONDS).getSequenceNumber());
        assertEquals(ULong.valueOf(2), later.get(10, TimeUnit.SECONDS).getSequenceNumber());
        assertEquals(ULong.valueOf(2), kerl.getKeyState(identifier.getIdentifier()).getSequenceNumber(),
                     "the current key state moved back");
    }

    /**
     * A session in front of one state machine. While holding, submissions wait for the test to execute them, in the order
     * it chooses, and {@link #viewChange()} cancels the ones in flight as CHOAM does at a reconfiguration.
     */
    private class HeldChain {
        private final SqlStateMachine                     machine;
        private final Session                             session;
        private final Mutator                             mutator;
        private final BlockingQueue<SubmittedTransaction> held   = new LinkedBlockingQueue<>();
        private volatile boolean                          holding;
        private       int                                 index;
        private       long                                view   = 1;

        private HeldChain() throws Exception {
            var origin = DigestAlgorithm.DEFAULT.getOrigin();
            machine = new SqlStateMachine("jdbc:h2:mem:held-" + UUID.randomUUID(), new Properties(),
                                          directory.toFile());
            machine.getExecutor()
                   .genesis(origin.prefix(0), CHOAM.toGenesisData(List.of(Domain.boostrapMigration(), Txn.newBuilder()
                                                                                                        .setIdempotency(
                                                                                                        Mutator.idempotencyConfig(
                                                                                                        0))
                                                                                                        .build())));
            machine.getExecutor().beginBlock(ULong.valueOf(1), origin.prefix(1));

            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 6, 6, 6 });
            var member = new ControlledIdentifierMember(
            new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier());
            var params = Parameters.newBuilder()
                                   .build(RuntimeParameters.newBuilder()
                                                           .setMember(member)
                                                           .setContext(new DynamicContextImpl<>(origin, 5, 0.01, 3))
                                                           .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                           .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                           .build());
            session = new Session(params, stx -> {
                if (holding) {
                    held.add(stx);
                } else {
                    execute(stx);
                }
                return SubmitResult.newBuilder().setResult(Result.PUBLISHED).build();
            }, scheduler);
            session.setView(viewBlock(view));
            mutator = machine.getMutator(session);
        }

        private DataSource dataSource() {
            return new DataSource() {
                @Override
                public Connection getConnection() {
                    return machine.newConnection();
                }

                @Override
                public Connection getConnection(String username, String password) {
                    return getConnection();
                }

                @Override
                public PrintWriter getLogWriter() {
                    return null;
                }

                @Override
                public int getLoginTimeout() {
                    return 0;
                }

                @Override
                public Logger getParentLogger() {
                    return Logger.getLogger(ShardedRetryTest.class.getName());
                }

                @Override
                public boolean isWrapperFor(Class<?> iface) {
                    return false;
                }

                @Override
                public void setLogWriter(PrintWriter out) {
                }

                @Override
                public void setLoginTimeout(int seconds) {
                }

                @Override
                public <T> T unwrap(Class<T> iface) {
                    return null;
                }
            };
        }

        private synchronized void execute(SubmittedTransaction stx) {
            // CHOAM hands the executor no future for a transaction the session has given up on
            var completion = stx.onCompletion().isDone() ? null : stx.onCompletion();
            machine.getExecutor()
                   .execute(index++, CHOAM.hashOf(stx.transaction(), DigestAlgorithm.DEFAULT), stx.transaction(),
                            completion);
        }

        private void executeNext() throws InterruptedException {
            execute(next());
        }

        private SubmittedTransaction next() throws InterruptedException {
            var stx = held.poll(10, TimeUnit.SECONDS);
            assertNotNull(stx, "no submission arrived");
            return stx;
        }

        private void viewChange() {
            session.setView(viewBlock(++view));
        }

        private HashedCertifiedBlock viewBlock(long height) {
            return new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder()
                                                                                   .setBlock(Block.newBuilder()
                                                                                                  .setHeader(
                                                                                                  Header.newBuilder()
                                                                                                        .setHeight(
                                                                                                        height)))
                                                                                   .build());
        }
    }
}
