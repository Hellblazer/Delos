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
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.delphinius.Oracle;
import com.hellblazer.delos.delphinius.Oracle.Assertion;
import com.hellblazer.delos.delphinius.FutureCheckRefusedException;
import com.hellblazer.delos.delphinius.PastCheckRefusedException;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.model.delphinius.ShardedOracle;
import com.hellblazer.delos.model.stereotomy.ShardedKERL;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.state.IdempotencyKey;
import com.hellblazer.delos.state.IdempotencyKeyConflictException;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.protobuf.AttachmentEventImpl;
import com.hellblazer.delos.state.Mutator;
import com.hellblazer.delos.state.SqlStateMachine;
import com.hellblazer.delos.state.proto.Txn;
import com.hellblazer.delos.stereotomy.KERL.EventWithAttachments;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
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
                                   () -> chain.machine.getCurrentBlock().height());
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
        var first = chain.next();
        chain.viewChange();
        var retry = chain.next();
        var deleted = oracle.delete(grant);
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
        var first = chain.next();
        chain.viewChange();
        var retry = chain.next();
        var regranted = oracle.add(grant);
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
        var first = chain.next();
        chain.viewChange();
        var second = chain.next();
        chain.viewChange();
        var third = chain.next();
        var deleted = oracle.delete(grant);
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
    public void aGrantHoldsFromTheBlockThatAppliesItUntilTheOneThatAppliesItsDeletion() throws Exception {
        chain.newBlock(5);
        chain.holding = true;
        var added = oracle.add(grant);
        var add = chain.next();
        chain.newBlock(8);
        assertFalse(oracle.check(grant, ULong.valueOf(5)));
        chain.newBlock(9);
        assertFalse(oracle.check(grant, ULong.valueOf(8)));
        chain.execute(add);
        assertEquals(ULong.valueOf(9), added.get(10, TimeUnit.SECONDS).ts());
        var deleted = oracle.delete(grant);
        var delete = chain.next();
        chain.newBlock(14);
        assertTrue(oracle.check(grant, ULong.valueOf(9)));
        chain.newBlock(15);
        assertTrue(oracle.check(grant, ULong.valueOf(14)));
        chain.execute(delete);
        assertEquals(ULong.valueOf(15), deleted.get(10, TimeUnit.SECONDS));
        chain.endBlock();

        assertFalse(oracle.check(grant, ULong.valueOf(5)), "the answer given before the grant was applied");
        assertFalse(oracle.check(grant, ULong.valueOf(8)), "the answer given before the grant was applied");
        assertTrue(oracle.check(grant, ULong.valueOf(9)));
        assertTrue(oracle.check(grant, ULong.valueOf(14)), "the answer given before the deletion was applied");
        assertFalse(oracle.check(grant, ULong.valueOf(15)));
    }

    @Test
    public void aCheckForTheTimeOfAnOwnWriteWaitsForItsBlock() throws Exception {
        chain.newBlock(7);
        var written = oracle.add(grant).get(10, TimeUnit.SECONDS).ts();
        var checked = callers.submit(() -> oracle.check(grant, written));
        assertThrows(TimeoutException.class, () -> checked.get(300, TimeUnit.MILLISECONDS), "its block has not ended");
        assertThrows(FutureCheckRefusedException.class, () -> oracle.check(grant, ULong.valueOf(8)));

        chain.endBlock();
        assertTrue(checked.get(10, TimeUnit.SECONDS));
    }

    @Test
    public void aCheckForATimeBeforeAMappingChangedIsRefused() throws Exception {
        var ns = Oracle.namespace("my-org");
        var user = ns.subject("alice", ns.relation("member"));
        var users = grant.subject();
        var throughMapping = user.assertion(grant.object());
        chain.newBlock(10);
        oracle.add(grant).get(10, TimeUnit.SECONDS);
        chain.newBlock(20);
        oracle.map(user, users).get(10, TimeUnit.SECONDS);
        chain.newBlock(30);
        chain.endBlock();

        assertThrows(FutureCheckRefusedException.class, () -> oracle.check(grant, ULong.valueOf(31)));
        assertThrows(PastCheckRefusedException.class, () -> oracle.check(throughMapping, ULong.valueOf(15)));
        assertTrue(oracle.check(throughMapping, ULong.valueOf(25)));
        assertTrue(oracle.check(grant, ULong.valueOf(15)), "a grant of its own needs no history");

        chain.newBlock(40);
        oracle.remove(user, users).get(10, TimeUnit.SECONDS);
        chain.newBlock(50);
        chain.endBlock();
        assertThrows(PastCheckRefusedException.class, () -> oracle.check(throughMapping, ULong.valueOf(35)));
        assertFalse(oracle.check(throughMapping, ULong.valueOf(45)));

        chain.newBlock(60);
        oracle.delete(users).get(10, TimeUnit.SECONDS);
        chain.newBlock(70);
        chain.endBlock();
        // the grant went with its subject
        assertThrows(PastCheckRefusedException.class, () -> oracle.check(grant, ULong.valueOf(55)));
        assertFalse(oracle.check(grant, ULong.valueOf(65)));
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

    @Test
    public void aWriteReturnsTheHeightThatAppliedIt() throws Exception {
        chain.newBlock(7);
        var ns = Oracle.namespace("other-org");

        assertEquals(ULong.valueOf(7), oracle.add(ns).get(10, TimeUnit.SECONDS));
    }

    @Test
    public void anAddRepeatedUnderTheCallersKeyReturnsTheFirstAnswer() throws Exception {
        var key = IdempotencyKey.random();
        var first = oracle.add(grant, key).get(10, TimeUnit.SECONDS);
        chain.newBlock(5);
        var again = oracle.add(grant, key).get(10, TimeUnit.SECONDS);
        var retried = oracle.add(grant, 2, key).get(10, TimeUnit.SECONDS);

        assertTrue(first.added());
        assertEquals(first, again);
        assertEquals(first, retried);
    }

    @Test
    public void aDeleteRepeatedUnderTheCallersKeyDoesNotRevokeALaterGrant() throws Exception {
        oracle.add(grant).get(10, TimeUnit.SECONDS);
        var key = IdempotencyKey.random();
        var first = oracle.delete(grant, key).get(10, TimeUnit.SECONDS);
        oracle.add(grant).get(10, TimeUnit.SECONDS);

        assertEquals(first, oracle.delete(grant, key).get(10, TimeUnit.SECONDS));
        assertTrue(oracle.check(grant));
    }

    @Test
    public void everyWriteTakesTheCallersKey() throws Exception {
        var ns = Oracle.namespace("other-org");
        var member = ns.relation("member");
        var view = ns.relation("View");
        var parentObject = ns.object("parent", view);
        var childObject = ns.object("child", view);
        var parentSubject = ns.subject("parent", member);
        var childSubject = ns.subject("child", member);

        var writes = new LinkedHashMap<String, Function<IdempotencyKey, CompletableFuture<ULong>>>();
        writes.put("add namespace", k -> oracle.add(ns, k));
        writes.put("add relation", k -> oracle.add(member, k));
        writes.put("add object", k -> oracle.add(parentObject, k));
        writes.put("add subject", k -> oracle.add(parentSubject, k));
        writes.put("map object", k -> oracle.map(parentObject, childObject, k));
        writes.put("map relation", k -> oracle.map(member, view, k));
        writes.put("map subject", k -> oracle.map(parentSubject, childSubject, k));
        writes.put("remove object", k -> oracle.remove(parentObject, childObject, k));
        writes.put("remove relation", k -> oracle.remove(member, view, k));
        writes.put("remove subject", k -> oracle.remove(parentSubject, childSubject, k));
        writes.put("delete object", k -> oracle.delete(parentObject, k));
        writes.put("delete subject", k -> oracle.delete(parentSubject, k));
        writes.put("delete relation", k -> oracle.delete(member, k));
        writes.put("delete namespace", k -> oracle.delete(ns, k));
        writes.put("add namespace with retries", k -> oracle.add(ns, 2, k));

        var height = 10L;
        for (var write : writes.entrySet()) {
            var key = IdempotencyKey.random();
            var applied = ULong.valueOf(++height);
            chain.newBlock(height);
            assertEquals(applied, write.getValue().apply(key).get(10, TimeUnit.SECONDS), write.getKey());
            chain.newBlock(++height);
            assertEquals(applied, write.getValue().apply(key).get(10, TimeUnit.SECONDS), write.getKey() + " again");
        }
    }

    @Test
    public void aCallersKeyNamesOneWrite() throws Exception {
        var key = IdempotencyKey.random();
        oracle.add(grant, key).get(10, TimeUnit.SECONDS);
        var other = Oracle.namespace("my-org").subject("Admins").assertion(grant.object());

        var failure = assertThrows(ExecutionException.class,
                                   () -> oracle.add(other, key).get(10, TimeUnit.SECONDS));
        assertInstanceOf(IdempotencyKeyConflictException.class, failure.getCause());

        var before = chain.submissions.get();
        var retried = assertThrows(ExecutionException.class,
                                   () -> oracle.add(other, 3, key).get(10, TimeUnit.SECONDS));
        assertInstanceOf(IdempotencyKeyConflictException.class, retried.getCause());
        assertEquals(before + 1, chain.submissions.get(), "a conflict is not retried");
    }

    @Test
    public void attachmentsAppendedWithKeyEventsAreStored() throws Exception {
        var identifier = events(1);
        var kerl = kerl();
        var event = identifier.getFirst();

        kerl.append(List.of(event), List.of(attachment(event, 1)));

        var stored = kerl.getAttachment(event.getCoordinates());
        assertEquals(Set.of(1), stored.endorsements().keySet());
        assertEquals(List.of(seal(1).toSealed()), stored.seals().stream().map(Seal::toSealed).toList());
    }

    @Test
    public void theKerlTakesTheCallersKey() throws Exception {
        var events = events(2);
        var kerl = kerl();
        var inception = events.get(0);

        var key = IdempotencyKey.random();
        var state = kerl.append(inception, key);
        chain.newBlock(5);
        assertEquals(state.getSequenceNumber(), kerl.append(inception, key).getSequenceNumber());
        assertConflict(() -> kerl.append(events.get(1), key));

        var attachments = IdempotencyKey.random();
        kerl.append(List.of(attachment(inception, 2)), attachments);
        kerl.append(List.of(attachment(inception, 2)), attachments);
        assertEquals(Set.of(2), kerl.getAttachment(inception.getCoordinates()).endorsements().keySet());
        assertConflict(() -> kerl.append(List.of(attachment(inception, 3)), attachments));

        var both = IdempotencyKey.random();
        var appended = kerl.append(List.of(events.get(1)), List.of(attachment(events.get(1), 4)), both);
        var again = kerl.append(List.of(events.get(1)), List.of(attachment(events.get(1), 4)), both);
        assertEquals(appended.getFirst().getSequenceNumber(), again.getFirst().getSequenceNumber());
        assertEquals(Set.of(4), kerl.getAttachment(events.get(1).getCoordinates()).endorsements().keySet());
    }

    @Test
    public void anAttachmentAppendReturnsWhenItIsCommitted() throws Exception {
        var event = events(1).getFirst();
        var kerl = kerl();
        kerl.append(event);

        chain.holding = true;
        var appended = callers.submit(() -> kerl.append(List.of(attachment(event, 1))));
        var submission = chain.next();
        assertThrows(TimeoutException.class, () -> appended.get(1, TimeUnit.SECONDS), "returned before the commit");
        chain.execute(submission);

        appended.get(10, TimeUnit.SECONDS);
        assertEquals(Set.of(1), kerl.getAttachment(event.getCoordinates()).endorsements().keySet());
    }

    @Test
    public void theKerlStoresEventsUnderItsOwnDigestAlgorithm() throws Exception {
        var algorithm = DigestAlgorithm.SHA3_256;
        var events = events(3, algorithm);
        var kerl = new ShardedKERL(chain.machine.newConnection(), chain.mutator, TIMEOUT, algorithm);

        kerl.append(events.get(0));
        kerl.append(List.of(events.get(1), events.get(2)), List.of());

        for (var event : events) {
            var digest = event.hash(algorithm);
            assertNotNull(kerl.getKeyEvent(digest), "not stored under " + algorithm + ": " + event.getIlk());
            assertNotNull(kerl.getKeyEvent(event.getCoordinates()), "not found by its coordinates: " + event.getIlk());
        }
    }

    @Test
    public void aJoiningMembersKerlIsStoredUnderTheGroupsAlgorithmWithItsAttachments() throws Exception {
        var algorithm = DigestAlgorithm.SHA3_256;
        var events = events(2, algorithm);
        var kerl = new ShardedKERL(chain.machine.newConnection(), chain.mutator, TIMEOUT, algorithm);

        for (var event : events) {
            var join = new EventWithAttachments(event, attachment(event, 1).attachments()).toKeyEvente();
            chain.session.submit(Domain.appendTransaction(join, chain.mutator, algorithm), TIMEOUT)
                         .get(10, TimeUnit.SECONDS);
        }

        for (var event : events) {
            assertNotNull(kerl.getKeyEvent(event.hash(algorithm)), "not stored: " + event.getIlk());
            assertEquals(Set.of(1), kerl.getAttachment(event.getCoordinates()).endorsements().keySet());
        }
    }

    private static void assertConflict(Executable append) {
        Throwable thrown = assertThrows(RuntimeException.class, append);
        while (thrown != null && !(thrown instanceof IdempotencyKeyConflictException)) {
            thrown = thrown.getCause();
        }
        assertNotNull(thrown, "expected the key to be refused for another write");
    }

    private ShardedKERL kerl() {
        return new ShardedKERL(chain.machine.newConnection(), chain.mutator, TIMEOUT, DigestAlgorithm.DEFAULT);
    }

    private List<KeyEvent> events(int n) throws Exception {
        return events(n, DigestAlgorithm.DEFAULT);
    }

    // The first n key events of one identifier
    private List<KeyEvent> events(int n, DigestAlgorithm algorithm) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 1 });
        var local = new MemKERL(algorithm);
        var identifier = new StereotomyImpl(new MemKeyStore(), local, entropy).newIdentifier();
        for (int i = 1; i < n; i++) {
            identifier.rotate();
        }
        return local.kerl(identifier.getIdentifier()).stream().map(e -> e.event()).toList();
    }

    private Seal seal(int n) {
        return Seal.DigestSeal.construct(DigestAlgorithm.DEFAULT.digest(new byte[] { (byte) n }));
    }

    private AttachmentEvent attachment(KeyEvent event, int witness) {
        var signature = JohnHancock.nullSignature(SignatureAlgorithm.DEFAULT);
        return new AttachmentEventImpl(com.hellblazer.delos.stereotomy.event.proto.AttachmentEvent.newBuilder()
                                                                                                 .setCoordinates(
                                                                                                 event.getCoordinates()
                                                                                                      .toEventCoords())
                                                                                                 .setAttachment(
                                                                                                 com.hellblazer.delos.stereotomy.event.proto.Attachment.newBuilder()
                                                                                                                                                       .addSeals(
                                                                                                                                                       seal(witness).toSealed())
                                                                                                                                                       .putEndorsements(
                                                                                                                                                       witness,
                                                                                                                                                       signature.toSig()))
                                                                                                 .build());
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
        private final AtomicInteger                       submissions = new AtomicInteger();
        private       long                                height; // of the block that is executing, 0 if none is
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
            newBlock(1);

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
                submissions.incrementAndGet();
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

        private synchronized void endBlock() {
            machine.getExecutor().endBlock(ULong.valueOf(height), hashOf(height));
            height = 0;
        }

        private Digest hashOf(long height) {
            return DigestAlgorithm.DEFAULT.getOrigin().prefix(height);
        }

        // Later submissions execute in the block of this height
        private synchronized void newBlock(long next) {
            if (height != 0) {
                endBlock();
            }
            height = next;
            index = 0;
            machine.getExecutor().beginBlock(ULong.valueOf(height), hashOf(height));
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
