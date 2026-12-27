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
import com.hellblazer.delos.state.proto.BatchedTransaction;
import com.hellblazer.delos.state.proto.Txn;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * No transaction of a sender ends the state of the members, and Java code comes with the genesis only, unless the group
 * allows it afterwards.
 *
 * @author hal.hildebrand
 */
public class SenderSqlTest {
    /** The genesis of a group that executes scripts, migrations and SQL with Java code after it too */
    static final List<Transaction> CODE_ALLOWED = List.of(transaction(Mutator.senderRules(true)));

    private static final DigestAlgorithm DIGEST = DigestAlgorithm.DEFAULT;
    private static final String          CLASS  = SenderSqlTest.class.getName();
    private static final String          SOURCE = """
    package test;
    public class Two {
        public int two(java.sql.Connection connection) { return 2; }
    }
    """;

    private final AtomicInteger height = new AtomicInteger();
    @TempDir
    private       File          directory;
    private       SqlStateMachine state;

    /** A procedure of the genesis, that runs what it is given */
    public static int run(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        }
        return 1;
    }

    /** A procedure of the genesis, that reads what the rows are made of */
    public static int columns(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            if (connection.isReadOnly() || statement.getQueryTimeout() != 0 || connection.getCatalog() == null) {
                return -1;
            }
            return rows.getMetaData().getColumnCount();
        }
    }

    @BeforeEach
    public void before() {
        state = open("a");
    }

    @AfterEach
    public void after() {
        if (state != null) {
            state.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "shutdown", "shutdown compact", "shutdown immediately", "drop all objects",
                             "drop all objects delete files", "drop table delos_internal.current",
                             "drop schema delos_internal cascade", "alter schema delos_internal rename to x",
                             "truncate table delos_internal.current", "delete from delos_internal.current",
                             "update delos_internal.current set height = 7", "insert into delos_internal.sender_rules values (1, true, 0, 0)",
                             "merge into delos_internal.sender_rules(_u, code_allowed) key(_u) values (1, true)",
                             "alter table delos_internal.trampoline rename to y",
                             "alter table delos_internal.current add column more int",
                             "alter table delos_internal.trampoline alter column id restart with 1",
                             "create index delos_internal.i on delos_internal.current(height)",
                             "create table delos_internal.mine(id int)", "create domain delos_internal.d as int",
                             "create table r(u bigint references delos_internal.processed(seq))",
                             "drop alias delos_internal.publish", "comment on table delos_internal.current is 'x'",
                             "create trigger delos_internal.t before insert on delos_internal.current for each row call 'x.Y'",
                             "alter user \"\" admin false", "alter user \"\" rename to z", "alter user \"\" set password 'x'",
                             "drop user \"\"", "set allow_literals 0", "set allow_literals 1", "set cluster 'a,b'", "set exclusive 1", "set exclusive 2" })
    public void theStateIsNotEnded(String sql) throws Exception {
        found();
        for (var form : List.of(sql, "execute immediate '" + sql.replace("'", "''") + "'",
                                "call run('" + sql.replace("'", "''") + "')")) {
            for (var txn : List.of(batch(form), call(form))) {
                refused(txn);
            }
        }
        goesOn();
    }

    @Test
    public void notThroughASynonymOrAView() throws Exception {
        found();
        assertDoesNotThrow(() -> execute(batch("create synonym s for delos_internal.current")));
        refused(batch("delete from s"));
        refused(batch("truncate table s"));
        goesOn();
    }

    /** The genesis may bring code, and it does not end the state either */
    @Test
    public void notInTheGenesis() throws Exception {
        found(batch("drop schema delos_internal cascade"), batch("shutdown"), batch("drop all objects"));
        goesOn();
    }

    @ParameterizedTest
    @ValueSource(strings = { "create alias n for 'java.lang.System.lineSeparator'", "create alias n as 'int f() { return 1; }'",
                             "create trigger n before insert on t for each row as 'org.h2.api.Trigger f() { return null; }'",
                             "create force trigger n before insert on t for each row call 'x.Y'",
                             "create force aggregate n for 'x.Y'", "create table n(id int) engine \"x.Y\"",
                             "create force linked table n('', 'jdbc:h2:mem:x', '', '', 'x')" })
    public void noCodeAfterTheGenesis(String sql) throws Exception {
        found();
        refused(batch(sql));
        refused(batch("execute immediate '" + sql.replace("'", "''") + "'"));
        goesOn();
    }

    /**
     * The members number the rows of a table whose primary key is not an integer, or came later than its rows. One that
     * restores a checkpoint numbers those that are left from 1 again
     */
    @ParameterizedTest
    @ValueSource(strings = { "insert into s select _rowid_ from n", "delete from n where _rowid_ = 2",
                             "update n set id = 7 where n._rowid_ = 2", "insert into s select id from n order by _rowid_",
                             "insert into n(_rowid_, id) values (9, 9)", "insert into n(_rowid_, id) select id, id from s",
                             "merge into n using s on n._rowid_ = s.id when matched then delete",
                             "create view v as select _rowid_ r from n", "create table c as select _rowid_ r from n",
                             "insert into s select _rowid_ from late" })
    public void noRowIdsThatARestoredMemberDoesNotHave(String sql) throws Exception {
        found(batch("create table n(id int)", "create table s(id int)", "insert into n values (1), (2), (3)",
                    "insert into s values (2)", "create table late(id int not null)", "insert into late values (3), (1)",
                    "alter table late add primary key(id)"));
        refused(batch(sql));
        refused(batch("execute immediate '" + sql + "'"));
        goesOn();
    }

    /** The name of the database, its settings and sessions, and how often it changed are of one member */
    @ParameterizedTest
    @ValueSource(strings = { "insert into n select table_catalog from information_schema.tables",
                             "insert into n select t.last_modification from information_schema.tables t",
                             "insert into n select catalog_name from information_schema.information_schema_catalog_name",
                             "insert into n select 1 where exists (select * from information_schema.schemata)",
                             "insert into n values ((select count(*) from information_schema.sessions))",
                             "insert into n select setting_value from information_schema.settings",
                             "insert into n select count(*) from information_schema.locks",
                             "insert into n select count(*) from information_schema.collations",
                             "insert into n select storage_type from information_schema.tables",
                             "insert into n values (current_catalog)", "insert into n values (database())",
                             "insert into n values (database_path())", "insert into n values (memory_free())",
                             "insert into n values (memory_used())", "insert into n values (session_id())",
                             "insert into n values (transaction_id())", "insert into n values (lock_timeout())",
                             "insert into n values (disk_space_used(''T''))",
                             "insert into n values (db_object_id(''TABLE'', ''PUBLIC'', ''T''))",
                             "insert into n values (db_object_sql(''TABLE'', ''PUBLIC'', ''T''))",
                             "update t set id = 1 where transaction_id() is null" })
    public void nothingThatIsOfOneMember(String sql) throws Exception {
        found(batch("create table n(id varchar)"));
        execute(batch("insert into t values (3)"));
        refused(batch(sql.replace("''", "'")));
        refused(batch("execute immediate '" + sql + "'"));
        execute(batch("delete from t"));
        execute(batch("insert into n select table_name from information_schema.tables where table_name = 'T'"));
        assertEquals(1, count("n"));
        goesOn();
    }

    /** The members that executed the genesis have what it prepared, and one that starts later has not */
    @ParameterizedTest
    @ValueSource(strings = { "insert into n select table_catalog from information_schema.tables",
                             "insert into n select t.last_modification from information_schema.tables t",
                             "insert into n select catalog_name from information_schema.information_schema_catalog_name",
                             "insert into n select 1 where exists (select * from information_schema.schemata)",
                             "insert into n values ((select count(*) from information_schema.sessions))",
                             "insert into n select setting_value from information_schema.settings",
                             "insert into n select count(*) from information_schema.locks",
                             "insert into n select count(*) from information_schema.collations",
                             "insert into n select storage_type from information_schema.tables",
                             "insert into n values (current_catalog)", "insert into n values (database())",
                             "insert into n values (database_path())", "insert into n values (memory_free())",
                             "insert into n values (memory_used())", "insert into n values (session_id())",
                             "insert into n values (transaction_id())", "insert into n values (lock_timeout())",
                             "insert into n values (disk_space_used(''T''))",
                             "insert into n values (db_object_id(''TABLE'', ''PUBLIC'', ''T''))",
                             "insert into n values (db_object_sql(''TABLE'', ''PUBLIC'', ''T''))",
                             "update t set id = 1 where transaction_id() is null" })
    public void whatTheGenesisHasReadIsRefusedAfterIt(String sql) throws Exception {
        var same = batch(sql.replace("''", "'"));
        found(batch("create table n(id varchar)"), batch("insert into t values (3)"), same);
        refused(same);
        execute(batch("delete from t"));
        goesOn();
    }

    /** The driver asks for the name of the database when rows are read, and keeps it for as long as the connection is open */
    @Test
    public void aMemberThatStartsAgainAnswersRows() throws Exception {
        found(batch("create alias columns for '" + CLASS + ".columns'"));
        execute(call("select id from t"));
        var at = ULong.valueOf(height.get());
        var checkpoint = Files.readAllBytes(state.getCheckpointer().apply(at).toPath());
        for (var name : List.of("a", "b")) {
            state.close();
            state = open(name);
            if (name.equals("b")) {
                height.set(at.intValue());
                state.getBootstrapper().accept(CheckpointRestoreTest.block(at.longValue()),
                                               CheckpointRestoreTest.checkpoint(checkpoint));
            }
            execute(call("select id from t"));
            execute(call("call columns('select id, id as two from t')"));
            execute(batch("insert into t values (columns('select id, id as two from t'))"));
            assertEquals(1, count("t where id = 2"));
        }
    }

    /** These come with a mode, which a transaction can set for itself */
    @Test
    public void nothingThatIsOfOneMemberInAnotherMode() throws Exception {
        found(batch("create table n(id varchar)"));
        for (var sql : List.of("insert into n values (current_database())",
                               "insert into n values (pg_postmaster_start_time())",
                               "insert into n values (pg_relation_size('T'))",
                               "insert into n values ('T'::regclass)", "insert into n select 'T'::regclass from t",
                               "insert into n values (pg_get_indexdef(1))", "insert into n values (pg_get_userbyid(1))")) {
            refused(batch("set mode PostgreSQL", sql));
        }
        refused(batch("set mode MySQL", "insert into n values (from_unixtime(0))"));
        // it is this one that is refused, not the mode
        execute(batch("set mode PostgreSQL", "insert into n values (array_to_string(array[1, 2], ','))"));
        goesOn();
    }

    /** They are the keys, and a statement that names none uses them where it likes */
    @Test
    public void rowIdsThatAreTheKeyAreAllowed() throws Exception {
        found(batch("create table n(id int)", "create table s(id int)", "insert into n values (1), (2), (2)"));
        execute(batch("insert into t(_rowid_, id) values (10, 10)", "insert into s select _rowid_ from t",
                      "update n set id = 3 where id = 2", "delete from n where id = 1",
                      "merge into n using s on n.id = s.id when not matched then insert values (4)",
                      "merge into n(id) key(id) values (5)", "alter table n add column m int default 1",
                      "delete from t where _rowid_ = 10"));
        assertEquals(1, count("s"));
        assertEquals(4, count("n"));
        goesOn();
    }

    /** Reading the object runs the code of its class, and its size does not limit how long that takes */
    @Test
    public void noJavaObjectIsRead() throws Exception {
        found(batch("create table o(id int primary key, v java_object)"));
        var bytes = new java.io.ByteArrayOutputStream();
        try (var out = new java.io.ObjectOutputStream(bytes)) {
            out.writeObject(new ArrayList<>(List.of("a")));
        }
        var object = java.util.HexFormat.of().formatHex(bytes.toByteArray());
        refused(call("call cast(x'" + object + "' as java_object)"));
        refused(call("select * from (values cast(x'" + object + "' as java_object))"));
        // the bytes can be stored and read
        execute(batch("insert into o values (1, x'" + object + "')"));
        refused(call("select v from o"));
        refused(call("select array[v] from o"));
        refused(call("select array[array[v]] from o"));
        refused(call("select array[array[array[v]]] from o"));
        refused(call("select row(1, v) from o"));
        refused(call("select array[row(1, row(2, v))] from o"));
        execute(call("select cast(v as varbinary) from o"));
        goesOn();
    }

    @Test
    public void arraysAndRowsAreAnswered() throws Exception {
        found();
        var result = (SqlStateMachine.CallResult) execute(call("select array[array[1, 2], array[3]], row(4, array[5])"));
        var rows = result.results.getFirst();
        assertTrue(rows.next());
        var arrays = (Object[]) rows.getArray(1).getArray();
        assertArrayEquals(new Object[] { 1, 2 }, (Object[]) ((java.sql.Array) arrays[0]).getArray());
        var row = (java.sql.ResultSet) rows.getObject(2);
        assertTrue(row.next());
        assertEquals(4, row.getInt(1));
        assertArrayEquals(new Object[] { 5 }, (Object[]) row.getArray(2).getArray());
    }

    /** The members execute everything in one session. A query is refused in a batch as it is */
    @ParameterizedTest
    @ValueSource(strings = { "call abort_session(session_id())", "call cancel_session(session_id())",
                             "select abort_session(session_id()) from (values 1)" })
    public void theSessionIsNotEnded(String sql) throws Exception {
        found();
        refused(call(sql));
        refused(call("call run('" + sql + "')"));
        refused(batch("call run('" + sql + "')"));
        refused(batch("insert into t values (casewhen(abort_session(session_id()), 7, 8))"));
        goesOn();
    }

    /** The driver of the connection that LINK_SCHEMA makes runs what is in its URL, and members do not have the same files */
    @ParameterizedTest
    @ValueSource(strings = { "call link_schema('n', 'org.h2.Driver', 'jdbc:h2:mem:x;INIT=create alias n for ''x.Y''', '', '', 'PUBLIC')",
                             "select * from link_schema('n', '', 'jdbc:h2:mem:x', '', '', 'PUBLIC')",
                             "call file_write('x', '%s')", "call file_read('%s')", "call csvwrite('%s', 'select 1')",
                             "select * from csvread('%s')", "create table n as select * from csvread('%s')",
                             "set trace_level_file 3", "set trace_level_system_out 3", "set trace_max_file_size 1",
                             "set authenticator true", "set authenticator false",
                             "backup to '%s'", "script to '%s'", "runscript from '%s'" })
    public void nothingOutsideAfterTheGenesis(String form) throws Exception {
        found();
        var there = Files.writeString(directory.toPath().resolve("there"), "select 1;");
        var absent = directory.toPath().resolve("absent");
        for (var file : List.of(there, absent)) {
            var sql = form.formatted(file);
            refused(call(sql));
            refused(call("call run('" + sql.replace("'", "''") + "')"));
            refused(batch("call run('" + sql.replace("'", "''") + "')"));
        }
        assertEquals("select 1;", Files.readString(there));
        assertFalse(Files.exists(absent));
        goesOn();
    }

    @Test
    public void noScriptOrMigrationAfterTheGenesis() throws Exception {
        found();
        refused(script());
        refused(migration());
        refused(Txn.newBuilder()
                   .setBatched(BatchedTransaction.newBuilder()
                                                 .addTransactions(batch("insert into t values (50)"))
                                                 .addTransactions(script()))
                   .build());
        assertEquals(0, count("t where id = 50"));
        goesOn();
    }

    @Test
    public void theGroupCanAllowCode() throws Exception {
        found(Mutator.senderRules(true));
        codeIsAllowed();
        refused(batch("drop schema delos_internal cascade"));
        goesOn();
        codeIsAllowed(); // it is open again
    }

    @Test
    public void onlyTheGenesisAllowsCode() throws Exception {
        found();
        refused(Mutator.senderRules(true));
        refused(script());
        goesOn();
    }

    /** A member that starts from a checkpoint has the rules of the others */
    @Test
    public void theRulesAreInTheCheckpoint() throws Exception {
        found(Mutator.senderRules(true));
        var at = ULong.valueOf(height.get());
        var checkpoint = Files.readAllBytes(state.getCheckpointer().apply(at).toPath());
        state.close();
        state = open("b");
        state.getBootstrapper().accept(CheckpointRestoreTest.block(at.longValue()), CheckpointRestoreTest.checkpoint(checkpoint));
        codeIsAllowed();
    }

    /** An event is published through the reserved schema */
    @Test
    public void eventsArePublished() throws Exception {
        found();
        var events = new ArrayList<SqlStateMachine.Event>();
        state.register(events::addAll);
        execute(batch("call delos_internal.publish('c', '{\"a\": 1}')"));
        assertEquals(1, events.size());
        // and the rules are in force again after it
        refused(batch("call delos_internal.publish('c', '{\"a\": 1}')", "delete from delos_internal.current"));
    }

    @Test
    public void whatIsNotReservedIsAllowed() throws Exception {
        found();
        execute(batch("create schema other", "create table other.t(id int primary key)", "insert into other.t values (1)",
                      "alter schema other rename to another", "drop schema another cascade", "create role r",
                      "set ignorecase true"));
        try (var reader = state.newConnection(); var statement = reader.createStatement()) {
            assertTrue(statement.executeQuery("select height from delos_internal.current").next());
        }
        goesOn();
    }

    private Txn call(String sql) {
        return Txn.newBuilder().setCall(new Mutator(null, state.getSession()).call(sql)).build();
    }

    private static Txn batch(String... sql) {
        return Txn.newBuilder().setBatch(Mutator.batch(sql)).build();
    }

    private void codeIsAllowed() throws Exception {
        assertEquals(2, execute(script()));
        execute(batch("create alias n for 'java.lang.System.lineSeparator'", "drop alias n"));
    }

    private int count(String from) throws SQLException {
        try (var reader = state.newConnection(); var statement = reader.createStatement();
             var rows = statement.executeQuery("select count(*) from " + from)) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private Object execute(Txn txn) throws Exception {
        var executor = state.getExecutor();
        var block = ULong.valueOf(height.incrementAndGet());
        var completion = new CompletableFuture<Object>();
        executor.beginBlock(block, DIGEST.digest(block.toString()));
        executor.execute(0, DIGEST.getOrigin(), transaction(txn), completion);
        executor.endBlock(block, DIGEST.digest(block.toString()));
        return completion.get();
    }

    private void found(Txn... more) {
        var data = new ArrayList<Transaction>();
        data.add(transaction(batch("create table t(id int primary key)", "create alias run for '" + CLASS + ".run'")));
        for (var txn : more) {
            data.add(transaction(txn));
        }
        state.getExecutor().genesis(DIGEST.getOrigin(), data);
    }

    /** It executes, makes a checkpoint, and opens again */
    private void goesOn() throws Exception {
        execute(batch("insert into t values (1)"));
        assertNotNull(state.getCheckpointer().apply(ULong.valueOf(height.get())));
        state.close();
        state = open("a");
        assertEquals(ULong.valueOf(height.get()), state.getExecutor().lastExecuted().height());
        execute(batch("insert into t values (2)"));
        assertEquals(2, count("t"));
    }

    private Txn migration() {
        return Txn.newBuilder().setMigration(MigrationTest.bookSchemaMigration()).build();
    }

    private SqlStateMachine open(String name) {
        return new SqlStateMachine(DIGEST.getOrigin(), "jdbc:h2:file:" + new File(directory, name).getAbsolutePath(),
                                   new Properties(), new File(directory, "checkpoints"));
    }

    private void refused(Txn txn) {
        var failure = (Throwable) assertThrows(ExecutionException.class, () -> execute(txn), txn::toString);
        var reasons = new StringBuilder();
        for (; failure != null; failure = failure.getCause()) {
            reasons.append(failure.getMessage()).append('\n');
        }
        var reason = reasons.toString();
        assertTrue(reason.contains("Not enough rights for object") || reason.contains("in a transaction")
                   || reason.contains("after the genesis") || reason.contains("in the genesis only"),
                   () -> txn + " failed for another reason: " + reason);
    }

    private Txn script() {
        return Txn.newBuilder()
                  .setScript(new Mutator(null, state.getSession()).callScript("test.Two", "two", SOURCE))
                  .build();
    }

    private static Transaction transaction(Txn txn) {
        return Transaction.newBuilder().setContent(txn.toByteString()).build();
    }
}
