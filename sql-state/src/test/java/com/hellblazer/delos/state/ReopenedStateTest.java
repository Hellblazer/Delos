/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.TransactionExecutor.Executed;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.BlockBuilders;
import com.hellblazer.delos.choam.support.BlockChainStateHolder;
import com.hellblazer.delos.choam.support.CheckpointManagerImpl;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.MVBlockStore;
import com.hellblazer.delos.choam.support.StoredChain;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.state.proto.Txn;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A state machine opened on the database of another
 */
public class ReopenedStateTest {
    private static final DigestAlgorithm   DIGEST  = DigestAlgorithm.DEFAULT;
    private static final List<Transaction> GENESIS = List.of(
    transaction("create table t (id int primary key, at timestamp with time zone, x uuid, n int generated always as identity)",
                "insert into t(id, at, x) values (0, current_timestamp, random_uuid())"));

    @TempDir
    private File directory;

    @Test
    public void aFailedTransactionIsExecuted() throws Exception {
        var state = open("a");
        genesis(state);
        state.getExecutor().beginBlock(ULong.valueOf(1), DIGEST.getLast());
        execute(state, 0, "insert into missing values (1)");
        state.getExecutor().endBlock(ULong.valueOf(1), DIGEST.getLast());
        state.close();

        assertEquals(new Executed(ULong.valueOf(1), DIGEST.getLast(), 0), open("a").getExecutor().lastExecuted());
    }

    @Test
    public void aNewDatabaseHasNoState() throws Exception {
        assertNull(open("a").getExecutor().lastExecuted());
    }

    @Test
    public void anInvalidTransactionIsExecuted() throws Exception {
        var state = open("a");
        genesis(state);
        state.getExecutor().beginBlock(ULong.valueOf(1), DIGEST.getLast());
        state.getExecutor()
             .execute(0, DIGEST.getOrigin(),
                      Transaction.newBuilder().setContent(com.google.protobuf.ByteString.copyFromUtf8("junk")).build(),
                      null);

        assertEquals(new Executed(ULong.valueOf(1), DIGEST.getLast(), 0), state.getExecutor().lastExecuted());
    }

    @Test
    public void aSecondGenesisIsRefused() throws Exception {
        var state = open("a");
        genesis(state);
        state.close();

        var reopened = open("a");
        assertThrows(IllegalStateException.class,
                     () -> reopened.getExecutor().genesis(DIGEST.getOrigin(), List.of()));
        assertEquals(new Executed(ULong.valueOf(0), DIGEST.getOrigin(), 0), reopened.getExecutor().lastExecuted());
    }

    /** A member that has no checkpoint yet starts again from its genesis block, which its database already has */
    @Test
    public void beforeTheFirstCheckpointTheGenesisIsNotExecutedAgain() throws Exception {
        try (var chain = new Chain()) {
            var state = open("a");
            chain.genesis(state);
            var before = rows(state);
            state.close();

            var reopened = open("a");
            assertEquals(chain.genesis.hash, chain.restore(reopened).getHead().hash);
            assertEquals(before, rows(reopened));
        }
    }

    @Test
    public void goesOnAsOneThatWasNotClosed() throws Exception {
        goesOn(false);
    }

    /** The database ends without closing, as when the process is killed after the transaction is on disk */
    @Test
    public void goesOnAfterAKillAsOneThatWasNotClosed() throws Exception {
        goesOn(true);
    }

    /** The state after a checkpoint is built from the checkpoint, the blocks before it are gone */
    @Test
    public void goesOnAfterAKillFromACheckpoint() throws Exception {
        try (var chain = new Chain()) {
            var killed = open("a");
            var other = open("b");
            chain.genesis(killed, other);
            chain.executions(List.of(killed, other), insert(1));
            chain.executions(List.of(killed, other), insert(2));
            chain.checkpoint(List.of(killed, other));
            chain.executions(List.of(killed, other), insert(4));
            kill(killed);
            chain.store.remove(ULong.valueOf(1));
            chain.store.remove(ULong.valueOf(2));

            var reopened = open("a");
            chain.restore(reopened);
            assertEquals(ULong.valueOf(4), reopened.getCurrentBlock().height());
            chain.executions(List.of(reopened, other), insert(5));

            assertEquals(rows(other), rows(reopened));
            assertEquals(5, rows(other).lines().count());
        }
    }

    @Test
    public void goesOnAfterAKillInTheMiddleOfABlock() throws Exception {
        try (var chain = new Chain()) {
            var killed = open("a");
            var other = open("b");
            chain.genesis(killed, other);
            chain.executions(List.of(killed, other), insert(1));
            var block = chain.add(insert(2), insert(3));
            chain.apply(other, block);
            killed.getExecutor().beginBlock(block.height(), block.hash);
            execute(killed, 0, insert(2));
            kill(killed);

            var reopened = open("a");
            chain.restore(reopened);
            chain.executions(List.of(reopened, other), insert(4));

            assertEquals(rows(other), rows(reopened));
            assertEquals(5, rows(other).lines().count());
        }
    }

    /** A block that did not end is not all of the state, also when the database was closed */
    @Test
    public void aStateClosedInTheMiddleOfABlockIsBuiltAgain() throws Exception {
        var state = open("a");
        genesis(state);
        state.getExecutor().beginBlock(ULong.valueOf(1), DIGEST.getLast());
        execute(state, 0, insert(1));
        state.close();

        assertEquals(StoredChain.REBUILD, open("a").getExecutor().lastExecuted().transaction());
    }

    @Test
    public void anOrderlyStopResumesWithoutBuildingAgain() throws Exception {
        try (var chain = new Chain()) {
            var state = open("a");
            chain.genesis(state);
            var block = chain.executions(List.of(state), insert(1));
            var before = rows(state);
            state.close();

            var reopened = open("a");
            assertEquals(new Executed(ULong.valueOf(1), block.hash, 0), reopened.getExecutor().lastExecuted());
            chain.restore(reopened);

            assertEquals(before, rows(reopened));
            assertEquals(List.of(), setAside("a"));
        }
    }

    /** The mark of a clean close is there from a close to the next open */
    @Test
    public void theMarkOfACleanClose() throws Exception {
        var mark = new File(directory, "a.clean");
        var state = open("a");
        assertFalse(mark.exists());
        genesis(state);
        assertFalse(mark.exists());
        state.close();
        assertTrue(mark.exists());
        state.close();
        assertTrue(mark.exists());

        var reopened = open("a");
        assertFalse(mark.exists());
        reopened.close();
        assertTrue(mark.exists());
    }

    @Test
    public void aStateThatWasNotClosedIsToBeBuiltAgain() throws Exception {
        var state = open("a");
        genesis(state);
        block(state, 1);
        kill(state);

        var reopened = open("a");
        assertNull(reopened.getCurrentBlock());
        assertEquals(new Executed(ULong.valueOf(1), DIGEST.digest("block: 1"), StoredChain.REBUILD),
                     reopened.getExecutor().lastExecuted());
        // closing it does not make it one that was closed cleanly
        reopened.close();

        assertFalse(new File(directory, "a.clean").exists());
        assertEquals(StoredChain.REBUILD, open("a").getExecutor().lastExecuted().transaction());
        assertEquals(List.of(), setAside("a"));
    }

    /** The state that was not closed is kept, under another name, when the chain is executed again */
    @Test
    public void theStateThatWasNotClosedIsSetAside() throws Exception {
        try (var chain = new Chain()) {
            var state = open("a");
            chain.genesis(state);
            chain.executions(List.of(state), insert(1));
            var before = rows(state);
            kill(state);

            var reopened = open("a");
            chain.restore(reopened);

            var aside = setAside("a");
            assertEquals(1, aside.size(), aside.toString());
            var name = aside.getFirst().substring(0, aside.getFirst().length() - ".mv.db".length());
            var old = open(name);
            assertEquals(before, rows(old));
            // the state that was built again is closed like any other
            reopened.close();
            assertEquals(ULong.valueOf(1), open("a").getCurrentBlock().height());
        }
    }

    @Test
    public void aStateTheStoreCannotBuildAgainIsRefusedAndKept() throws Exception {
        try (var chain = new Chain(); var empty = new Chain(); var gap = new Chain()) {
            var state = open("a");
            chain.genesis(state);
            chain.executions(List.of(state), insert(1));
            var before = rows(state);
            kill(state);

            // the genesis of the same chain, and blocks with one missing between them
            gap.store.put(chain.genesis);
            gap.genesis = gap.head = chain.genesis;
            gap.add(insert(2));
            gap.add(insert(3));
            gap.add(insert(4));
            gap.store.remove(ULong.valueOf(2));

            for (var unable : List.of(empty, gap)) {
                var reopened = open("a");
                assertThrows(IllegalStateException.class, () -> unable.restore(reopened));
                assertEquals(before, rows(reopened));
                reopened.close();
                assertEquals(List.of(), setAside("a"));
            }

            var reopened = open("a");
            chain.restore(reopened);
            assertEquals(before, rows(reopened));
        }
    }

    @Test
    public void aMutatorMadeBeforeTheStateIsBuiltAgainStillServes() throws Exception {
        try (var chain = new Chain()) {
            var state = open("a");
            chain.genesis(state);
            kill(state);

            var reopened = open("a");
            var mutator = reopened.getMutator(null);
            chain.restore(reopened);

            // a large value is made in the database of the session
            assertDoesNotThrow(() -> mutator.call("call x(?)", new ByteArrayInputStream(new byte[100_000])));
        }
    }

    @Test
    public void aMemoryDatabaseHasNoMark() throws Exception {
        var url = "jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID());
        var checkpoints = new File(directory, "checkpoints");
        var state = new SqlStateMachine(DIGEST.getOrigin(), url, new Properties(), checkpoints);
        genesis(state);
        block(state, 1);
        state.close();

        var reopened = new SqlStateMachine(DIGEST.getOrigin(), url, new Properties(), checkpoints);
        assertEquals(new Executed(ULong.valueOf(1), DIGEST.digest("block: 1"), 0),
                     reopened.getExecutor().lastExecuted());
        assertArrayEquals(new String[] { "checkpoints" }, directory.list());
    }

    private void goesOn(boolean crash) throws Exception {
        try (var chain = new Chain()) {
            var closed = open("a");
            var other = open("b");
            chain.genesis(closed, other);
            chain.executions(List.of(closed, other), insert(1));
            if (crash) {
                kill(closed);
            } else {
                closed.close();
            }
            var reopened = open("a");
            chain.restore(reopened);
            assertEquals(ULong.valueOf(1), reopened.getCurrentBlock().height());
            chain.executions(List.of(reopened, other), insert(2));

            assertEquals(rows(other), rows(reopened));
            assertEquals(3, rows(other).lines().count());
        }
    }

    /** As a process that is killed after what it committed is on disk */
    private void kill(SqlStateMachine state) throws SQLException {
        try (var statement = state.connection().createStatement()) {
            statement.execute("CHECKPOINT SYNC");
            statement.execute("SHUTDOWN IMMEDIATELY");
        }
    }

    private List<String> setAside(String name) {
        return Arrays.stream(directory.list()).filter(f -> f.startsWith(name + ".unclean-")).sorted().toList();
    }

    private String insert(long id) {
        return "insert into t(id, at, x) values (" + id + ", current_timestamp, random_uuid())";
    }

    private void block(SqlStateMachine state, long height) {
        var hash = DIGEST.digest("block: " + height);
        state.getExecutor().beginBlock(ULong.valueOf(height), hash);
        execute(state, 0, insert(height));
        state.getExecutor().endBlock(ULong.valueOf(height), hash);
    }

    private void execute(SqlStateMachine state, int index, String sql) {
        state.getExecutor().execute(index, DIGEST.getOrigin(), transaction(sql), null);
    }

    private void genesis(SqlStateMachine state) {
        state.getExecutor().genesis(DIGEST.getOrigin(), GENESIS);
    }

    private SqlStateMachine open(String name) {
        return new SqlStateMachine(DIGEST.getOrigin(), "jdbc:h2:file:" + new File(directory, name).getAbsolutePath(),
                                   new Properties(), new File(directory, "checkpoints"));
    }

    private String rows(SqlStateMachine state) throws SQLException {
        var rows = new StringBuilder();
        try (var connection = state.newConnection(); var statement = connection.createStatement();
             var result = statement.executeQuery("select * from t order by id")) {
            while (result.next()) {
                rows.append(result.getString(1))
                    .append(' ')
                    .append(result.getString(2))
                    .append(' ')
                    .append(result.getString(3))
                    .append(' ')
                    .append(result.getString(4))
                    .append('\n');
            }
        }
        return rows.toString();
    }

    private static Transaction transaction(String... sql) {
        return Transaction.newBuilder()
                          .setContent(Txn.newBuilder().setBatch(Mutator.batch(sql)).build().toByteString())
                          .build();
    }

    /** The blocks of a member, as its block store has them. The committee has one seat */
    private class Chain implements AutoCloseable {
        private final KeyPair              key    = SignatureAlgorithm.ED_25519.generateKeyPair();
        private final MVStore              blocks = new MVStore.Builder().open();
        private final MVBlockStore         store  = new MVBlockStore(DIGEST, blocks);
        private       HashedCertifiedBlock checkpoint;
        private       HashedCertifiedBlock genesis;
        private       HashedCertifiedBlock head;

        @Override
        public void close() {
            blocks.close();
        }

        // store the next block, with a transaction for each of the statements
        private HashedCertifiedBlock add(String... statements) {
            var body = Executions.newBuilder();
            for (var statement : statements) {
                body.addExecutions(transaction(statement));
            }
            return add(Block.newBuilder().setExecutions(body));
        }

        private HashedCertifiedBlock add(Block.Builder body) {
            var previous = checkpoint == null ? genesis : checkpoint;
            var header = Header.newBuilder()
                               .setHeight(head.height().longValue() + 1)
                               .setPrevious(head.hash.toDigeste())
                               .setLastCheckpoint(previous.height().longValue())
                               .setLastCheckpointHash(previous.hash.toDigeste())
                               .setLastReconfig(0)
                               .setLastReconfigHash(genesis.hash.toDigeste());
            head = certified(body.setHeader(header));
            store.put(head);
            return head;
        }

        private void apply(SqlStateMachine state, HashedCertifiedBlock block) {
            var executor = state.getExecutor();
            executor.beginBlock(block.height(), block.hash);
            var transactions = block.block.getExecutions().getExecutionsList();
            for (int i = 0; i < transactions.size(); i++) {
                executor.execute(i, BlockBuilders.hashOf(transactions.get(i), DIGEST), transactions.get(i), null);
            }
            executor.endBlock(block.height(), block.hash);
        }

        private HashedCertifiedBlock certified(Block.Builder block) {
            block.getHeaderBuilder().setBodyHash(HashedBlock.hashBody(block.build(), DIGEST).toDigeste());
            var signature = new SignerImpl(key.getPrivate(), ULong.MIN).sign(block.getHeader().toByteString());
            return new HashedCertifiedBlock(DIGEST, CertifiedBlock.newBuilder()
                                                                  .setBlock(block)
                                                                  .addCertifications(Certification.newBuilder()
                                                                                                  .setId(
                                                                                                  DIGEST.getOrigin()
                                                                                                        .toDigeste())
                                                                                                  .setSignature(
                                                                                                  signature.toSig()))
                                                                  .build());
        }

        // a checkpoint of the state of the first of the members
        private void checkpoint(List<SqlStateMachine> members) {
            var state = members.getFirst().getCheckpointer().apply(head.height());
            var previous = checkpoint == null ? genesis : checkpoint;
            var body = BlockBuilders.checkpoint(DIGEST, state, 4096, previous.hash, 2, DIGEST.getOrigin());
            var block = add(Block.newBuilder().setCheckpoint(body));
            store.putCheckpoint(block.height(), state, body);
            checkpoint = block;
            members.forEach(member -> apply(member, block));
        }

        private HashedCertifiedBlock executions(List<SqlStateMachine> members, String... statements) {
            var block = add(statements);
            members.forEach(member -> apply(member, block));
            return block;
        }

        private void genesis(SqlStateMachine... members) {
            var seat = ViewMember.newBuilder().setId(DIGEST.getOrigin().toDigeste()).setConsensusKey(bs(key.getPublic()));
            var view = Reconfigure.newBuilder()
                                  .addJoins(Join.newBuilder().setMember(SignedViewMember.newBuilder().setVm(seat)));
            genesis = head = certified(Block.newBuilder()
                                            .setHeader(
                                            Header.newBuilder().setLastCheckpoint(0).setLastReconfig(0))
                                            .setGenesis(Genesis.newBuilder()
                                                               .setInitialView(view)
                                                               .addAllInitialize(GENESIS)));
            store.put(genesis);
            for (var member : members) {
                member.getExecutor().genesis(genesis.hash, GENESIS);
                member.getExecutor().endBlock(genesis.height(), genesis.hash);
            }
        }

        // what CHOAM does when it starts
        private BlockChainStateHolder restore(SqlStateMachine state) throws Exception {
            var chain = new BlockChainStateHolder(DIGEST, 10);
            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 6, 6, 6 });
            var member = new ControlledIdentifierMember(
            new StereotomyImpl(new MemKeyStore(), new MemKERL(DIGEST), entropy).newIdentifier());
            var params = Parameters.newBuilder()
                                   .build(Parameters.RuntimeParameters.newBuilder()
                                                                      .setMember(member)
                                                                      .setProcessor(state.getExecutor())
                                                                      .setRestorer(state.getBootstrapper())
                                                                      .build());
            var stored = new StoredChain(store, state.getExecutor(), new CheckpointManagerImpl(store, params), chain,
                                         DIGEST, DIGEST.getOrigin());
            assertTrue(stored.restore());
            return chain;
        }
    }
}
