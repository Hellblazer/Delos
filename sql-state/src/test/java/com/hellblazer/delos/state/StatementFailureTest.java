/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0
 * For full license text, see the LICENSE file in the repo root or https://www.gnu.org/licenses/agpl-3.0.html
 */
package com.hellblazer.delos.state;

import com.google.protobuf.Message;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.state.proto.Batch;
import com.hellblazer.delos.state.proto.BatchedTransaction;
import com.hellblazer.delos.state.proto.EXECUTION;
import com.hellblazer.delos.state.proto.Statement;
import com.hellblazer.delos.state.proto.Txn;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.sql.BatchUpdateException;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A statement that fails fails its transaction, and the failure says what kind it is
 *
 * @author hal.hildebrand
 */
public class StatementFailureTest {

    private SqlStateMachine machine;

    @BeforeEach
    public void before() throws SQLException {
        machine = new SqlStateMachine("jdbc:h2:mem:failure-" + UUID.randomUUID(), new Properties(),
                                      new File("target/chkpoints"));
        machine.getExecutor().genesis(DigestAlgorithm.DEFAULT.getLast(), Collections.emptyList());
        try (var statement = machine.connection().createStatement()) {
            statement.execute("create schema app");
            statement.execute("create table app.items (id int primary key, name varchar(50))");
            // one of two values, so asking for two more fails with H2's "general" class of error
            statement.execute("create sequence app.spent maxvalue 2 no cycle");
            statement.executeQuery("select next value for app.spent").close();
            statement.executeQuery("select next value for app.spent").close();
            statement.execute("insert into app.items values (1, 'first'), (2, 'second')");
        }
        machine.commit();
    }

    @Test
    public void aStatementThatFailsFailsTheTransaction() {
        var failure = failureOf(submit(query("select next value for app.spent")));

        assertInstanceOf(SQLException.class, failure);
    }

    @Test
    public void aFailedStatementRollsBackItsBatch() {
        var failure = failureOf(submit(Mutator.batch(Mutator.batch("insert into app.items values (7, 'seven')"),
                                                     query("select next value for app.spent"))));

        assertEquals("Exception in 1", failure.getMessage());
        assertEquals("first,second", names());
    }

    @Test
    public void aStatementExecutedTheWrongWayFails() {
        // asked for as a query, an insert does not run: the caller has to hear of it
        var failure = failureOf(submit(query("insert into app.items values (7, 'seven')")));

        assertInstanceOf(SQLException.class, failure);
        assertEquals("first,second", names());
    }

    @Test
    public void theFailureCarriesItsTypeAndSqlState() {
        var failure = failureOf(submit(update("insert into app.items values (1, 'again')")));

        var sql = assertInstanceOf(SQLIntegrityConstraintViolationException.class, failure);
        assertEquals("23505", sql.getSQLState());
        assertEquals(23505, sql.getErrorCode());
    }

    @Test
    public void theFailureInABatchCarriesItsTypeAndSqlState() {
        var failure = failureOf(submit(Mutator.batch(Mutator.batch("insert into app.items values (7, 'seven')"),
                                                     update("insert into app.items values (1, 'again')"))));

        var sql = assertInstanceOf(SQLIntegrityConstraintViolationException.class, failure.getCause());
        assertEquals("23505", sql.getSQLState());
    }

    @Test
    public void aFailureOfABatchOfStatementsCarriesItsSqlState() {
        var failure = failureOf(submit(
        Mutator.batch("insert into app.items values (7, 'seven')", "insert into app.items values (1, 'again')")));

        var sql = assertInstanceOf(BatchUpdateException.class, failure);
        assertEquals("23505", sql.getSQLState());
        assertEquals("[1, -3]", Arrays.toString(sql.getUpdateCounts()));
        assertEquals("first,second", names());
    }

    private Throwable failureOf(CompletableFuture<Object> completion) {
        var thrown = assertThrows(ExecutionException.class, () -> completion.get(10, TimeUnit.SECONDS));
        return thrown.getCause();
    }

    private String names() {
        try (var statement = machine.newConnection().createStatement();
             var rows = statement.executeQuery("select name from app.items order by id")) {
            var names = new StringBuilder();
            while (rows.next()) {
                names.append(names.isEmpty() ? "" : ",").append(rows.getString(1));
            }
            return names.toString();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private CompletableFuture<Object> submit(Message content) {
        var txn = Txn.newBuilder();
        switch (content) {
        case Statement statement -> txn.setStatement(statement);
        case Batch batch -> txn.setBatch(batch);
        case BatchedTransaction batched -> txn.setBatched(batched);
        default -> throw new IllegalArgumentException(content.getClass().getName());
        }
        var completion = new CompletableFuture<>();
        machine.getExecutor()
               .execute(0, Digest.NONE,
                        Transaction.newBuilder().setContent(txn.build().toByteString()).build(), completion);
        return completion;
    }

    private Statement query(String sql) {
        return Statement.newBuilder().setSql(sql).setExecution(EXECUTION.QUERY).build();
    }

    private Statement update(String sql) {
        return Statement.newBuilder().setSql(sql).setExecution(EXECUTION.UPDATE).build();
    }
}
