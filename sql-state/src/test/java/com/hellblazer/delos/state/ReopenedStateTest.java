/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.TransactionExecutor.Executed;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.BlockChainStateHolder;
import com.hellblazer.delos.choam.support.CheckpointManagerImpl;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.MVBlockStore;
import com.hellblazer.delos.choam.support.StoredChain;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.state.proto.Txn;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A state machine opened on the database of another that was closed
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
        var genesis = new HashedCertifiedBlock(DIGEST, CertifiedBlock.newBuilder()
                                                                     .setBlock(Block.newBuilder()
                                                                                    .setHeader(Header.newBuilder()
                                                                                                     .setLastCheckpoint(-1)
                                                                                                     .setLastReconfig(-1))
                                                                                    .setGenesis(Genesis.newBuilder()
                                                                                                       .addAllInitialize(
                                                                                                       GENESIS)))
                                                                     .build());
        var state = open("a");
        state.getExecutor().genesis(genesis.hash, GENESIS);
        var before = rows(state);
        state.close();

        var reopened = open("a");
        try (var blocks = new MVStore.Builder().open()) {
            var store = new MVBlockStore(DIGEST, blocks);
            store.put(genesis);
            var chain = new BlockChainStateHolder(DIGEST, 10);
            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 6, 6, 6 });
            var member = new ControlledIdentifierMember(
            new StereotomyImpl(new MemKeyStore(), new MemKERL(DIGEST), entropy).newIdentifier());
            var params = Parameters.newBuilder()
                                   .build(Parameters.RuntimeParameters.newBuilder()
                                                                      .setMember(member)
                                                                      .setProcessor(reopened.getExecutor())
                                                                      .setRestorer(reopened.getBootstrapper())
                                                                      .build());
            assertTrue(new StoredChain(store, reopened.getExecutor(), new CheckpointManagerImpl(store, params), chain,
                                       DIGEST, () -> 1, DIGEST.getOrigin()).restore());
            assertEquals(genesis.hash, chain.getHead().hash);
        }
        assertEquals(before, rows(reopened));
    }

    @Test
    public void goesOnAsOneThatWasNotClosed() throws Exception {
        goesOn(false);
    }

    /** The database ends without closing, as when the process is killed after the transaction is on disk */
    @Disabled("H2 loses the part of a sequence it had reserved, so the next identity value is 33 and not 3. "
    + "The state of a member that was killed has to be built again from its chain")
    @Test
    public void goesOnAfterAKillAsOneThatWasNotClosed() throws Exception {
        goesOn(true);
    }

    private void goesOn(boolean crash) throws Exception {
        var closed = open("a");
        var other = open("b");
        for (var state : List.of(closed, other)) {
            genesis(state);
            block(state, 1);
        }
        if (crash) {
            try (var statement = closed.connection().createStatement()) {
                statement.execute("CHECKPOINT SYNC");
                statement.execute("SHUTDOWN IMMEDIATELY");
            }
        } else {
            closed.close();
        }
        var reopened = open("a");
        assertEquals(ULong.valueOf(1), reopened.getCurrentBlock().height());
        for (var state : List.of(reopened, other)) {
            block(state, 2);
        }

        assertEquals(rows(other), rows(reopened));
        assertEquals(3, rows(other).lines().count());
    }

    private void block(SqlStateMachine state, long height) {
        var hash = DIGEST.digest("block: " + height);
        state.getExecutor().beginBlock(ULong.valueOf(height), hash);
        execute(state, 0, "insert into t(id, at, x) values (" + height + ", current_timestamp, random_uuid())");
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
}
