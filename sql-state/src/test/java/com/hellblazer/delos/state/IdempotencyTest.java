/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.Checkpoint;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.CheckpointState;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.state.SqlStateMachine.CallResult;
import com.hellblazer.delos.state.proto.*;
import org.h2.api.Trigger;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.JDBCType;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Idempotency keys, at the state machine: what is applied, what is recorded and for how long.
 *
 * @author hal.hildebrand
 */
public class IdempotencyTest {

    private static final long DEFAULT_RETENTION = 10_000;

    @TempDir
    Path directory;

    private final List<SqlStateMachine> machines = new ArrayList<>();

    private SqlStateMachine machine;
    private Mutator         mutator;
    private int             index;

    @BeforeEach
    public void before() throws Exception {
        machine = newMachine();
        machine.getExecutor().genesis(DigestAlgorithm.DEFAULT.getLast(), SenderSqlTest.CODE_ALLOWED);
        mutator = new Mutator(null, machine.getSession());
        newBlock(1);
        succeed(txn(Mutator.batch("create schema s", "create table s.log(v varchar(20))",
                                  "create table s.t(id int primary key, v int)", "insert into s.t values (1, 0)",
                                  "create alias s.negate for '" + IdempotencyTest.class.getName() + ".negate'")));
    }

    @AfterEach
    public void after() {
        machines.forEach(SqlStateMachine::close);
        machines.clear();
    }

    @Test
    public void keysAreIgnoredUntilEnabled() throws Exception {
        var key = key("a");
        succeed(keyed(log("a"), key));
        succeed(keyed(log("a"), key));
        assertEquals(List.of("a", "a"), logged());
        assertEquals(0, internalTables("IDEMPOTENCY%"), "a disabled state machine must look like one without keys");
    }

    @Test
    public void theSameKeyIsAppliedOnce() throws Exception {
        enable(0);
        var increment = keyed(Mutator.batch("update s.t set v = v + 1"), key("a"));
        assertArrayEquals(new int[] { 1 }, (int[]) succeed(increment));

        var duplicate = alreadyApplied(increment);

        assertEquals(1, value());
        assertEquals(key("a"), duplicate.key());
        assertTrue(duplicate.hasResult());
        assertArrayEquals(new int[] { 1 }, (int[]) duplicate.result());
    }

    @Test
    public void aDuplicateCallbackCannotBlockTheNextTransaction() throws Exception {
        enable(0);
        var first = keyed(log("first"), key("a"));
        succeed(first);

        var duplicate = new CompletableFuture<Object>();
        var entered = new CountDownLatch(1);
        var release = new CompletableFuture<Void>();
        var callback = duplicate.handle((result, failure) -> {
            entered.countDown();
            release.join();
            return failure;
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var block = executor.submit(() -> {
                newBlock(2);
                apply(first, duplicate);
                assertTrue(entered.await(10, TimeUnit.SECONDS), "duplicate callback never ran");
                return succeed(txn(log("next")));
            });
            try {
                block.get(10, TimeUnit.SECONDS);
                assertEquals(List.of("first", "next"), logged());
            } finally {
                release.complete(null);
            }
        }
        assertInstanceOf(AlreadyAppliedException.class, callback.get(10, TimeUnit.SECONDS));
    }

    @Test
    public void differentKeysAreBothApplied() throws Exception {
        enable(0);
        succeed(keyed(Mutator.batch("update s.t set v = v + 1"), key("a")));
        succeed(keyed(Mutator.batch("update s.t set v = v + 1"), key("b")));
        assertEquals(2, value());
    }

    @Test
    public void aTransactionWithoutAKeyIsAlwaysApplied() throws Exception {
        enable(0);
        succeed(txn(log("a")));
        succeed(txn(log("a")));
        assertEquals(List.of("a", "a"), logged());
    }

    @Test
    public void failedWorkLeavesTheKeyUnused() throws Exception {
        enable(0);
        var key = key("a");
        fail(keyed(Mutator.batch("update s.t set v = v + 1", "insert into s.t values (1, 0)"), key));
        assertEquals(0, value(), "the failed batch must be rolled back");

        succeed(keyed(Mutator.batch("update s.t set v = v + 1"), key));
        assertEquals(1, value());
    }

    @Test
    public void aFailedStatementLeavesTheKeyUnused() throws Exception {
        succeed(txn(Mutator.batch("create table s.boom(id int)",
                                  "create trigger s.boom_t before insert on s.boom for each row call '" + Boom.class.getName()
                                  + "'")));
        enable(0);
        var key = key("a");
        fail(keyed(mutator.statement("insert into s.boom values (1)"), key));

        succeed(keyed(log("a"), key));
        assertEquals(List.of("a"), logged());
    }

    @Test
    public void aCallKeepsTheFirstOutValues() throws Exception {
        enable(0);
        var key = key("a");
        var first = (CallResult) succeed(
        keyed(mutator.call("{ ? = call s.negate(?) }", List.of(JDBCType.INTEGER), -7), key));
        assertEquals(7, (int) first.get(0));

        var duplicate = alreadyApplied(keyed(mutator.call("{ ? = call s.negate(?) }", List.of(JDBCType.INTEGER), -7), key));

        assertTrue(duplicate.hasResult());
        var kept = (CallResult) duplicate.result();
        assertEquals(7, (int) kept.get(0));
        assertTrue(kept.results.isEmpty(), "result sets are not kept");
    }

    @Test
    public void aBatchUpdateIsAppliedOnce() throws Exception {
        twiceUnderOneKey(v -> mutator.batchOf("insert into s.log values (?)", List.of(List.of(v))));
    }

    @Test
    public void aCallIsAppliedOnce() throws Exception {
        succeed(txn(Mutator.batch("create alias s.append for '" + IdempotencyTest.class.getName() + ".append'")));
        twiceUnderOneKey(v -> mutator.call("call s.append(?)", v));
    }

    @Test
    public void aQueryStatementIsAppliedOnceAndHasNoKeptResult() throws Exception {
        enable(0);
        var key = key("a");
        succeed(keyed(mutator.statement(EXECUTION.QUERY, "select * from s.log"), key));

        var duplicate = alreadyApplied(keyed(mutator.statement(EXECUTION.QUERY, "select * from s.log"), key));

        assertFalse(duplicate.hasResult());
    }

    @Test
    public void aStatementThatAnswersNoRowsKeepsItsResult() throws Exception {
        enable(0);
        var update = keyed(mutator.statement(EXECUTION.UPDATE, "update s.t set v = v + 1"), key("a"));
        assertEquals(List.of(), succeed(update));

        var duplicate = alreadyApplied(update);

        assertTrue(duplicate.hasResult());
        assertEquals(List.of(), duplicate.result());
        assertEquals(1, value());
    }

    /**
     * Answering no rows used to fail, rolling DML back. A member of an earlier version still does that, so the change
     * comes with the keys, which are enabled once every member is of this version
     */
    // DDL with column lists and type lengths, which the function whitelist read as calls of unknown functions
    private static final List<String> DDL = List.of("create table s.a(i int)",
                                                    "create table s.b(id int primary key, name varchar(20), amount decimal(10, 2) default (0) check (amount >= 0))",
                                                    "create table if not exists s.c(id int, b_id int, label character varying(10) not null, constraint c_fk foreign key (b_id) references s.b(id), unique (label), check (length(label) > 0))",
                                                    "create index c_label on s.c(label)",
                                                    "create unique index if not exists c_id on s.c(id, b_id)",
                                                    "create view s.v(i) as select i from s.a",
                                                    "alter table s.a add column note varchar(5)",
                                                    "alter table s.a add constraint a_u unique (i)",
                                                    "alter table s.a alter column note set data type varchar(9)",
                                                    "create table plain(i int)");

    @Test
    public void aCallInTheExpressionsOfDdlIsStillRefusedOnceKeysAreEnabled() throws Exception {
        enable(0);
        succeed(txn(mutator.statement("create table s.a(i int)")));
        for (var ddl : List.of("create table s.b(i int default evil(1))", "create table s.c(i int check (evil(i) > 0))",
                               "create table s.d(i int, check (evil(i) > 0))", "alter table s.a add check (evil(i) > 0)",
                               "alter table s.a add column j int default decimal(1)")) {
            var failure = fail(txn(mutator.statement(ddl)));
            assertTrue(failure.getMessage().contains("Unknown function"), ddl + ": " + failure.getMessage());
        }
        assertEquals(0, tables("B") + tables("C") + tables("D"));
    }

    @Test
    public void ddlWithParenthesesIsStillRefusedUntilKeysAreEnabled() throws Exception {
        for (var ddl : DDL) {
            var failure = fail(txn(mutator.statement(ddl)));
            assertTrue(failure.getMessage().contains("Unknown function"), ddl + ": " + failure.getMessage());
        }
        assertEquals(0, tables("A") + tables("B") + tables("C"));
    }

    @Test
    public void ddlWithParenthesesRunsOnceKeysAreEnabled() throws Exception {
        enable(0);
        for (var ddl : DDL) {
            assertDoesNotThrow(() -> succeed(txn(mutator.statement(ddl))), ddl);
        }
        succeed(txn(Mutator.batch("insert into s.a(i, note) values (1, 'nine char')",
                                  "insert into s.b(id, name) values (1, 'one')",
                                  "insert into s.c values (1, 1, 'x')")));
        assertEquals(1, count("select count(*) from s.v"));
    }

    @Test
    public void aStatementThatAnswersNoRowsStillFailsUntilKeysAreEnabled() throws Exception {
        assertInstanceOf(SQLException.class,
                         fail(txn(mutator.statement(EXECUTION.UPDATE, "update s.t set v = v + 1"))));
        assertInstanceOf(SQLException.class, fail(txn(mutator.call("update s.t set v = v + 1"))));
        assertEquals(0, value());
    }

    @Test
    public void aStatementThatAnswersNoRowsSucceedsHoweverItIsExecuted() throws Exception {
        enable(0);
        assertEquals(List.of(), succeed(txn(mutator.statement("update s.t set v = v + 1"))));
        assertEquals(List.of(), succeed(txn(mutator.statement(EXECUTION.UPDATE, "update s.t set v = v + 1"))));
        assertEquals(List.of(), succeed(txn(mutator.statement("create view s.plain as select * from s.log"))));
        assertEquals(2, value());
        assertEquals(1, tables("PLAIN"));

        var called = (CallResult) succeed(txn(mutator.call("update s.t set v = v + 1")));
        assertTrue(called.results.isEmpty());
        assertEquals(3, value());
    }

    @Test
    public void aScriptIsAppliedOnce() throws Exception {
        var source = """
        package test;

        import java.sql.*;

        public class Append {
            public boolean call(Connection connection, String v) throws SQLException {
                try (PreparedStatement statement = connection.prepareStatement("insert into s.log values (?)")) {
                    statement.setString(1, v);
                    statement.execute();
                }
                return true;
            }
        }
        """;
        twiceUnderOneKey(v -> mutator.callScript("test.Append", "call", source, mutator.convert(v)));
    }

    @Test
    public void aBatchedTransactionIsAppliedOnce() throws Exception {
        enable(0);
        var batched = keyed(Mutator.batch(log("a"), mutator.call("{ ? = call s.negate(?) }", List.of(JDBCType.INTEGER),
                                                                  -1),
                                          mutator.statement(EXECUTION.UPDATE, "update s.t set v = v + 1")), key("a"));
        succeed(batched);

        var duplicate = alreadyApplied(batched);

        assertTrue(duplicate.hasResult());
        var elements = (List<?>) duplicate.result();
        assertEquals(3, elements.size());
        assertArrayEquals(new int[] { 1 }, (int[]) elements.get(0));
        assertEquals(1, (int) ((CallResult) elements.get(1)).get(0));
        assertEquals(List.of(), elements.get(2));
        assertEquals(List.of("a"), logged());
        assertEquals(1, value());
    }

    @Test
    public void aMigrationIsAppliedOnce() throws Exception {
        enable(0);
        var migration = keyed(migrationCreating("FIRST"), key("a"));
        assertEquals(Boolean.TRUE, succeed(migration));

        var duplicate = alreadyApplied(migration);

        assertEquals(Boolean.TRUE, duplicate.result());
        assertEquals(1, tables("FIRST"));
    }

    @Test
    public void ddlIsAppliedOnce() throws Exception {
        enable(0);
        var create = keyed(Mutator.batch("create table s.once(x int)"), key("a"));
        succeed(create);
        alreadyApplied(create);
        assertEquals(1, tables("ONCE"));
    }

    /**
     * H2 commits at a DDL statement, so what ran before a later failure stays and the key is not recorded: a retry runs
     * the work again. Keys do not make such a transaction atomic.
     */
    @Test
    public void ddlFollowedByAFailureStaysPartlyAppliedAndTheKeyUnused() throws Exception {
        enable(0);
        var key = key("a");
        fail(keyed(Mutator.batch("insert into s.log values ('a')", "create table s.x(i int)",
                                 "insert into s.nowhere values (1)"), key));
        assertEquals(List.of("a"), logged(), "committed by the DDL statement");

        succeed(keyed(log("b"), key));
        assertEquals(List.of("a", "b"), logged());
    }

    /**
     * The same for a stored procedure that commits, as the KERL procedures do through jOOQ
     */
    @Test
    public void workAProcedureCommittedStaysAndTheKeyIsUnused() throws Exception {
        succeed(txn(Mutator.batch(
        "create alias s.commits for '" + IdempotencyTest.class.getName() + ".appendAndCommit'")));
        enable(0);
        var key = key("a");
        fail(keyed(Mutator.batch("call s.commits('a')", "insert into s.nowhere values (1)"), key));
        assertEquals(List.of("a"), logged(), "committed by the procedure");

        succeed(keyed(log("b"), key));
        assertEquals(List.of("a", "b"), logged());
    }

    @Test
    public void aDifferentWriteUnderARecordedKeyFails() throws Exception {
        enable(0);
        var key = key("a");
        succeed(keyed(log("a"), key));

        var failure = fail(keyed(log("b"), key));

        var conflict = assertInstanceOf(IdempotencyKeyConflictException.class, failure);
        assertEquals(key, conflict.key());
        assertEquals(List.of("a"), logged());
        alreadyApplied(keyed(log("a"), key));
    }

    /**
     * The comparison is of replicated values: a second member, and one restored from a checkpoint, fail the same
     * transaction
     */
    @Test
    public void aDifferentWriteFailsAlikeOnEveryMember() throws Exception {
        var history = List.of(txn(Mutator.idempotencyConfig(0)), keyed(log("a"), key("a")));
        var other = keyed(log("b"), key("a"));
        for (var txn : history) {
            succeed(txn);
        }
        assertInstanceOf(IdempotencyKeyConflictException.class, fail(other));
        restoreAt(3);
        newBlock(4);
        assertInstanceOf(IdempotencyKeyConflictException.class, fail(other));
        alreadyApplied(history.get(1));

        machine = newMachine();
        machine.getExecutor().genesis(DigestAlgorithm.DEFAULT.getLast(), SenderSqlTest.CODE_ALLOWED);
        newBlock(1);
        succeed(txn(Mutator.batch("create schema s", "create table s.log(v varchar(20))")));
        for (var txn : history) {
            succeed(txn);
        }
        assertInstanceOf(IdempotencyKeyConflictException.class, fail(other));
        assertEquals(List.of("a"), logged());
    }

    /**
     * A sender that puts a value into its transaction which differs from call to call says what to compare, and is
     * handed back the note of the attempt that was applied, with the height it was applied at
     */
    @Test
    public void aDeclaredDigestIsWhatIsComparedAndTheNoteIsTheFirst() throws Exception {
        enable(0);
        var key = key("a");
        var digest = ByteString.copyFromUtf8("the same write");
        var first = keyed(mutator.call("{ ? = call s.negate(?) }", List.of(JDBCType.INTEGER), -7), key).toBuilder()
                                                                                                    .setIdempotencyDigest(
                                                                                                    digest)
                                                                                                    .setIdempotencyNote(
                                                                                                    ByteString.copyFromUtf8(
                                                                                                    "first"))
                                                                                                    .build();
        var applied = (CallResult) succeed(first);
        assertEquals(ULong.valueOf(1), applied.height);
        assertEquals("first", applied.note.toStringUtf8());

        newBlock(5);
        var again = keyed(mutator.call("{ ? = call s.negate(?) }", List.of(JDBCType.INTEGER), -9), key).toBuilder()
                                                                                                    .setIdempotencyDigest(
                                                                                                    digest)
                                                                                                    .setIdempotencyNote(
                                                                                                    ByteString.copyFromUtf8(
                                                                                                    "second"))
                                                                                                    .build();
        var kept = (CallResult) alreadyApplied(again).result();

        assertEquals(7, (int) kept.get(0));
        assertEquals(ULong.valueOf(1), kept.height);
        assertEquals("first", kept.note.toStringUtf8());

        assertInstanceOf(IdempotencyKeyConflictException.class,
                         fail(again.toBuilder().setIdempotencyDigest(ByteString.copyFromUtf8("another")).build()));
    }

    @Test
    public void aResultOfAnotherShapeIsNotHandedOut() throws Exception {
        enable(0);
        var key = key("a");
        var digest = ByteString.copyFromUtf8("declared");
        succeed(keyed(log("a"), key).toBuilder().setIdempotencyDigest(digest).build());

        var duplicate = alreadyApplied(
        keyed(mutator.call("{ ? = call s.negate(?) }", List.of(JDBCType.INTEGER), -7), key).toBuilder()
                                                                                          .setIdempotencyDigest(digest)
                                                                                          .build());

        assertFalse(duplicate.hasResult());
    }

    @Test
    public void anOverlongDigestOrNoteIsRefused() throws Exception {
        enable(0);
        var overlong = ByteString.copyFrom(new byte[65]);
        assertInstanceOf(IllegalArgumentException.class,
                         fail(keyed(log("a"), key("a")).toBuilder().setIdempotencyDigest(overlong).build()));
        assertInstanceOf(IllegalArgumentException.class,
                         fail(keyed(log("a"), key("a")).toBuilder().setIdempotencyNote(overlong).build()));
        assertEquals(List.of(), logged());
    }

    @Test
    public void aKeyOnABatchElementIsRefused() throws Exception {
        enable(0);
        var batched = BatchedTransaction.newBuilder()
                                        .addTransactions(txn(log("a")))
                                        .addTransactions(keyed(log("b"), key("a")))
                                        .build();
        var failure = fail(txn(batched));
        assertInstanceOf(IllegalArgumentException.class, failure);
        assertEquals(List.of(), logged());
    }

    @Test
    public void anOverlongKeyIsRefused() throws Exception {
        enable(0);
        var failure = fail(txn(log("a")).toBuilder()
                                        .setIdempotencyKey(ByteString.copyFrom(new byte[IdempotencyKey.MAX_BYTES + 1]))
                                        .build());
        assertInstanceOf(IllegalArgumentException.class, failure);
        assertEquals(List.of(), logged());
    }

    @Test
    public void aNegativeRetentionIsRefused() throws Exception {
        var failure = fail(txn(Mutator.idempotencyConfig(-1)));
        assertInstanceOf(IllegalArgumentException.class, failure);
        assertEquals(0, internalTables("IDEMPOTENCY%"));
    }

    @Test
    public void configurationIsNotABatchElement() throws Exception {
        var batched = BatchedTransaction.newBuilder().addTransactions(txn(Mutator.idempotencyConfig(0))).build();
        fail(txn(batched));
        assertEquals(0, internalTables("IDEMPOTENCY%"));
    }

    @Test
    public void aKeyIsForgottenAfterTheRetention() throws Exception {
        enable(3);
        newBlock(10);
        succeed(keyed(log("a"), key("k")));

        newBlock(13);
        alreadyApplied(keyed(log("a"), key("k")));

        newBlock(14);
        succeed(keyed(log("c"), key("k")));
        assertEquals(List.of("a", "c"), logged());
    }

    @Test
    public void theDefaultRetention() throws Exception {
        enable(0);
        newBlock(10);
        succeed(keyed(log("a"), key("k")));

        newBlock(10 + DEFAULT_RETENTION);
        alreadyApplied(keyed(log("a"), key("k")));

        newBlock(11 + DEFAULT_RETENTION);
        succeed(keyed(log("c"), key("k")));
        assertEquals(List.of("a", "c"), logged());
    }

    @Test
    public void aChangedRetentionApplies() throws Exception {
        enable(100);
        newBlock(10);
        succeed(keyed(log("a"), key("k")));
        enable(2);

        newBlock(13);
        succeed(keyed(log("b"), key("k")));
        assertEquals(List.of("a", "b"), logged());
    }

    @Test
    public void aCheckpointCarriesTheKeysAndTheRetention() throws Exception {
        enable(3);
        newBlock(10);
        var increment = keyed(Mutator.batch("update s.t set v = v + 1"), key("a"));
        succeed(increment);

        restoreAt(11);

        newBlock(12);
        var duplicate = alreadyApplied(increment);
        assertArrayEquals(new int[] { 1 }, (int[]) duplicate.result());
        assertEquals(1, value());

        newBlock(14);
        succeed(increment);
        assertEquals(2, value());
    }

    public static void append(Connection connection, String v) throws SQLException {
        try (var statement = connection.prepareStatement("insert into s.log values (?)")) {
            statement.setString(1, v);
            statement.execute();
        }
    }

    public static int negate(int value) {
        return -value;
    }

    public static void appendAndCommit(Connection connection, String v) throws SQLException {
        append(connection, v);
        connection.commit();
    }

    private AlreadyAppliedException alreadyApplied(Txn txn) throws Exception {
        return assertInstanceOf(AlreadyAppliedException.class, fail(txn));
    }

    private CompletableFuture<Object> apply(Txn txn) {
        var completion = new CompletableFuture<>();
        apply(txn, completion);
        return completion;
    }

    private void apply(Txn txn, CompletableFuture<Object> completion) {
        var content = txn.toByteString();
        machine.getExecutor()
               .execute(index++, DigestAlgorithm.DEFAULT.digest(content),
                        Transaction.newBuilder().setContent(content).build(), completion);
    }

    private void enable(long retention) throws Exception {
        assertEquals(Boolean.TRUE, succeed(txn(Mutator.idempotencyConfig(retention))));
    }

    private Throwable fail(Txn txn) throws Exception {
        try {
            var result = apply(txn).get(10, TimeUnit.SECONDS);
            return org.junit.jupiter.api.Assertions.fail("expected a failure, got: " + result);
        } catch (ExecutionException e) {
            return e.getCause();
        }
    }

    private int internalTables(String like) throws SQLException {
        return count("select count(*) from information_schema.tables where upper(table_schema) = 'DELOS_INTERNAL' "
                     + "and upper(table_name) like '" + like + "'");
    }

    private int count(String query) throws SQLException {
        try (var connection = machine.newConnection();
             var statement = connection.createStatement();
             var results = statement.executeQuery(query)) {
            assertTrue(results.next());
            return results.getInt(1);
        }
    }

    private IdempotencyKey key(String name) {
        return IdempotencyKey.of(name.getBytes());
    }

    private Txn keyed(Message body, IdempotencyKey key) {
        return txn(body).toBuilder().setIdempotencyKey(key.bytes()).build();
    }

    private Batch log(String v) {
        return Mutator.batch("insert into s.log values ('" + v + "')");
    }

    private List<String> logged() throws SQLException {
        var logged = new ArrayList<String>();
        try (var connection = machine.newConnection();
             var statement = connection.createStatement();
             var results = statement.executeQuery("select v from s.log order by v")) {
            while (results.next()) {
                logged.add(results.getString(1));
            }
        }
        return logged;
    }

    private Migration migrationCreating(String table) throws IOException {
        var changes = Files.createDirectories(directory.resolve("changes-" + table));
        Files.writeString(changes.resolve("changes.xml"), """
        <?xml version="1.0" encoding="UTF-8"?>
        <databaseChangeLog
                xmlns="http://www.liquibase.org/xml/ns/dbchangelog"
                xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                xsi:schemaLocation="http://www.liquibase.org/xml/ns/dbchangelog
                http://www.liquibase.org/xml/ns/dbchangelog/dbchangelog-4.4.xsd">
            <changeSet id="%1$s" author="test">
                <createTable schemaName="S" tableName="%1$s">
                    <column name="ID" type="INT"/>
                </createTable>
            </changeSet>
        </databaseChangeLog>
        """.formatted(table));
        return Mutator.update(Mutator.changeLog(Mutator.resourcesFrom(changes), "changes.xml"));
    }

    private void newBlock(long height) {
        index = 0;
        machine.getExecutor().beginBlock(ULong.valueOf(height), blockHash(height));
    }

    private Digest blockHash(long height) {
        return DigestAlgorithm.DEFAULT.getOrigin().prefix(height);
    }

    private SqlStateMachine newMachine() {
        var m = new SqlStateMachine("jdbc:h2:mem:idempotency-" + UUID.randomUUID(), new Properties(),
                                    new File(directory.toFile(), "checkpoints-" + machines.size()));
        machines.add(m);
        return m;
    }

    // Checkpoint the current state and continue on a new machine restored from it
    private void restoreAt(long height) throws Exception {
        var file = machine.getCheckpointer().apply(ULong.valueOf(height - 1));
        assertNotNull(file);
        var store = new MVStore.Builder().open();
        var segments = store.<Integer, byte[]>openMap("segments");
        segments.put(0, Files.readAllBytes(file.toPath()));

        var block = Block.newBuilder().setHeader(Header.newBuilder().setHeight(height)).build();
        machine = newMachine();
        machine.getBootstrapper()
               .accept(new HashedBlock(DigestAlgorithm.DEFAULT, block),
                       new CheckpointState(Checkpoint.getDefaultInstance(), segments));
        mutator = new Mutator(null, machine.getSession());
    }

    private Object succeed(Txn txn) throws Exception {
        return apply(txn).get(10, TimeUnit.SECONDS);
    }

    private int tables(String name) throws SQLException {
        return count("select count(*) from information_schema.tables where upper(table_schema) = 'S' "
                     + "and upper(table_name) = '" + name + "'");
    }

    private void twiceUnderOneKey(Function<String, Message> work) throws Exception {
        enable(0);
        var once = keyed(work.apply("a"), key("kind"));
        succeed(once);
        alreadyApplied(once);
        assertEquals(List.of("a"), logged());
    }

    private Txn txn(Message body) {
        var builder = Txn.newBuilder();
        switch (body) {
        case Statement statement -> builder.setStatement(statement);
        case Call call -> builder.setCall(call);
        case Batch batch -> builder.setBatch(batch);
        case BatchUpdate batchUpdate -> builder.setBatchUpdate(batchUpdate);
        case Script script -> builder.setScript(script);
        case BatchedTransaction batched -> builder.setBatched(batched);
        case Migration migration -> builder.setMigration(migration);
        case IdempotencyConfig config -> builder.setIdempotency(config);
        default -> throw new IllegalArgumentException(body.getClass().getName());
        }
        return builder.build();
    }

    private int value() throws SQLException {
        return count("select v from s.t where id = 1");
    }

    public static class Boom implements Trigger {
        @Override
        public void fire(Connection conn, Object[] oldRow, Object[] newRow) throws SQLException {
            throw new SQLException("boom", "HY000", 50_000);
        }
    }
}
