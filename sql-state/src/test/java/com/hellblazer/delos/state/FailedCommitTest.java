/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.state.proto.Txn;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A database that does not commit lacks what the other members have. Its state machine executes nothing more, and the
 * sender is not told of a success.
 *
 * @author hal.hildebrand
 */
public class FailedCommitTest {
    private static final DigestAlgorithm DIGEST = DigestAlgorithm.DEFAULT;

    @TempDir
    private File            directory;
    private SqlStateMachine state;

    @BeforeEach
    public void before() {
        state = open();
        state.getExecutor().genesis(DIGEST.getOrigin(), List.of(transaction("create table t (id int primary key)")));
        state.getExecutor().beginBlock(ULong.valueOf(1), DIGEST.getLast());
        assertDoesNotThrow(() -> execute(0, "insert into t values (1)").get());
    }

    @Test
    public void aFailedCommitIsSeen() throws Exception {
        // before the genesis there are no events to publish, so nothing but the commit can fail
        var empty = new SqlStateMachine(DIGEST.getOrigin(),
                                        "jdbc:h2:file:" + new File(directory, "b").getAbsolutePath(),
                                        new Properties(), new File(directory, "checkpoints"));
        try (var statement = empty.connection().createStatement()) {
            statement.execute("create table t (id int primary key)");
            statement.execute("insert into t values (1)");
        }
        // the row is not committed yet
        empty.getSession().getDatabase().shutdownImmediately();

        assertThrows(IllegalStateException.class, empty::commit);
    }

    @Test
    public void executesNothingAfterAFailure() {
        breakOff();
        var completion = new CompletableFuture<Object>();
        assertThrows(IllegalStateException.class, () -> state.getExecutor()
                                                             .execute(1, DIGEST.getOrigin(),
                                                                      transaction("insert into t values (2)"),
                                                                      completion));

        assertTrue(completion.isCompletedExceptionally());
        assertThrows(IllegalStateException.class,
                     () -> state.getExecutor().endBlock(ULong.valueOf(1), DIGEST.getLast()));
        assertThrows(IllegalStateException.class,
                     () -> state.getExecutor().beginBlock(ULong.valueOf(2), DIGEST.getOrigin()));
        assertNull(state.getCurrentBlock(), "the block did not end");
    }

    /** What is on disk may be a part of the block, so the chain is executed again */
    @Test
    public void theStateIsNotGoneOnWithAfterwards() {
        breakOff();
        assertThrows(IllegalStateException.class,
                     () -> state.getExecutor().execute(1, DIGEST.getOrigin(), transaction("insert into t values (2)"),
                                                       null));
        state.close();

        assertNull(open().getExecutor().lastExecuted());
    }

    /** The letter i has another capital in Turkish, and the names of functions are compared in capitals */
    @Test
    public void functionsAreRefusedInEveryLanguage() {
        var before = Locale.getDefault();
        Locale.setDefault(Locale.of("tr", "TR"));
        try {
            assertThrows(SQLException.class, () -> FunctionWhitelist.validate("select random_uuid()"));
            assertThrows(SQLException.class, () -> FunctionWhitelist.validate("select current_timestamp"));
            assertDoesNotThrow(() -> FunctionWhitelist.validate("select min(id) from t"));
        } finally {
            Locale.setDefault(before);
        }
    }

    /** The database ends under the state machine, as when its disk fails */
    private void breakOff() {
        state.getSession().getDatabase().shutdownImmediately();
    }

    private CompletableFuture<Object> execute(int index, String sql) {
        var completion = new CompletableFuture<Object>();
        state.getExecutor().execute(index, DIGEST.getOrigin(), transaction(sql), completion);
        return completion;
    }

    private SqlStateMachine open() {
        return new SqlStateMachine(DIGEST.getOrigin(), "jdbc:h2:file:" + new File(directory, "a").getAbsolutePath(),
                                   new Properties(), new File(directory, "checkpoints"));
    }

    private Transaction transaction(String sql) {
        return Transaction.newBuilder()
                          .setContent(Txn.newBuilder().setBatch(Mutator.batch(sql)).build().toByteString())
                          .build();
    }
}
