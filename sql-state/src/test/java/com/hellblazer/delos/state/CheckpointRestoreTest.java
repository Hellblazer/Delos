/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.Checkpoint;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.CheckpointState;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.state.proto.Batch;
import com.hellblazer.delos.state.proto.Txn;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A member that has restored a checkpoint executes the blocks after it as the others do, and one that has not restored
 * the whole of it does not go on as if it had
 *
 * @author hal.hildebrand
 */
public class CheckpointRestoreTest {

    @TempDir
    File                    checkpoints;
    private SqlStateMachine member;

    static HashedBlock block(long height) {
        return new HashedBlock(DigestAlgorithm.DEFAULT,
                               Block.newBuilder().setHeader(Header.newBuilder().setHeight(height)).build());
    }

    static CheckpointState checkpoint(byte[] content) {
        MVMap<Integer, byte[]> segments = new MVStore.Builder().open().openMap("segments");
        segments.put(0, content);
        return new CheckpointState(Checkpoint.newBuilder().setCount(1).build(), segments);
    }

    private static byte[] zipped(String script) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new GZIPOutputStream(bytes)) {
            zip.write(script.getBytes());
        }
        return bytes.toByteArray();
    }

    @BeforeEach
    public void before() {
        member = stateMachine();
        member.getExecutor().genesis(DigestAlgorithm.DEFAULT.getLast(), Collections.emptyList());
    }

    @Test
    public void aCheckpointThatCannotBeReadIsAFailure() throws Exception {
        fails(new byte[] { 1, 2, 3 });
        var script = zipped("create table one(id int);");
        fails(java.util.Arrays.copyOf(script, script.length / 2));
    }

    @Test
    public void aScriptThatFailsIsAFailure() throws Exception {
        fails(zipped("create table one(id int);\ncreate table two(id nosuchtype);\ncreate table three(id int);\n"));
    }

    /**
     * What random_uuid(), rand() and current_timestamp return in a block is the same whatever this member executed before
     */
    @Test
    public void aRestoredMemberExecutesTheNextBlocksAsTheOthers() throws Exception {
        var insert = "insert into t values (%d, random_uuid(), rand(), current_timestamp)";
        var full = stateMachine();
        full.getExecutor().genesis(block(0).hash, SenderSqlTest.CODE_ALLOWED);
        execute(full, 1, "create table t(id int primary key, u uuid, r double, t timestamp with time zone)");
        execute(full, 2, insert.formatted(1));
        execute(full, 3, insert.formatted(2));
        var file = full.getCheckpointer().apply(ULong.valueOf(3));

        var joiner = stateMachine();
        joiner.getBootstrapper().accept(block(3), checkpoint(Files.readAllBytes(file.toPath())));
        assertEquals(rows(full), rows(joiner));
        for (int height = 4; height < 7; height++) {
            for (var state : List.of(full, joiner)) {
                execute(state, height, insert.formatted(2 * height), insert.formatted(2 * height + 1));
            }
            assertEquals(rows(full), rows(joiner), "after block: " + height);
        }
        assertEquals(8, rows(full).size());
    }

    /** The script of a checkpoint has them as text */
    @Test
    public void timesAreRestored() throws Exception {
        checkpointsAreEqual(List.of("create table a(id int primary key, t time(9), z time with time zone, d time default time '04:05:06')",
                                    "insert into a(id, t, z) values (1, localtime, current_time), (2, '01:02:03.000000004', '01:02:03+05:30')"),
                            List.of("insert into a(id, t) select id + 2, dateadd(hour, 1, t) from a"));
    }

    /** The members compare the hashes of their checkpoints, and what the JDK compresses to depends on the platform */
    @Test
    public void aCheckpointIsCompressedTheSameEverywhere() throws Exception {
        member.getExecutor().beginBlock(ULong.valueOf(1), block(1).hash);
        var checkpoint = Files.readAllBytes(member.getCheckpointer().apply(ULong.valueOf(1)).toPath());
        byte[] script;
        try (var zip = new GZIPInputStream(new ByteArrayInputStream(checkpoint))) {
            script = zip.readAllBytes();
        }
        var expected = new ByteArrayOutputStream();
        PortableGzip.compress(new ByteArrayInputStream(script), expected);

        assertTrue(script.length > 0);
        assertArrayEquals(expected.toByteArray(), checkpoint);
    }

    @Test
    public void aRestoreAfterAFailedOneSucceeds() throws Exception {
        var source = stateMachine();
        source.getExecutor().genesis(DigestAlgorithm.DEFAULT.getLast(), Collections.emptyList());
        var file = source.getCheckpointer().apply(ULong.valueOf(10));
        assertNotNull(file);
        fails(new byte[] { 1, 2, 3 });

        member.getBootstrapper().accept(block(10), checkpoint(Files.readAllBytes(file.toPath())));
        assertEquals(ULong.valueOf(10), member.getCurrentBlock().height());
        assertTrue(file.delete());
        assertEquals(0, checkpoints.list().length, "the script is left behind");
    }

    /** A table takes the place of one that was dropped before the checkpoint */
    @Test
    public void tablesAreInTheOrderTheyWereCreated() throws Exception {
        checkpointsAreEqual(List.of("create table a(id int primary key)", "create table b(id int primary key)",
                                    "create table c(id int primary key)", "drop table a", "drop table b"),
                            List.of("create table d(id int primary key)", "create table e(id int primary key)",
                                    "create view v as select * from e"));
    }

    /** H2 alters a table by making another, and drops the one it was */
    @Test
    public void anAlteredTableLeavesNoPlaceForTheNext() throws Exception {
        checkpointsAreEqual(List.of("create table a(id int primary key)", "create table b(id int primary key)",
                                    "alter table a add column n int"),
                            List.of("create table c(id int primary key)", "alter table b add column n int"));
    }

    @Test
    public void constraintsAreInOneOrder() throws Exception {
        var before = new ArrayList<String>();
        before.add("create table t(id int primary key, n int)");
        for (int i = 0; i < 200; i++) {
            before.add("alter table t add constraint c%d check (n > %d)".formatted(i, i));
        }
        before.addAll(allButAFew("alter table t drop constraint c"));
        checkpointsAreEqual(before, List.of("alter table t add constraint d check (n > 1000)"));
    }

    @Test
    public void schemasAreInOneOrder() throws Exception {
        var before = new ArrayList<String>();
        for (int i = 0; i < 200; i++) {
            before.add("create schema s" + i);
        }
        before.addAll(allButAFew("drop schema s"));
        checkpointsAreEqual(before, List.of("create schema another"));
    }

    @Test
    public void triggersAreInOneOrder() throws Exception {
        var before = new ArrayList<String>();
        before.add("create table t(id int primary key)");
        for (int i = 0; i < 200; i++) {
            before.add("create trigger g%d after insert on t for each row call '%s'".formatted(i, NoTrigger.class.getName()));
        }
        before.addAll(allButAFew("drop trigger g"));
        checkpointsAreEqual(before, List.of("insert into t values (1)"));
    }

    /** A script adds the primary key before the rows, whenever it was added */
    @Test
    public void rowsAreInTheOrderTheyWereInserted() throws Exception {
        checkpointsAreEqual(List.of("create table t(id int not null, n int)", "insert into t values (3, 1), (1, 2), (2, 3)",
                                    "alter table t add primary key(id)", "create table s(id int, n int)"),
                            List.of("insert into t values (0, 4)", "insert into s select * from t",
                                    "insert into s select * from t fetch first 2 rows only"));
    }

    /** The row id of a table that has an integer primary key from the start is that key */
    @Test
    public void rowIdsAreTheSame() throws Exception {
        checkpointsAreEqual(List.of("create table t(id int primary key)", "insert into t values (10), (20), (30)",
                                    "delete from t where id = 20", "create table s(r bigint, id int)"),
                            List.of("insert into s select _rowid_, id from t", "delete from t where _rowid_ = 30",
                                    "insert into s select _rowid_, id from t"));
    }

    /** H2 alters a table by making another, whose id is after those of the views on it */
    @Test
    public void viewsCanBeQueriedAfterTheirTableWasAltered() throws Exception {
        checkpointsAreEqual(List.of("create table gap(id int)", "create table t(id int)", "insert into t values (1)",
                                    "create view z as select id from t",
                                    "create view b as select 1 x where exists (select * from z)",
                                    "create view a as select x from (select x from b) q union select max(id) from z",
                                    "drop table gap", "alter table t add column m int"),
                            List.of("create table s as select * from a", "insert into s select * from b",
                                    "insert into s select * from z"));
    }

    /** The parts of a query that H2 does not look into for what a view depends on */
    @Test
    public void aViewComesAfterAllItReads() throws Exception {
        var max = "(select max(x) from zz)";
        var queries = List.of("select * from (values (" + max + ")) v(x)",
                              "select sum(x) over (order by " + max + ") x from t",
                              "select x from t fetch first " + max + " rows only",
                              "select * from table(y int = (select x from zz))",
                              "select * from unnest(array(select x from zz)) u(x)");
        var before = new java.util.ArrayList<>(List.of("create table t(x int)", "insert into t values (1)",
                                                       "create view zz as select x from t", "create table s(x int)"));
        var after = new java.util.ArrayList<String>();
        for (int i = 0; i < queries.size(); i++) {
            before.add("create view a" + i + " as " + queries.get(i));
            after.add("insert into s select * from a" + i);
        }
        checkpointsAreEqual(before, after);
    }

    /** A member that was restored does not have what the statements before set for the session */
    @Test
    public void aSettingEndsWithItsTransaction() throws Exception {
        checkpointsAreEqual(List.of("create schema app", "create table app.x(id int)", "create table x(id int)",
                                    "create table p(id int primary key)",
                                    "create table r(id int references p)", "create sequence s", "set schema app",
                                    "set @a = 5", "set default_null_ordering high", "set time zone '+05:00'",
                                    "set truncate_large_length true"),
                            List.of("insert into x values (1)", "insert into public.x values (coalesce(@a, 9))",
                                    "create table n(v varchar)",
                                    "insert into n select cast(localtime as varchar) from x"));
    }

    @Test
    public void whatATransactionSetsIsGoneInTheNext() throws Exception {
        execute(member, 1, "create table p(id int primary key)", "create table r(id int references p)",
                "create sequence s", "create table n(id int)");
        for (var set : List.of("create local temporary table n2(id int)", "set referential_integrity false",
                               "set mode MySQL", "set non_keywords value", "set @a = 1", "set autocommit true",
                               "insert into n values (next value for s)")) {
            execute(member, 2, set);
        }
        for (var fails : List.of("insert into n2 values (1)", "insert into r values (1)",
                                 "insert into n(id) values (1) on duplicate key update id = 2",
                                 "create table value(id int)", "insert into n values (current value for s)")) {
            assertThrows(java.util.concurrent.ExecutionException.class, () -> execute(member, 3, fails), fails);
        }
        assertFalse(member.connection().getAutoCommit());
    }

    /** Domains, tables and views each have names of their own */
    @Test
    public void aDomainCanHaveTheNameOfAView() throws Exception {
        checkpointsAreEqual(List.of("create domain status as int", "create table t(s status)",
                                    "insert into t values (1)", "create view status as select s from t",
                                    "create domain u as int", "create table b(x int)", "insert into b values (5)",
                                    "create view v as select cast(x as u) x from b",
                                    "create table u(n int, k int primary key)",
                                    "alter table b add constraint f foreign key(x) references u nocheck"),
                            List.of("create table s as select * from status", "insert into s select x from v",
                                    "insert into u(k) values (1)", "insert into s select k from u"));
    }

    /**
     * H2 makes them up when the constraint is added, from the name of the table and what is taken then. Statements can use
     * them, and one that takes such a name fails where it is taken
     */
    @Test
    public void theIndexesOfConstraintsKeepTheirNames() throws Exception {
        var full = stateMachine();
        full.getExecutor().genesis(block(0).hash, SenderSqlTest.CODE_ALLOWED);
        execute(full, 1, "create table p(id int primary key, v int)", "create table \"q\"\"x\"(id int primary key, b int unique)",
                "create table t(a int, b int, c int not null, constraint c primary key(c))",
                "alter table t add constraint f foreign key(a) references p",
                "alter table t add constraint f_index_u unique(b)", "alter table t add constraint r foreign key(b) references t",
                "alter table p rename to pp", "alter table t rename constraint f_index_u to u",
                "alter table t alter column b set data type bigint", "create table p(id int primary key)",
                "alter table \"q\"\"x\" rename to q");
        var restored = stateMachine();
        restored.getBootstrapper()
                .accept(block(1), checkpoint(Files.readAllBytes(full.getCheckpointer().apply(ULong.valueOf(1)).toPath())));

        var names = indexNames(full);
        assertEquals(8, names.size(), names.toString());
        assertEquals(names, indexNames(restored));

        var after = new ArrayList<String>();
        for (var name : names) {
            after.add("alter index \"" + name + "\" rename to \"renamed " + name + '"');
        }
        after.add("alter table p drop primary key");
        after.add("alter table p add primary key(id)");
        after.add("alter table t drop constraint u");
        after.add("alter table t add constraint u unique(b)");
        for (var state : List.of(full, restored)) {
            execute(state, 2, after.toArray(String[]::new));
        }
        assertEquals(indexNames(full), indexNames(restored));
        same(full, restored, 2, "after the indexes were renamed");
    }

    /** A hash map holds what is in it by when it came, and by how much the map has ever held */
    @Test
    public void theCatalogueIsInOneOrder() throws Exception {
        var before = new ArrayList<String>();
        for (int i = 99; i >= 0; i--) {
            before.add("create table t%s(id int primary key, b int unique, check(id > 0))".formatted(i));
            before.add("create sequence s%s".formatted(i));
            before.add("create domain d%s as int check(value > 0)".formatted(i));
        }
        for (int i = 0; i < 90; i++) {
            before.add("drop table t" + i);
            before.add("drop sequence s" + i);
            before.add("drop domain d" + i);
        }
        checkpointsAreEqual(before, List.of(
        "create table n(id int auto_increment primary key, name varchar)",
        "insert into n(name) select table_name from information_schema.tables",
        "insert into n(name) select column_name from information_schema.columns",
        "insert into n(name) select index_name from information_schema.indexes",
        "insert into n(name) select constraint_name from information_schema.table_constraints",
        "insert into n(name) select sequence_name from information_schema.sequences",
        "insert into n(name) select domain_name from information_schema.domains"));
    }

    /** What a sender writes there is not in the checkpoint, so it has no effect */
    @Test
    public void theMarksOfAScriptAreNotForSenders() throws Exception {
        checkpointsAreEqual(List.of("create table t(id int not null, b int) with \"DELOS_ROWS_AS_INSERTED\", "
                                    + "\"DELOS_ROWS_AS_INSERTED\"", "create index other on t(b)",
                                    "alter table t add constraint m comment 'DELOS_CONSTRAINT:0:5:0:OTHER:x' unique(b)",
                                    "alter table t add constraint n comment 'DELOS_CONSTRAINT:' unique(b, id)"),
                            List.of("alter table t add constraint u unique(b)", "alter table t add primary key(id)",
                                    "insert into t values (3, 1), (1, 2)", "create table s(id int)",
                                    "insert into s select id from t", "create index mine on t(id, b)"));
    }

    /**
     * H2 picks the index of a constraint, and the constraint that a foreign key refers to, from what is there when it is
     * added. That is something else for a member that opens its database again, or makes it of a checkpoint
     */
    @Test
    public void constraintsKeepWhatTheyUse() throws Exception {
        var name = "n".repeat(250);
        var before = new String[] { "create table p(id int not null, v int, constraint pu unique(id))",
                                    "create table own(pid int, x int, v int)", "alter table own add constraint f foreign key(pid) references p(id)",
                                    "alter table own add constraint u unique(pid)",
                                    "create table given(pid int, x int)", "create index a on given(pid)",
                                    "alter table given add constraint g foreign key(pid) references p(id)",
                                    "create index b on given(pid desc)", "alter table given add constraint gu unique(pid)",
                                    "alter table p add primary key(id)",
                                    "create table long(a int, b int, constraint \"%s\" unique(a))".formatted(name),
                                    "create table two(pid int)", "alter table two add constraint t1 foreign key(pid) references p(id)",
                                    "alter table two add constraint t2 foreign key(pid) references p(id)",
                                    "alter table two drop constraint t1", "insert into p values (2, 1), (1, 2)",
                                    "comment on constraint u is 'it''s'" };
        var after = new String[] { "drop index b", "drop index a", "alter table own alter column v set data type bigint",
                                   "alter table given alter column x set data type bigint",
                                   "alter table own drop constraint u", "alter table given drop constraint gu",
                                   "drop index a", "alter table p drop constraint pu", "alter table own drop constraint f",
                                   "alter table given drop constraint g", "alter table two drop constraint t2",
                                   "alter table p drop primary key", "drop index a",
                                   "alter table long alter column b set data type bigint" };
        var url = "jdbc:h2:file:%s/%s".formatted(checkpoints.getAbsolutePath(), UUID.randomUUID());
        var full = stateMachine();
        var stopped = new SqlStateMachine(url, new Properties(), checkpoints);
        for (var state : List.of(full, stopped)) {
            state.getExecutor().genesis(block(0).hash, SenderSqlTest.CODE_ALLOWED);
            execute(state, 1, before);
        }
        stopped.close();
        var reopened = new SqlStateMachine(url, new Properties(), checkpoints);
        try {
            var restored = stateMachine();
            restored.getBootstrapper()
                    .accept(block(1),
                            checkpoint(Files.readAllBytes(full.getCheckpointer().apply(ULong.valueOf(1)).toPath())));
            assertEquals(indexNames(full), indexNames(restored));
            for (int i = 0; i < after.length; i++) {
                var done = executes(full, 2 + i, after[i]);
                assertEquals(done, executes(restored, 2 + i, after[i]), "restored: " + after[i]);
                assertEquals(done, executes(reopened, 2 + i, after[i]), "reopened: " + after[i]);
                assertEquals(indexNames(full), indexNames(restored), "restored: " + after[i]);
                assertEquals(indexNames(full), indexNames(reopened), "reopened: " + after[i]);
                same(full, restored, 2 + i, "restored: " + after[i]);
                same(full, reopened, 2 + i, "reopened: " + after[i]);
            }
        } finally {
            reopened.close();
        }
    }

    /** A constraint can use the index of the primary key, which is not left to it when the key goes */
    @Test
    public void constraintsThatUseTheIndexOfTheKey() throws Exception {
        for (var constraint : List.of("foreign key(x) references p(id)", "unique(x)")) {
            for (var drop : List.of("drop constraint k", "drop constraint k cascade", "drop primary key")) {
                var full = stateMachine();
                full.getExecutor().genesis(block(0).hash, SenderSqlTest.CODE_ALLOWED);
                execute(full, 1, "create table p(id varchar(5) primary key)", "create table c(x varchar(5) not null, v int)",
                        "alter table c add constraint k primary key(x)", "alter table c add constraint o " + constraint,
                        "insert into p values ('a')", "insert into c values ('a', 1)");
                var what = constraint + ", " + drop;
                assertFalse(executes(full, 2, "alter table c " + drop), what);
                var restored = stateMachine();
                restored.getBootstrapper()
                        .accept(block(2),
                                checkpoint(Files.readAllBytes(full.getCheckpointer().apply(ULong.valueOf(2)).toPath())));
                var statements = List.of("insert into c values ('a', 2)", "alter table c drop constraint o",
                                         "alter table c " + drop, "insert into c values ('a', 3)");
                for (int i = 0; i < statements.size(); i++) {
                    var sql = statements.get(i);
                    assertEquals(i > 0, executes(full, 3 + i, sql), what + ": " + sql);
                    assertEquals(i > 0, executes(restored, 3 + i, sql), "restored, " + what + ": " + sql);
                    assertEquals(indexNames(full), indexNames(restored), what + ": " + sql);
                    same(full, restored, 3 + i, what + ": " + sql);
                }
            }
        }
    }

    /** What a view reads can go away, and what depends on the view must not differ by when each member finds out */
    @Test
    public void viewsThatLoseWhatTheyRead() throws Exception {
        var before = List.of("create table c(x int, z int, q int)", "create view w as select x, z from c",
                             "create view ww as select z from w", "create domain d as int",
                             "create view e as select cast(x as d) as n from c", "create schema a",
                             "create table a.t(i int, j int)", "create view v as select i from a.t",
                             "create force view early as select k from later", "insert into c values (1, 2, 3)");
        for (var statements : List.of(List.of("alter table c alter column z rename to zz", "alter table c drop column q",
                                              "alter table c alter column zz rename to z", "alter table c drop column q",
                                              "alter table c drop column z", "drop table c"),
                                      List.of("alter table c rename to cc", "alter table cc drop column z", "drop table cc"),
                                      List.of("alter view w rename to w1", "drop view w1", "drop table c"),
                                      List.of("alter domain d rename to dd", "alter table c drop column x", "drop table c"),
                                      List.of("drop domain d", "drop view w cascade", "drop table c"),
                                      List.of("alter schema a rename to b", "alter table b.t drop column i",
                                              "drop schema b restrict", "drop table b.t"),
                                      List.of("create table later(k int, l int)", "alter table later drop column k",
                                              "drop table later"))) {
            var url = "jdbc:h2:file:%s/%s".formatted(checkpoints.getAbsolutePath(), UUID.randomUUID());
            var full = stateMachine();
            var member = new SqlStateMachine(url, new Properties(), checkpoints);
            try {
                for (var state : List.of(full, member)) {
                    state.getExecutor().genesis(block(0).hash, SenderSqlTest.CODE_ALLOWED);
                    execute(state, 1, before.toArray(String[]::new));
                }
                for (int i = 0; i < statements.size(); i++) {
                    var sql = statements.get(i);
                    member.close();
                    member = new SqlStateMachine(url, new Properties(), checkpoints);
                    var restored = stateMachine();
                    restored.getBootstrapper()
                            .accept(block(1 + i),
                                    checkpoint(Files.readAllBytes(full.getCheckpointer().apply(ULong.valueOf(1 + i)).toPath())));
                    var done = executes(full, 2 + i, sql);
                    assertEquals(done, executes(restored, 2 + i, sql), "restored: " + sql);
                    assertEquals(done, executes(member, 2 + i, sql), "reopened: " + sql);
                    same(full, restored, 2 + i, "restored: " + sql);
                    same(full, member, 2 + i, "reopened: " + sql);
                }
            } finally {
                member.close();
            }
        }
    }

    private static boolean executes(SqlStateMachine state, long height, String statement) throws Exception {
        try {
            execute(state, height, statement);
            return true;
        } catch (ExecutionException e) {
            state.getExecutor().endBlock(ULong.valueOf(height), block(height).hash);
            return false;
        }
    }

    /** The first keeps the rows as they came, and the key numbers them */
    @Test
    public void aSenderCannotMarkTheOrderOfTheRows() throws Exception {
        checkpointsAreEqual(List.of("create table t(id int not null, v int) with \"DELOS_ROWS_AS_INSERTED\", "
                                    + "\"DELOS_ROWS_AS_INSERTED\"", "alter table t add primary key(id)",
                                    "insert into t values (3, 0), (1, 0), (2, 0)"),
                            List.of("insert into t values (0, 0)", "update t set v = 1 where _rowid_ = 2"));
    }

    private static List<String> indexNames(SqlStateMachine state) throws SQLException {
        var names = new ArrayList<String>();
        try (var connection = state.newConnection(); var statement = connection.createStatement();
             var result = statement.executeQuery(
             "select index_name from information_schema.indexes where table_schema = 'PUBLIC' order by 1")) {
            while (result.next()) {
                names.add(result.getString(1));
            }
        }
        return names;
    }

    /** The mark for the order of the rows goes with those a table has */
    @Test
    public void aTableKeepsItsParameters() throws Exception {
        checkpointsAreEqual(List.of("create table t(id int not null) with \"x\"", "insert into t values (3), (1)",
                                    "alter table t add primary key(id)"),
                            List.of("create table s as select id from t"));
    }

    /** A constraint without an index of its own takes one of the table, which can't be dropped then */
    @Test
    public void constraintsKeepTheirIndexes() throws Exception {
        checkpointsAreEqual(List.of("create table p(id int primary key)", "create table t(a int, b int, c int)",
                                    "alter table t add constraint f foreign key(a) references p",
                                    "alter table t add constraint u unique(b)", "create index i on t(a)",
                                    "create unique index j on t(b)", "create unique index k on t(c)",
                                    "alter table t add constraint v unique(c)"),
                            List.of("drop index i", "drop index j"));
    }

    @Test
    public void synonymsAreRestored() throws Exception {
        checkpointsAreEqual(List.of("create schema s", "create table s.t(id int)", "create synonym q for s.t"),
                            List.of("insert into q values (1)", "create view v as select * from q"));
    }

    /** Another table may have the name by which the synonym was made */
    @Test
    public void synonymsFollowTheirTable() throws Exception {
        checkpointsAreEqual(List.of("create table t(id int)", "insert into t values (1)", "create synonym q for t",
                                    "alter table t rename to o", "create table t(id int)", "insert into t values (2)",
                                    "create table u(id int)", "create view v as select id from u",
                                    "create synonym w for v", "alter view v rename to v2"),
                            List.of("create table s as select * from q", "insert into s select * from w"));
    }

    @Test
    public void grantsAreInOneOrder() throws Exception {
        checkpointsAreEqual(List.of("create schema s1", "create schema s2", "create table s2.t(id int)",
                                    "create table s1.t(id int)", "create role r", "grant select on s2.t to r",
                                    "grant select on s1.t to r"),
                            List.of("create table u(id int)"));
    }

    /** Of two indexes that cost the same H2 takes the first */
    @Test
    public void indexesAreInOneOrder() throws Exception {
        checkpointsAreEqual(List.of("create table t(a int, b int, c int)", "create table s(a int, b int, c int)",
                                    "alter table t add constraint u unique(a)", "create index i on t(b)",
                                    "insert into t select 101 - x, x, x from system_range(1, 100)"),
                            List.of("insert into s select * from t where a > 10 and b > 10"));
    }

    @Test
    public void viewsAreMadeAgainInOneOrder() throws Exception {
        checkpointsAreEqual(List.of("create table t(id int primary key)", "create table u(id int primary key)",
                                    "create view v1 as select id from t", "create view v2 as select id from t",
                                    "create or replace view v1 as select id from u",
                                    "create or replace view v1 as select id from t"),
                            List.of("alter table t add column n int before id", "create view v3 as select id from t",
                                    "alter table t add column m int"));
    }

    public static class NoTrigger implements org.h2.api.Trigger {
        @Override
        public void fire(java.sql.Connection connection, Object[] before, Object[] after) {
        }
    }

    /** Of 200, so that H2's hash map is larger than the one it makes for those that are left, and has another order */
    private static List<String> allButAFew(String drop) {
        return IntStream.range(0, 200).filter(i -> i % 20 != 3).mapToObj(i -> drop + i).toList();
    }

    /** The plan is made for the tables as they are, by a member that has executed the statement before too */
    @Test
    public void aStatementIsPlannedForTheTablesOfNow() throws Exception {
        var pick = "insert into picked(id) select t.id from t, u where u.k = t.k order by 1 - 1 fetch first 1 row only";
        var plain = "insert into picked(id) select t.id from t, u where u.k = t.k fetch first 1 row only";
        checkpointsAreEqual(List.of("create table t(id int, k int)", "create table u(id int, k int)",
                                    "create table picked(n int auto_increment, id int)",
                                    "insert into t values(1, 1), (2, 2), (3, 3)",
                                    "insert into u select x, 4 - mod(x, 3) - 1 from system_range(1, 1000)", pick, plain,
                                    "insert into t select x, 9 from system_range(100, 5000)",
                                    "delete from u where id > 2"), List.of(pick, plain));
    }

    /**
     * H2 keeps the plan of a view for ten seconds, also within a transaction, so a slow member would read by another plan
     * than the others. The one that has not read before stands for the slow one
     */
    @Test
    public void aViewIsPlannedForEachStatement() throws Exception {
        var read = "insert into %s select id from v fetch first 1 row only";
        var picked = new ArrayList<Integer>();
        for (var before : List.of(read.formatted("earlier"), "insert into earlier values(1)")) {
            var state = stateMachine();
            state.getExecutor().genesis(block(0).hash, SenderSqlTest.CODE_ALLOWED);
            execute(state, 1, "create table t(id int, k int)", "create table u(k int)", "create index t_k on t(k)",
                    "create index u_k on u(k)", "create view v as select t.id from u, t where u.k = t.k",
                    "create table earlier(id int)", "create table picked(id int)", "insert into t values(1, 5000)");
            execute(state, 2, Mutator.batch(before, "delete from t",
                                            "insert into t select x, 5001 - x from system_range(1, 5000)",
                                            "insert into u select 5001 - x from system_range(1, 3)",
                                            read.formatted("picked")));
            try (var connection = state.newConnection(); var statement = connection.createStatement();
                 var found = statement.executeQuery("select id from picked")) {
                assertTrue(found.next());
                picked.add(found.getInt(1));
            }
        }
        assertEquals(picked.getLast(), picked.getFirst());
    }

    /** H2 wrote only the names of what is below the table or the domain, and did not open the database again */
    @Test
    public void whatHasTheNameOfARenamedOneIsWrittenToo() throws Exception {
        checkpointsAreEqual(List.of("create table t(id int, k int)", "insert into t values (1, 2)",
                                    "create domain m as int check (value > 0)", "create table u(id m)",
                                    "create table d(n int, check (n > 0))", "create sequence q",
                                    "create synonym y for t", "create schema s", "create table s.p(id int primary key)",
                                    "create sequence s.q", "create table c(x int default next value for s.q)",
                                    "alter schema s rename to s2", // this one writes all, so it is the first
                                    "alter table t rename to tt", "alter table tt alter column id rename to idd",
                                    "alter table d alter column n rename to m", "alter domain m rename to mm"),
                            List.of("insert into d(m) values (3)", "insert into y values (4, 5)",
                                    "insert into u values (1)", "insert into c values (default)"));
    }

    /** Such a view stays, and says so when it is read. Its statement is kept as it was written */
    @Test
    public void aViewWhoseTableHasAnotherNameNowIsRestored() throws Exception {
        checkpointsAreEqual(List.of("create schema s", "create table s.t(id int, k int)", "create table t(id int, k int)",
                                    "create view v as select id from t", "create view w as select id from v",
                                    "create view x as select id from s.t", "create view y as select k from t",
                                    "alter table t rename to tt", "alter schema s rename to s2"),
                            List.of("create table n(id int)", "create view z as select id from tt"));
    }

    private static final List<String> TWO_WAYS = List.of("create table t(id int, k int)", "create table u(k int)",
                                                          "create index t_k on t(k)", "create index u_k on u(k)",
                                                          "insert into t values(1, 5000)");
    private static final List<String> GROWN   = List.of("delete from t",
                                                          "insert into t select x, 5001 - x from system_range(1, 5000)",
                                                          "insert into u select 5001 - x from system_range(1, 3)");
    private static final String       FIRST   = "select t.id from u, t where u.k = t.k fetch first 1 row only";

    /** A restored member plans the statement that a trigger keeps for the tables of now, so the others must too */
    @Test
    public void whatATriggerKeepsIsPlannedForEachTransaction() throws Exception {
        for (var from : List.of(FIRST, "select id from v fetch first 1 row only")) {
            var before = new ArrayList<>(TWO_WAYS);
            before.add("create view v as select t.id from u, t where u.k = t.k");
            before.add("create table picked(id int)");
            before.add("create table fires(id int primary key)");
            before.add("create trigger g after insert on fires for each row call '%s'".formatted(
            (from.equals(FIRST) ? KeepsTables.class : KeepsView.class).getName()));
            before.add("insert into fires values (1)");
            before.addAll(GROWN);
            checkpointsAreEqual(before, List.of("insert into fires values (2)"));
        }
    }

    public static class KeepsTables implements org.h2.api.Trigger {
        private java.sql.PreparedStatement kept;

        String query() {
            return FIRST;
        }

        @Override
        public void fire(java.sql.Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
            if (kept == null) {
                kept = connection.prepareStatement("insert into picked " + query());
            }
            kept.execute();
        }
    }

    public static class KeepsView extends KeepsTables {
        @Override
        String query() {
            return "select id from v fetch first 1 row only";
        }
    }

    /** That connection is one of the database's own. It closes with it */
    @Test
    public void aTriggerThatClosesItsConnectionClosesNoOther() throws Exception {
        checkpointsAreEqual(List.of("create table told(names varchar)", "create table t(id int primary key)",
                                    "create trigger g after insert on t for each row call '%s'".formatted(
                                    ClosesItsConnection.class.getName()), "alter table t rename to u",
                                    "insert into u values (1)"), List.of("insert into u values (2)"));
    }

    /** A trigger is told the names of its table and schema once, when it is made, and those can change after it */
    @ParameterizedTest
    @ValueSource(strings = { "alter table s.t rename to s.u", "alter table s.t add column c int",
                             "alter table s.t alter column n varchar", "alter table s.t drop column n",
                             "alter table s.t alter column n rename to m", "alter schema s rename to z" })
    public void aTriggerIsToldTheNamesOfItsTable(String change) throws Exception {
        var into = change.contains("rename to s.u") ? "s.u" : change.contains("rename to z") ? "z.t" : "s.t";
        checkpointsAreEqual(List.of("create schema s", "create table told(names varchar)",
                                    "create table s.t(id int primary key, n int)",
                                    "create trigger s.g after insert on s.t for each row call '%s'".formatted(
                                    SaysNames.class.getName()), "insert into s.t(id) values (1)", change),
                            List.of("insert into %s(id) values (2)".formatted(into)));
    }

    /** Its object is made anew after a change of names, at the next call. The drop can come before that */
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = { "alter table s.t rename to s.u; drop trigger s.g",
                                          "alter table s.t rename to s.u; drop table s.u",
                                          "alter table s.t add column c int; drop trigger s.g",
                                          "alter schema s rename to z; drop trigger z.g",
                                          "alter schema s rename to z; drop schema z cascade" })
    public void aTriggerIsToldOfItsDrop(String change, String drop) throws Exception {
        isToldOfTheDrop(SaysDropped.class, change, drop);
    }

    /** The new object cannot be made any more then */
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = { "alter table s.t rename to s.u; drop table s.u",
                                          "alter table s.t rename to s.u; drop trigger s.g",
                                          "alter table s.t add column c int; drop schema s cascade" })
    public void aTriggerThatReadsAtItsStartIsToldOfItsDrop(String change, String drop) throws Exception {
        isToldOfTheDrop(ReadsAtTheStart.class, change, "drop table read", drop);
    }

    /** Whoever drops it holds the lock that its init waits for */
    @Test
    public void aTriggerThatCreatesATableAtItsStartIsToldOfItsDrop() throws Exception {
        isToldOfTheDrop(CreatesAtTheStart.class, "alter table s.t rename to s.u", "drop trigger s.g");
    }

    private void isToldOfTheDrop(Class<?> trigger, String change, String... drop) throws Exception {
        checkpointsAreEqual(List.of("create schema s", "create table told(names varchar)", "create table read(id int)",
                                    "create table s.t(id int primary key, n int)",
                                    "create trigger s.g after insert on s.t for each row call '%s'".formatted(
                                    trigger.getName()), change), List.of(drop));
    }

    public static class SaysDropped implements org.h2.api.Trigger {
        private java.sql.Connection connection;

        @Override
        public void init(java.sql.Connection connection, String schema, String trigger, String table, boolean before,
                         int type) throws SQLException {
            this.connection = connection;
        }

        @Override
        public void fire(java.sql.Connection connection, Object[] oldRow, Object[] newRow) {
        }

        @Override
        public void remove() throws SQLException {
            try (var insert = connection.createStatement()) {
                insert.execute("insert into told values ('dropped')");
            }
        }
    }

    public static class ReadsAtTheStart extends SaysDropped {
        @Override
        public void init(java.sql.Connection connection, String schema, String trigger, String table, boolean before,
                         int type) throws SQLException {
            super.init(connection, schema, trigger, table, before, type);
            try (var query = connection.createStatement()) {
                query.executeQuery("select count(*) from read");
            }
        }
    }

    public static class CreatesAtTheStart extends SaysDropped {
        @Override
        public void init(java.sql.Connection connection, String schema, String trigger, String table, boolean before,
                         int type) throws SQLException {
            super.init(connection, schema, trigger, table, before, type);
            try (var create = connection.createStatement()) {
                create.execute("create table if not exists read(id int)");
            }
        }
    }

    public static class ClosesItsConnection extends SaysNames {
        private java.sql.Connection connection;

        @Override
        public void init(java.sql.Connection connection, String schema, String trigger, String table, boolean before,
                         int type) throws SQLException {
            super.init(connection, schema, trigger, table, before, type);
            this.connection = connection;
        }

        @Override
        public void close() throws SQLException {
            connection.close();
        }
    }

    public static class SaysNames implements org.h2.api.Trigger {
        private String names;

        @Override
        public void init(java.sql.Connection connection, String schema, String trigger, String table, boolean before,
                         int type) throws SQLException {
            names = "%s %s %s %s %s".formatted(schema, trigger, table, before, type);
            try (var columns = connection.getMetaData().getColumns(null, schema, table, "%")) {
                while (columns.next()) {
                    names += " " + columns.getString("COLUMN_NAME");
                }
            }
        }

        @Override
        public void fire(java.sql.Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
            try (var insert = connection.prepareStatement("insert into told values (?)")) {
                insert.setString(1, names);
                insert.execute();
            }
        }
    }

    /** The queries of a WITH clause are part of the statement of the view, and what they read is what the view reads */
    @Test
    public void aViewWithAWithClauseIsRestored() throws Exception {
        var views = List.of("with c as (select id from zz) select * from c",
                            "with recursive r(id) as (select id from t where p is null union all "
                            + "select t.id from r, t where t.p = r.id) select * from r",
                            "select * from (with c as (select id from t) select * from c)",
                            "with c(n) as (select max(id) from zz), d as (select n + 1 id from c) select c.n from c, d "
                            + "where d.id > c.n", "select id from t where id in (with c as (select id from zz) select * from c)",
                            "with \"C c\"(\"i d\") as (select max(id) from zz) select \"i d\" from \"C c\"");
        var before = new ArrayList<>(List.of("create table t(id int, p int)", "insert into t values (1, null), (2, 1)",
                                             "create view zz as select id from t", "create table s(id int)",
                                             "create table c(id int)", "insert into c values (77)"));
        var after = new ArrayList<String>();
        for (int i = 0; i < views.size(); i++) {
            before.add("create view a" + i + " as " + views.get(i));
            after.add("insert into s select * from a" + i);
        }
        after.add("drop table c");
        checkpointsAreEqual(before, after);
        before.add("alter table t add column m int before id"); // makes the table again, with an id after those of the views
        checkpointsAreEqual(before, after);
        before.add("alter table t alter column id rename to n");
        checkpointsAreEqual(before, List.of("create table n(id int)", "drop view zz cascade", "create view v as select n from t"));
        before.set(before.size() - 1, "alter table t rename to t2");
        checkpointsAreEqual(before, List.of("create table t(id int, p int)", "create view v as select id from t"));
        // a table can get the name of the query, and is not what the view reads then
        checkpointsAreEqual(List.of("create table t(id int)", "insert into t values (1)", "create table s(id int)",
                                    "create view v as with c as (select id from t) select id from c",
                                    "create table c(id int)", "insert into c values (2)", "alter table t add column m int"),
                            List.of("insert into s select id from v", "insert into s select 100 / (2 - id) from v"));
    }

    /** What H2 makes for a WITH clause while it reads a statement that is wrong does not stay */
    @Test
    public void aViewWithAWrongWithClauseLeavesNothing() throws Exception {
        for (var refused : List.of("create view v as with c as (select id from t), d as (select id from nosuch) "
                                   + "select * from c", "create view v as with c as (select id from t) select from where",
                                   "create view v as with recursive r(id) as (select id from t union all "
                                   + "select nosuch from r) select * from r")) {
            var full = stateMachine();
            full.getExecutor().genesis(block(0).hash, SenderSqlTest.CODE_ALLOWED);
            execute(full, 1, "create table t(id int, p int)", "insert into t values (1, null), (2, 1)");
            assertThrows(ExecutionException.class, () -> execute(full, 2, refused), refused);
            // the names are free, and nothing holds the table
            execute(full, 3, "create table c(id int)", "create table d(id int)", "create table r(id int)",
                    "alter table t rename to t2");
            var content = Files.readAllBytes(full.getCheckpointer().apply(ULong.valueOf(3)).toPath());
            stateMachine().getBootstrapper().accept(block(3), checkpoint(content));
        }
    }

    /** The table or view that the query reads can have another name, or be another, by the time that a member restores it */
    @ParameterizedTest
    @ValueSource(strings = { "(with c as (select id from t) select max(id) from c)", "(select max(id) from t)",
                             "(coalesce((select max(id) from t), 1))", "(array(select id from t)[1])",
                             "(case when exists (select 1 from t) then 1 else 2 end)",
                             "(case when 1 = any(array(select id from t)) then 1 else 2 end)",
                             "(case when 1 = any(array(values (1), (2))) then 1 else 2 end)" })
    public void aStoredExpressionWithAQueryIsRefused(String with) throws Exception {
        var create = List.of("create table t(id int)", "insert into t values (1)", "create table u(id int, n int)",
                             "create domain d as int");
        var accepted = new ArrayList<String>();
        for (var refused : List.of("create table x(id int check (id in (with c as (select 1) select * from c)))",
                                   "create table x(id int check (id in (select id from t)))",
                                   "create table x(id int, check (id < 9 + (select count(*) from x)))",
                                   "create table x(id int, check (id > " + with + "))",
                                   "create table x(id int default " + with + ")",
                                   "create table x(id int, n int on update " + with + ")",
                                   "create table x(id int, n int generated always as (id + " + with + "))",
                                   "create domain x as int check (value in " + with + ")",
                                   "create domain x as int default " + with,
                                   "create domain x as int on update " + with,
                                   "alter table u add check (id in " + with + ")",
                                   "alter table u add column m int default " + with,
                                   "alter table u alter column n set default " + with,
                                   "alter table u alter column n set on update " + with,
                                   "alter domain d add check (value in " + with + ")",
                                   "alter domain d set default " + with, "alter domain d set on update " + with)) {
            var full = stateMachine();
            full.getExecutor().genesis(block(0).hash, SenderSqlTest.CODE_ALLOWED);
            execute(full, 1, create.toArray(String[]::new));
            try {
                execute(full, 2, refused);
                accepted.add(refused);
            } catch (ExecutionException e) {
                // as it should be, and nothing of it stays
                execute(full, 3, "create table c(id int)", "create table x(id int)", "insert into u(id) values (7)",
                        "update u set id = 8", "alter table t rename to t2", "create domain x as int");
                var content = Files.readAllBytes(full.getCheckpointer().apply(ULong.valueOf(3)).toPath());
                var restored = stateMachine();
                restored.getBootstrapper().accept(block(3), checkpoint(content));
                for (var state : List.of(full, restored)) {
                    execute(state, 4, "insert into u(id) values (9)");
                }
                same(full, restored, 4, refused);
            }
        }
        assertEquals(List.of(), accepted);
    }

    @Test
    public void aStatementWithAWithClauseIsNotAffected() throws Exception {
        checkpointsAreEqual(List.of("create table t(id int)", "insert into t values (1), (2)",
                                    "create table u as with c as (select id from t) select id from c"),
                            List.of("insert into u with c as (select id + 5 as id from t) select id from c",
                                    "create table c(id int)"));
    }

    @Test
    public void aDomainThatUsesASequenceAConstantOrAFunctionIsRestored() throws Exception {
        checkpointsAreEqual(List.of("create sequence q", "create constant k value 3",
                                    "create alias next as 'int next(int a) { return a + 1; }'",
                                    "create domain base as int default next(next value for q) on update k "
                                    + "check value > 0",
                                    "create domain heir as base", "create table t(id int, n base, m heir)",
                                    "insert into t(id) values (1)"),
                            List.of("insert into t(id) values (2)", "update t set id = 5 where id = 1"));
    }

    /** Members with the same state certify one checkpoint, however each has configured its own database */
    @Test
    public void howAMemberConfiguresItsDatabaseIsNotInTheCheckpoint(@TempDir File databases) throws Exception {
        var inMemory = stateMachine();
        var onDisk = new SqlStateMachine(
        ("jdbc:h2:file:%s/other;CACHE_SIZE=4096;WRITE_DELAY=100;RETENTION_TIME=1000;TRACE_MAX_FILE_SIZE=2;DEFAULT_LOCK_TIMEOUT=3000"
        + ";LOCK_MODE=0;MAX_LENGTH_INPLACE_LOB=100;MAX_MEMORY_UNDO=10;DEFAULT_TABLE_TYPE=MEMORY").formatted(databases.getAbsolutePath()), new Properties(), checkpoints);
        try {
            for (var state : List.of(inMemory, onDisk)) {
                state.getExecutor().genesis(block(0).hash, SenderSqlTest.CODE_ALLOWED);
                execute(state, 1, "create table t(id int)", "insert into t values (1)", "set ignore_catalogs true");
            }
            same(inMemory, onDisk, 1, "with other settings");
            assertTrue(script(onDisk, 1).contains("SET IGNORE_CATALOGS"), "a setting that is part of the state is left out");
        } finally {
            onDisk.close();
        }
    }

    /** H2 keeps the statements that made it in the file, and runs them again in an order of its own */
    @Test
    public void aMemberOpensItsDatabaseAgain(@TempDir File databases) throws Exception {
        var url = "jdbc:h2:file:%s/again".formatted(databases.getAbsolutePath());
        var create = new String[] { "create sequence q", "create constant k value 3",
                                    "create domain d as int default next value for q check value < k * 100",
                                    "create table t(id int, n d)", "insert into t(id) values (1)",
                                    "create view v as select n from t" };
        var stayed = stateMachine();
        var stopped = new SqlStateMachine(url, new Properties(), checkpoints);
        for (var state : List.of(stayed, stopped)) {
            state.getExecutor().genesis(block(0).hash, SenderSqlTest.CODE_ALLOWED);
            execute(state, 1, create);
        }
        stopped.close();
        var restarted = new SqlStateMachine(url, new Properties(), checkpoints);
        try {
            for (var state : List.of(stayed, restarted)) {
                execute(state, 2, "insert into t(id) values (2)");
            }
            same(stayed, restarted, 2, "restarted");
        } finally {
            restarted.close();
        }
    }

    /** One of these in the state would mean that no member can restore a checkpoint again, or that a restarted one differs */
    @Test
    public void whatCannotBeRestoredIsRefused() throws Exception {
        execute(member, 1, "create table t(id int)", "create domain fine as int");
        for (var refused : List.of("create materialized view m as select id from t",
                                   "create domain d as int default (select max(id) from t)",
                                   "create global temporary table g(id int)", "create temp table g(id int)",
                                   "create memory table g(id int) not persistent",
                                   "alter domain fine set default (select max(id) from t)",
                                   "alter domain fine set on update (select max(id) from t)")) {
            assertThrows(ExecutionException.class, () -> execute(member, 2, refused), refused);
        }
        assertNotNull(script(member, 2));
    }

    private SqlStateMachine restored(List<String> statements) throws Exception {
        var full = stateMachine();
        full.getExecutor().genesis(block(0).hash, SenderSqlTest.CODE_ALLOWED);
        execute(full, 1, statements.toArray(String[]::new));
        var restored = stateMachine();
        restored.getBootstrapper()
                .accept(block(1), checkpoint(Files.readAllBytes(full.getCheckpointer().apply(ULong.valueOf(1)).toPath())));
        return restored;
    }

    /** The checkpoint of one that has executed everything, and of one restored between the statements */
    private void checkpointsAreEqual(List<String> before, List<String> after) throws Exception {
        var full = stateMachine();
        full.getExecutor().genesis(block(0).hash, SenderSqlTest.CODE_ALLOWED);
        execute(full, 1, before.toArray(String[]::new));
        var restored = stateMachine();
        restored.getBootstrapper()
                .accept(block(1), checkpoint(Files.readAllBytes(full.getCheckpointer().apply(ULong.valueOf(1)).toPath())));
        for (var state : List.of(full, restored)) {
            execute(state, 2, after.toArray(String[]::new));
        }
        same(full, restored, 2, "after the next block");

        // nor does a member differ that stopped and opened its database again
        var url = "jdbc:h2:file:%s/%s".formatted(checkpoints.getAbsolutePath(), UUID.randomUUID());
        var stopped = new SqlStateMachine(url, new Properties(), checkpoints);
        stopped.getExecutor().genesis(block(0).hash, SenderSqlTest.CODE_ALLOWED);
        execute(stopped, 1, before.toArray(String[]::new));
        stopped.close();
        var reopened = new SqlStateMachine(url, new Properties(), checkpoints);
        try {
            execute(reopened, 2, after.toArray(String[]::new));
            same(full, reopened, 2, "after a restart and the next block");
        } finally {
            reopened.close();
        }
    }

    /**
     * H2 counts the changes of a table from when it was opened, and what it finds after so many would be in the script. The
     * version we build takes no statistics even without the setting that turns them off, so this guards against another one.
     */
    @Test
    public void statisticsDoNotDependOnWhenAMemberStarted(@TempDir File databases) throws Exception {
        var url = "jdbc:h2:file:%s/restarted".formatted(databases.getAbsolutePath());
        var full = new SqlStateMachine(url.replace("restarted", "full"), new Properties(), checkpoints);
        var restarted = new SqlStateMachine(url, new Properties(), checkpoints);
        for (var state : List.of(full, restarted)) {
            state.getExecutor().genesis(block(0).hash, SenderSqlTest.CODE_ALLOWED);
            execute(state, 1, "create table t(id int primary key, n int)",
                    "insert into t select x, mod(x, 7) from system_range(1, 1500)", "delete from t where id <= 400");
        }
        var restored = new SqlStateMachine(url.replace("restarted", "restored"), new Properties(), checkpoints);
        restored.getBootstrapper()
                .accept(block(1), checkpoint(Files.readAllBytes(full.getCheckpointer().apply(ULong.valueOf(1)).toPath())));
        restarted.close();
        restarted = new SqlStateMachine(url, new Properties(), checkpoints);
        try {
            for (var state : List.of(full, restored, restarted)) {
                execute(state, 2, "insert into t select x, mod(x, 7) from system_range(1501, 1700)");
            }
            same(full, restored, 2, "restored from a checkpoint");
            same(full, restarted, 2, "restarted");
        } finally {
            full.close();
            restored.close();
            restarted.close();
        }
    }

    private static void same(SqlStateMachine a, SqlStateMachine b, long height, String when) throws Exception {
        var first = script(a, height).split("\n");
        var second = script(b, height).split("\n");
        for (int i = 0; i < Math.min(first.length, second.length); i++) {
            assertEquals(first[i], second[i], "line: " + i + " " + when);
        }
        assertEquals(first.length, second.length, when);
    }

    private static String script(SqlStateMachine state, long height) throws Exception {
        var file = state.getCheckpointer().apply(ULong.valueOf(height));
        try (var zip = new GZIPInputStream(Files.newInputStream(file.toPath()))) {
            return new String(zip.readAllBytes());
        }
    }

    private static void execute(SqlStateMachine state, long height, String... statements) throws Exception {
        execute(state, height, Arrays.stream(statements).map(Mutator::batch).toArray(Batch[]::new));
    }

    /** Each batch is a transaction */
    private static void execute(SqlStateMachine state, long height, Batch... statements) throws Exception {
        var executor = state.getExecutor();
        executor.beginBlock(ULong.valueOf(height), block(height).hash);
        for (int i = 0; i < statements.length; i++) {
            var transaction = Transaction.newBuilder()
                                         .setContent(Txn.newBuilder()
                                                        .setBatch(statements[i])
                                                        .build()
                                                        .toByteString())
                                         .build();
            var done = new CompletableFuture<Object>();
            executor.execute(i, block(1000 * height + i).hash, transaction, done);
            done.get(10, TimeUnit.SECONDS);
        }
        executor.endBlock(ULong.valueOf(height), block(height).hash);
    }

    private static List<String> rows(SqlStateMachine state) throws Exception {
        var rows = new ArrayList<String>();
        try (var connection = state.newConnection(); var statement = connection.createStatement();
             var results = statement.executeQuery("select id, u, r, t from t order by id")) {
            while (results.next()) {
                rows.add("%s %s %s %s".formatted(results.getInt(1), results.getString(2), results.getDouble(3),
                                                 results.getString(4)));
            }
        }
        return rows;
    }

    private void fails(byte[] content) {
        var before = member.getCurrentBlock();
        assertThrows(IllegalStateException.class,
                     () -> member.getBootstrapper().accept(block(10), checkpoint(content)));
        assertEquals(before, member.getCurrentBlock());
        assertEquals(0, java.util.stream.Stream.of(checkpoints.list()).filter(f -> f.endsWith(".sql")).count(),
                     "the script is left behind");
    }

    private SqlStateMachine stateMachine() {
        return new SqlStateMachine("jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID()), new Properties(),
                                   checkpoints);
    }
}
