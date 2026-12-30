/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.state.proto.Txn;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.Collections;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The connection from {@link SqlStateMachine#newConnection()} reads the replica and cannot change it: a change that did
 * not come through consensus makes the replica differ from its peers
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class ReadOnlyConnectionTest {

    private SqlStateMachine machine;
    private Connection      reader;

    public static int answer() {
        return 42;
    }

    /** A function that writes through the connection H2 hands it */
    public static int poke(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            return statement.executeUpdate("insert into app.items values (99, 'poked')");
        }
    }

    /** A function that locks a row through the connection H2 hands it */
    public static int lock(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("select id from app.items where id = 1 for update")) {
            rows.next();
            return rows.getInt(1);
        }
    }

    /** A function that advances a sequence through the connection H2 hands it */
    public static long take(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("select next value for app.seq")) {
            rows.next();
            return rows.getLong(1);
        }
    }

    @BeforeEach
    public void before() throws Exception {
        machine = new SqlStateMachine("jdbc:h2:mem:readonly-" + UUID.randomUUID(), new Properties(),
                                      new File("target/chkpoints"));
        machine.getExecutor().genesis(DigestAlgorithm.DEFAULT.getLast(), Collections.emptyList());
        write("create schema app",
              "create table app.items (id int primary key, name varchar(32))",
              "insert into app.items values (1, 'one')",
              "create sequence app.seq",
              "create view app.named as select name from app.items",
              "create view app.taking as select next value for app.seq as n",
              "create alias app.take deterministic for 'com.hellblazer.delos.state.ReadOnlyConnectionTest.take'",
              "create alias app.answer for 'com.hellblazer.delos.state.ReadOnlyConnectionTest.answer'",
              "create alias app.lock deterministic for 'com.hellblazer.delos.state.ReadOnlyConnectionTest.lock'",
              "create alias app.poke deterministic for 'com.hellblazer.delos.state.ReadOnlyConnectionTest.poke'");
        reader = machine.newConnection();
    }

    @AfterEach
    public void after() throws Exception {
        if (reader != null) {
            reader.close();
        }
        machine.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {
    "insert into app.items values (2, 'two')",
    "update app.items set name = 'changed'",
    "delete from app.items",
    "merge into app.items key (id) values (1, 'merged')",
    "truncate table app.items",
    "select * from final table (insert into app.items values (3, 'three'))",
    "select 1; delete from app.items",
    "select * from app.items for update",
    "select * from (select * from app.items for update) t",
    "select app.lock()",
    "call app.lock()",
    "create table app.other (id int)",
    "create local temporary table scratch (id int)",
    "create schema other",
    "create sequence app.other_seq",
    "create alias app.other for 'com.hellblazer.delos.state.ReadOnlyConnectionTest.answer'",
    "alter table app.items add column extra int",
    "alter sequence app.seq restart with 100",
    "drop table app.items",
    "select next value for app.seq",
    "select n from app.taking",
    "select app.take()",
    "call app.take()",
    "explain analyze select next value for app.seq",
    "call system_range(next value for app.seq, 1000)",
    "select * from system_range(next value for app.seq, 1000)",
    "explain analyze delete from app.items",
    "set exclusive 1",
    "select app.seq.nextval",
    "call next value for app.seq",
    "select id from app.items where id < next value for app.seq",
    "select app.answer(), next value for app.seq",
    "select app.poke()",
    "call app.poke()",
    "call delos_internal.publish('channel', '{}')",
    "set db_close_delay 0",
    "script to 'target/readonly-script.sql'",
    "commit",
    "shutdown" })
    public void aStatementThatChangesTheReplicaFails(String sql) throws Exception {
        var before = snapshot();
        assertThrows(SQLException.class, () -> {
            try (var statement = reader.createStatement()) {
                statement.execute(sql);
            }
        });
        assertEquals(before, snapshot());
    }

    @Test
    public void everyOtherWayToWriteFails() throws Exception {
        var before = snapshot();

        assertThrows(SQLException.class, () -> {
            try (var statement = reader.prepareStatement("insert into app.items values (?, ?)")) {
                statement.setInt(1, 2);
                statement.setString(2, "two");
                statement.executeUpdate();
            }
        });
        assertThrows(SQLException.class, () -> {
            try (var call = reader.prepareCall("call delos_internal.publish(?, ?)")) {
                call.setString(1, "channel");
                call.setString(2, "{}");
                call.execute();
            }
        });
        assertThrows(SQLException.class, () -> {
            try (var statement = reader.createStatement()) {
                statement.addBatch("insert into app.items values (4, 'four')");
                statement.executeBatch();
            }
        });
        assertThrows(SQLException.class, () -> {
            // the connection a statement reports is not a way round
            try (var statement = reader.createStatement(); var other = statement.getConnection().createStatement()) {
                other.execute("delete from app.items");
            }
        });
        assertThrows(SQLException.class, () -> {
            try (var statement = reader.createStatement(ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_UPDATABLE);
                 var rows = statement.executeQuery("select * from app.items")) {
                rows.next();
                rows.updateString("name", "changed");
                rows.updateRow();
            }
        });
        assertThrows(SQLException.class, () -> reader.commit());
        assertThrows(SQLException.class, () -> reader.setReadOnly(false));
        assertThrows(SQLException.class, () -> reader.setAutoCommit(true));
        assertThrows(SQLException.class, () -> reader.unwrap(Connection.class));

        assertEquals(before, snapshot());
    }

    @Test
    public void reads() throws Exception {
        try (var statement = reader.createStatement()) {
            assertEquals("one", single(statement, "select name from app.items where id = 1"));
            assertEquals("one", single(statement, "select name from app.named"));
            assertEquals("42", single(statement, "select app.answer() from app.items"));
            assertEquals("42", single(statement, "call app.answer()"));
            assertEquals("42", single(statement, "select app.answer() from app.items union select 42"));
            assertEquals("1", single(statement, "with t as (select id from app.items) select count(*) from t"));
            assertNotNull(single(statement, "select height from delos_internal.current"));
            assertEquals("2", single(statement, "select x from system_range(1, 100) order by mod(x, 100) limit 1 offset 2"));
            assertNotNull(single(statement, "select random_uuid()"));
        }
        try (var statement = reader.prepareStatement("select name from app.items where id = ?")) {
            statement.setInt(1, 1);
            try (var rows = statement.executeQuery()) {
                assertTrue(rows.next());
                assertEquals("one", rows.getString(1));
            }
        }
        try (var call = reader.prepareCall("{ ? = call app.answer() }")) {
            call.registerOutParameter(1, Types.INTEGER);
            call.execute();
            assertEquals(42, call.getInt(1));
        }
        try (var tables = reader.getMetaData().getTables(null, "APP", "ITEMS", null)) {
            assertTrue(tables.next());
        }
        reader.rollback();
    }

    @Test
    public void aSchemaCreatedAfterTheConnectionWasOpenedCanBeRead() throws Exception {
        write("create schema later", "create table later.items (id int primary key)",
              "insert into later.items values (7)");
        try (var statement = reader.createStatement()) {
            assertEquals("7", single(statement, "select id from later.items"));
        }
    }

    @Test
    public void unqualifiedNamesResolveAsTheyDoForTheReplica() throws Exception {
        write("set schema app");
        try (var connection = machine.newConnection(); var statement = connection.createStatement()) {
            assertEquals("one", single(statement, "select name from items"));
        }
    }

    @Test
    public void onlyCommittedDataIsRead() throws Exception {
        try (var statement = machine.connection().createStatement()) {
            statement.execute("insert into app.items values (5, 'five')");
        }
        try (var statement = reader.createStatement()) {
            assertEquals("1", single(statement, "select count(*) from app.items"));
            machine.commit();
            assertEquals("2", single(statement, "select count(*) from app.items"));
        }
    }

    @Test
    public void aCompletedTransactionCanBeReadAtOnce() throws Exception {
        var seen = new AtomicInteger(-1);
        // completes on the executing thread, at the point the state machine completes the future
        var done = new CompletableFuture<Object>() {
            @Override
            public CompletableFuture<Object> completeAsync(Supplier<?> supplier) {
                complete(supplier.get());
                return this;
            }
        };
        done.whenComplete((r, t) -> {
            try (var statement = reader.createStatement()) {
                seen.set(Integer.parseInt(single(statement, "select count(*) from app.items")));
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });
        var batch = Txn.newBuilder().setBatch(Mutator.batch("insert into app.items values (6, 'six')")).build();
        machine.getExecutor()
               .execute(0, Digest.NONE, Transaction.newBuilder().setContent(batch.toByteString()).build(), done);

        done.get(10, TimeUnit.SECONDS);
        assertEquals(2, seen.get());
    }

    @Test
    public void aReaderDoesNotHoldUpTheReplica() throws Exception {
        try (var statement = reader.createStatement()) {
            single(statement, "select name from app.items where id = 1");
            try {
                statement.executeQuery("select * from app.items where id = 1 for update").close();
            } catch (SQLException e) {
                // refusing the lock is as good as releasing it
            }
        }
        write("update app.items set name = 'uno' where id = 1", "alter table app.items add column extra int");
    }

    private String single(Statement statement, String sql) throws SQLException {
        try (var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next(), sql);
            return rows.getString(1);
        }
    }

    /** What the replica holds, read through its own connection */
    private String snapshot() throws SQLException {
        var state = new StringBuilder();
        try (var statement = machine.connection().createStatement()) {
            for (var query : new String[] {
            "select * from app.items order by id",
            "select table_schema, table_name from information_schema.tables order by 1, 2",
            "select table_name, column_name from information_schema.columns where table_schema = 'APP' order by 1, 2",
            "select schema_name from information_schema.schemata order by 1",
            "select sequence_name, base_value from information_schema.sequences where sequence_name = 'SEQ'",
            "select routine_name from information_schema.routines order by 1",
            "select count(*) from delos_internal.trampoline" }) {
                try (var rows = statement.executeQuery(query)) {
                    var columns = rows.getMetaData().getColumnCount();
                    while (rows.next()) {
                        for (var i = 1; i <= columns; i++) {
                            state.append(rows.getString(i)).append('|');
                        }
                        state.append('\n');
                    }
                }
                state.append('\n');
            }
        }
        return state.toString();
    }

    private void write(String... statements) throws SQLException {
        try (var statement = machine.connection().createStatement()) {
            for (var sql : statements) {
                statement.execute(sql);
            }
        }
        machine.commit();
    }
}
