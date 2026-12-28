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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Random transactions count the same on a member that ran all of them and on members that restored a checkpoint somewhere
 * on the way
 *
 * @author hal.hildebrand
 */
public class SameWorkTest {
    private static final DigestAlgorithm DIGEST       = DigestAlgorithm.DEFAULT;
    private static final int             TRANSACTIONS = Boolean.getBoolean("large_tests") ? 2_000 : 300;

    private static final String[] SCHEMA = {
    "create table t(id bigint generated always as identity primary key, n int, s varchar, d decimal(30, 5))",
    "create index tn on t(n)", "create index ts on t(s, n)",
    "create table u(id int primary key, c clob, b blob, j json, a int array, g geometry, ci varchar_ignorecase, "
    + "l int generated always as (id * 2))",
    "create table f(id int auto_increment(100, 7) primary key, t bigint, foreign key (t) references t(id) on delete cascade)",
    "create sequence q", "create sequence qn no cache", "create sequence qc cache 5 increment by -3",
    "create sequence qy minvalue 1 maxvalue 50 cycle", "create view v as select n, count(*) k, max(s) m from t group by n",
    "create view w as select u.id, u.ci, t.s from u join t on t.n = u.id",
    "create domain dm as varchar(100) check (length(value) < 90)", "create table e(x dm, y numeric(20, 2))",
    "create table o(id uuid default random_uuid() primary key, at timestamp default current_timestamp, k int, r double default rand(), "
    + "m enum('a', 'b', 'c'), unique(k))", "create schema z", "create table z.t(id int primary key, h varchar(5000))" };

    /** # is a random number up to 60, and % one up to 5 */
    private static final String[] STATEMENTS = {
    "insert into t(n, s, d) values(#, 'row #', #.#)", "insert into t(n, s) select x, 'r' || x from system_range(#, 60)",
    "update t set n = #, s = s || '.' where id = #", "update t set d = d * 1.# where n < %", "delete from t where id = #",
    "delete from t where n = % and id > #", "merge into u(id, ci) key(id) values(#, 'Mixed #')",
    "update u set c = repeat('c', # * 300), b = cast(repeat('b', # * 200) as varbinary) where id < #",
    "update u set j = json '{\"a\": [#, #, {\"b\": #}], \"c\": \"#\"}' where id = #",
    "update u set a = array[#, #, #], g = 'POLYGON ((0 0, # 0, 9 9, 0 0))' where id > #",
    "update u set g = 'GEOMETRYCOLLECTION (POINT (# #), GEOMETRYCOLLECTION (POINT (1 #)))' where id = #",
    "insert into f(t) select id from t where n = #", "insert into f(t) values(#)", "delete from f where id > #0",
    "insert into e values(repeat('x', #), next value for q)", "insert into e select 'y', next value for qn from system_range(1, #)",
    "insert into e select 'z', next value for qc from system_range(1, #)", "insert into e values('c', next value for qy)",
    "update e set y = y + next value for q where y < #", "delete from e where y > #", "alter sequence q restart with #",
    "alter table t alter column id restart with #000", "alter sequence qc cache #", "create index if not exists i% on t(d, n)",
    "drop index if exists i%", "create table if not exists x%(id int primary key, r row(a int, b varchar))",
    "insert into x% select x, row(x, 'x' || x) from system_range(#, 60) where x not in (select id from x%)",
    "drop table if exists x%", "alter table x% add column if not exists z% int default #", "alter table e add column if not exists k% int",
    "alter table e drop column if exists k%", "alter table e add column if not exists g% bigint auto_increment unique",
    "alter table e add column if not exists g% int default # check (g% < 55)", "alter table e drop column if exists g%",
    "alter table e add column if not exists g% bigint default # references t on delete set null",
    "alter table t add column if not exists h% int default 7 constraint th% unique",
    "alter table t drop column if exists h%", "alter table f alter column id set data type int",
    "alter table f alter column id set data type bigint", "alter table o alter column k set data type decimal(9, %)",
    "alter table o alter column k set data type int", "create sequence if not exists s% start with #",
    "drop sequence if exists s%", "create table if not exists i%(id int auto_increment primary key, n int unique)",
    "insert into i%(n) values(#)", "drop table if exists i%", "truncate table e", "truncate table e restart identity", "analyze", "analyze table t",
    "comment on table t is 'comment #'", "create or replace view y as select * from v where n > #",
    "alter table e rename to e2; alter table e2 rename to e", "alter table t alter column n rename to n2; alter table t alter column n2 rename to n",
    "alter table u alter column ci set data type varchar(200); alter table u alter column ci set data type varchar_ignorecase", "alter table o add constraint if not exists oc% check (k < 900)",
    "alter table o drop constraint if exists oc%", "alter table t alter column s selectivity #", "alter table f drop constraint if exists fk",
    "alter table f add constraint if not exists fk foreign key (t) references t(id) on delete set null",
    "insert into o(k) values(#)", "insert into o(k, m) select x * 10, 'b' from system_range(#, 60)", "delete from o where k > #",
    "update o set r = rand(), id = random_uuid(), at = current_timestamp where k < #0",
    "merge into z.t using t on z.t.id = t.n when matched then update set h = h || t.s when not matched then insert values(t.n, 'z')",
    "merge into z.t a using (select n, count(*) k from t group by n) b on a.id = b.n when matched and b.k > % then delete "
    + "when not matched then insert values(b.n, repeat('h', b.k))",
    "insert into z.t values(#, repeat('h', #0))", "create or replace view z.v as select id, length(h) l from z.t where id < #",
    "drop view if exists z.v", "drop view if exists y", "set @v = #", "update t set n = coalesce(@v, 1) where id = #",
    "execute immediate 'insert into z.t values(#, ''i'')'", "alter schema z rename to z2; alter schema z2 rename to z",
    "create local temporary table if not exists lt(a int)", "insert into lt values(#)", "drop table if exists lt",
    "create table if not exists p(a int, b int, primary key(a, b)) as select x, mod(x, %) from system_range(1, #)",
    "drop table if exists p", "insert into p select a + #, b from p", "create unique index if not exists up on p(b, a desc)",
    "create domain if not exists d% as int default #", "drop domain if exists d% cascade", "alter domain dm rename to dm2; alter domain dm2 rename to dm",
     "savepoint sp", "commit", "rollback", "set schema z; set schema public",
    "select * from z.v", "select k, m, count(*) over (order by k) from o", "select id from o", "select max(r) from o",
    "select * from p where b = %", "select @v", "select * from lt", "select x, avg(y) from e group by x having count(*) > %",
    "select * from t where id in (select t from f) and n not in (select k from o where k is not null)",
    "select * from t natural join (select n, max(id) id from t group by n) order by n desc limit % offset %",
    "select column_name, selectivity from information_schema.columns where table_name = 'T' and selectivity > 0",
    "explain select * from t join u on t.n = u.id join o on o.k = t.n", "select regexp_replace(s, '[0-9]+', '#') from t",
    "select count(*), sum(d) from t", "select * from v order by m", "select * from w where ci = 'mixed #'",
    "select n, listagg(s, ',') within group (order by id) from t group by n", "select (j).a, (j).c from u where id = #",
    "select id from u where g && cast('POINT (# #)' as geometry)", "select a[1], cardinality(a) from u order by a desc",
    "select x, y from e union select s, n from t order by 1, 2", "select distinct s from t where s like '%#%' order by s",
    "select t.id, f.id from t left join f on f.t = t.id where t.n between % and #", "select next value for q",
    "select sum(length(c)), max(b) from u", "select id, rank() over (partition by n order by d) from t",
    "with recursive r(i) as (select 1 union all select i + 1 from r where i < #) select sum(i) from r",
    "select table_name from information_schema.tables where table_schema = 'PUBLIC'",
    "select sequence_name from information_schema.sequences", "select l from u where l > # order by l" };

    private final List<SqlStateMachine>        states = new ArrayList<>();
    private final Map<SqlStateMachine, String> urls   = new HashMap<>();

    @TempDir
    private File directory;

    @AfterEach
    public void stop() {
        states.forEach(SqlStateMachine::close);
    }

    /** A sender may do 10 million steps, and with the odd seeds so few that some transactions are refused halfway */
    @ParameterizedTest
    @ValueSource(longs = { 1, 2, 3, 4 })
    public void membersInMemoryCountTheSame(long seed) throws Exception {
        run(seed, false);
    }

    /** The members have their database on disk. One of them is closed and started again now and then */
    @ParameterizedTest
    @ValueSource(longs = { 5, 6 })
    public void membersOnDiskCountTheSame(long seed) throws Exception {
        run(seed, true);
    }

    /** A schema, and changes of it that take several steps. Some of them fail for the data */
    private static final String[] TABLES = {
    "create sequence q", "create table p(id int primary key, u int constraint pu unique)",
    "create table c(id int generated by default as identity, pid int references p, n int default 3, "
    + "s varchar default 'x' not null, k int on update 4, constraint ck check (k < 100), constraint cu unique(s, id))",
    "create index ci on c(n, s)", "create table a(a int, b int default next value for q)", "create synonym syn for p",
    "insert into p values(1, 1), (2, 2)", "insert into c(pid, k) values(1, 1), (2, 2)", "insert into a(a) values(5), (6)",
    "create view v as select id, n from c" };

    private static final String[] CHANGES = {
    "create sequence q2", "analyze", "alter table c alter column id set data type bigint",
    "alter table c alter column id set data type smallint", "alter table c alter column id set data type date",
    "alter table c alter column s set data type char(5)", "alter table c alter column s set data type int",
    "alter table c alter column s int invisible", "alter table a alter column b set data type varchar",
    "alter table a alter column a bigint auto_increment", "alter table c alter column id drop identity",
    "alter table c drop column k", "alter table c drop column pid", "alter table c drop column id", "alter table p drop column u",
    "alter table a add column c int auto_increment", "alter table a add column c bigint auto_increment unique",
    "alter table a add column c int generated always as identity primary key", "alter table a add column c int default 5 unique",
    "alter table a add column c int default 5 primary key", "alter table a add column c int references p",
    "alter table a add column c int default 5 references p", "alter table a add column c int default 1 check (a.c > 0)",
    "alter table a add column (c int default 1, d int default 5 unique)", "alter table p add column up int references p",
    "alter table p add column up int constraint pk references syn(u) on delete set null",
    "alter table a add column c int constraint ck unique",
    "create table n(a int generated always as identity primary key, b int references p, c int unique check (c > 0))",
    "create table n as select 1 / (n - 3) x from c" };

    /**
     * A change of the schema is refused at each point, or fails. A member that goes on then has the same schema as one that
     * is started again, which has it from its store
     */
    @ParameterizedTest
    @MethodSource("changes")
    public void aChangeRefusedLeavesTheSchemaAsItIsStored(String change) throws Exception {
        final int limit = 20_000;
        var member = machine(true);
        member.getExecutor()
              .genesis(DIGEST.getOrigin(), List.of(transaction(Mutator.senderRules(true, limit, 0))));
        for (int i = 0; i < TABLES.length; i++) {
            assertTrue(execute(member, i + 1, List.of(TABLES[i])).endsWith("done"), TABLES[i]);
        }
        int refused = 0;
        for (int left = 50, height = TABLES.length + 1; left < limit; left += change.equals("analyze") ? 7 : 97, height++) {
            // the steps before the change. The sequence is drawn so that it is to be stored when the member stops
            var did = execute(member, height, List.of("set @v = (select sum(x) from system_range(1, " + (limit - left) + "))"
                                                      + " + next value for q", change));
            var after = schema(member, height);
            member = startedAgain(member);
            assertEquals(after, schema(member, height), change + ", with " + left + " steps left: " + did);
            if (!did.contains("More than")) {
                assertTrue(refused > 0, "Not refused: " + change);
                return;
            }
            refused++;
        }
        fail("Always refused: " + change);
    }

    /** What a refused transaction did with sequences is taken back in the store, and in memory as well */
    @Test
    public void aSequenceOfARefusedTransactionIsGone() throws Exception {
        var member = machine(true);
        member.getExecutor()
              .genesis(DIGEST.getOrigin(), List.of(transaction(batch(List.of("create sequence a", "create table t(v bigint)",
                                                                             "create table i(id int generated by default as identity, n int)")))));
        assertTrue(execute(member, 1, List.of("create sequence s start with 5", "insert into t values(next value for s)",
                                              "insert into t values('not a number')")).contains("refused"));
        assertTrue(execute(member, 2, List.of("alter table i alter column id set generated always",
                                              "insert into t values('not a number')")).contains("refused"));
        assertTrue(execute(member, 3, List.of("insert into t values(next value for s)")).contains("\"S\" not found"));
        assertTrue(execute(member, 4, List.of("create sequence s2", "savepoint sp", "create sequence s3", "rollback to savepoint sp",
                                              "insert into t values(next value for s2)")).endsWith("done"));
        assertTrue(execute(member, 5, List.of("insert into t values(next value for s3)")).contains("\"S3\" not found"));
        var before = schema(member, 5);
        member = startedAgain(member);
        assertEquals(before, schema(member, 5));
        assertTrue(execute(member, 6, List.of("insert into i(id) values(7)", "create sequence s start with 9",
                                              "insert into t values(next value for s)", "insert into t values(next value for s2)"))
                   .endsWith("done"));
        try (var connection = member.newConnection(); var query = connection.createStatement();
             var results = query.executeQuery("select listagg(v, ',') within group (order by v) from t")) {
            assertTrue(results.next());
            assertEquals("1,2,9", results.getString(1));
        }
    }

    private static Stream<String> changes() {
        return Stream.of(CHANGES);
    }

    /** Without what is written for each block */
    private static List<String> tables(SqlStateMachine member, int height) throws Exception {
        var tables = new ArrayList<String>();
        boolean internal = false;
        for (var line : schema(member, height)) {
            internal |= line.contains("DELOS_INTERNAL");
            if (!internal) {
                tables.add(line.replaceAll(" RESTART WITH \\d+", "").strip()); // a value that is drawn stays drawn
            }
            internal &= !line.stripTrailing().endsWith(";");
        }
        return tables;
    }

    /** Each fails for the data, at another point */
    @ParameterizedTest
    @ValueSource(strings = { "alter table d alter column s varchar(20) not null", "alter table d alter column s int not null",
                             "alter table d alter column n bigint auto_increment not null",
                             "alter table d alter column n int sequence q not null", "alter table d alter column n int sequence q",
                             "alter table d add column (c int sequence q, e int default 5 unique)",
                             "alter table d add column (c int auto_increment, e int default 5 unique)",
                             "alter table p add column e int default 5 unique", "alter table p alter column u set data type date" })
    public void aChangeThatFailsForTheDataChangesNothing(String change) throws Exception {
        var member = machine(true);
        genesis(member, "create sequence q start with 40", "create table p(id int primary key, u int constraint pu unique)",
                "create table d(id int primary key, s varchar(10) default 'x', n date, pid int references p, pu int references p(u))",
                "insert into p values(1, 1), (2, 2)",
                "insert into d values(1, null, null, 1, 1), (2, 'a', date '2026-01-01', 2, 2)");
        var before = tables(member, 1);
        assertTrue(execute(member, 2, List.of(change)).contains("refused"));
        assertEquals(before, tables(member, 2));
        member = startedAgain(member);
        assertEquals(before, tables(member, 2));
        assertTrue(execute(member, 3, List.of("insert into p values(next value for q, 7)")).endsWith("done"));
    }

    /** A member that restored a checkpoint goes on with the same sequence for all columns that name it */
    @Test
    public void aSharedSequenceIsSharedAfterARestore() throws Exception {
        var member = machine(true);
        genesis(member, "create schema a", "create sequence a.q start with 10", "create table d(id int sequence a.q, s int)",
                "create table e(id bigint sequence a.q not null primary key, s int)", "create table f(id int auto_increment, s int)",
                "insert into d(s) values(1)", "insert into e(s) values(1)");
        assertTrue(execute(member, 2, List.of("alter table d alter column id set generated always", "insert into d(s) values(2)"))
                   .endsWith("done"));
        var restored = restored(member, 2, true);
        for (int height = 3; height < 5; height++) {
            var sql = List.of("insert into e(s) values(3)", "insert into d(s) values(3)", "insert into f(s) values(next value for a.q)");
            var did = execute(member, height, sql);
            assertTrue(did.endsWith("done"), did);
            assertEquals(did, execute(restored, height, sql));
            assertEquals(schema(member, height), schema(restored, height));
            restored = restored(restored, height, height == 3);
        }
    }

    /** A sequence that a column only names is of the schema, and can be of other columns too */
    @Test
    public void aSequenceThatIsNotOfTheColumnStays() throws Exception {
        var member = machine(true);
        genesis(member, "create sequence q", "create table t(v int)", "create table d(id int sequence q, o int sequence q, s int)",
                "create table e(id int sequence q)", "insert into d(s) values(1)");
        int height = 2;
        for (var sql : List.of("alter table d alter column id int", "alter table d alter column id bigint",
                               "alter table d add column n int default 1 unique", "insert into e values(default)",
                               "insert into t values(next value for q)")) {
            var did = execute(member, height, List.of(sql));
            assertTrue(did.endsWith("done"), sql + ": " + did);
        }
        var before = schema(member, 2);
        member = startedAgain(member);
        assertEquals(before, schema(member, 2));
        assertTrue(execute(member, 3, List.of("alter table d drop column o", "insert into t values(next value for q)"))
                   .endsWith("done"));
    }

    /** Whoever made it for itself keeps it, also when no column names it any more */
    @ParameterizedTest
    @ValueSource(strings = { "drop table d", "alter table d alter column id int; alter table d add column z int",
                             "alter table d alter column id int; alter table d alter column o int; alter table d add column z int",
                             "alter table d alter column id int; alter table d drop column o", "alter table d drop column id",
                             "alter table d alter column id int; alter table d alter column o int; drop sequence q; create sequence q",
                             "alter table d add column z int; drop table d", "truncate table d restart identity",
                             "drop table d; drop sequence q; create sequence q start with 50", "drop schema public cascade" })
    public void aSequenceOfTheSchemaOutlivesItsColumns(String changes) throws Exception {
        var member = machine(true);
        genesis(member, "create sequence q", "create table d(id int sequence q, o int sequence q, own int auto_increment, s int)",
                "insert into d(s) values(1)");
        var did = execute(member, 2, List.of(changes.split("; ")));
        var restored = restored(member, 2, true);
        assertEquals(tables(member, 2), tables(restored, 2));
        var before = schema(member, 2);
        member = startedAgain(member);
        assertEquals(before, schema(member, 2), did);
        if (changes.contains("schema")) {
            return;
        }
        assertTrue(did.endsWith("done"), did);
        var next = List.of("create table n(v int)", "insert into n values(next value for q)");
        did = execute(member, 3, next);
        assertTrue(did.endsWith("done"), did);
        assertEquals(did, execute(restored, 3, next));
        assertEquals(schema(member, 3), schema(restored, 3));
    }

    /** It is refused before anything is gone. H2 finds out on its way, or when the database is opened again */
    @ParameterizedTest
    @ValueSource(strings = { "create table d(id int sequence a.q)", "create table d(id int default next value for a.q)",
                             "create table d(id a.dm)", "create domain dd as a.dm", "create domain dd as int default next value for a.q",
                             "create table d(id int, check (cast(id as a.dm) > 0))",
                             "create table d(id int, o int generated always as (cast(id as a.dm)))" })
    public void whatIsUsedIsNotDropped(String user) throws Exception {
        for (var drop : List.of("drop schema a cascade", "drop sequence a.q", "drop domain a.dm", "drop domain a.dm cascade")) {
            var member = machine(true);
            genesis(member, "create schema a", "create sequence a.q", "create domain a.dm as int default 3 check (value > -5)",
                    "create table a.t(v int, w a.dm)", "insert into a.t values(7, 7)", "comment on sequence a.q is 'q'",
                    "comment on domain a.dm is 'dm'", "comment on schema a is 'a'", user);
            var before = tables(member, 1);
            var did = execute(member, 2, List.of(drop));
            if (drop.startsWith("drop schema")) {
                assertTrue(did.contains("Cannot drop"), did);
            }
            var after = tables(member, 2);
            if (!did.endsWith("done")) {
                assertEquals(before, after, drop);
            }
            var restored = restored(member, 2, true);
            member = startedAgain(member);
            assertEquals(after, tables(member, 2), drop + ": " + did);
            assertEquals(after, tables(restored, 2), drop + ": " + did);
        }
    }

    @Test
    public void aSchemaThatNobodyUsesGoes() throws Exception {
        var member = machine(true);
        genesis(member, "create table d(id int)");
        var before = tables(member, 1);
        var did = execute(member, 2, List.of("create schema a", "create sequence a.q", "create domain a.dm as int default next value for a.q",
                                             "create domain a.dmm as a.dm", "create domain a.d as a.dm check (value > 0)", "create domain a.dd as a.dmm check (value > 0)", "create table a.t(id int sequence a.q, w a.dd)",
                                             "create table a.u(x int default next value for a.q)",
                                             "create view v as select * from a.t", "create synonym a.s for d", "create synonym a.s2 for a.t", "create synonym s3 for a.t",
                                             "drop schema a cascade"));
        assertTrue(did.endsWith("done"), did);
        assertEquals(before, tables(member, 2));
        assertEquals(before, tables(startedAgain(member), 2));
    }

    /** The copy of the table takes the synonyms over, with the views and references that name them */
    @ParameterizedTest
    @ValueSource(strings = { "alter table d add column x int", "alter table d add column x int unique", "alter table d add column x int references a.s(id)",
                             "alter table d alter column n varchar", "alter table d drop column m", "alter table d add column x int check (x > 0) before n" })
    public void aTableWithSynonymsChanges(String change) throws Exception {
        var member = machine(true);
        genesis(member, "create schema a", "create table d(id int primary key, n int, m int)", "create synonym a.s for d", "create synonym s2 for d",
                "create view v as select n from a.s", "create view w as select n from v", "create table r(x int references a.s(id))",
                "insert into a.s values(1, 2, 3)", "insert into r values(1)");
        var did = execute(member, 2, List.of(change, "insert into s2(id, n) values(2, 5)", "insert into r values(2)", "create table seen as select n from w"));
        assertTrue(did.endsWith("done"), did);
        did = execute(member, 3, List.of("alter table d drop column n"));
        assertTrue(did.contains("may be referenced"), did); // by the view, through the synonym
        did = execute(member, 4, List.of("alter table d rename to e", "alter table e add column y int", "insert into a.s(id, y) values(3, 4)"));
        assertTrue(did.endsWith("done"), did);

        var restored = restored(member, 4, true);
        member = startedAgain(member);
        var last = List.of("alter table e add column z int", "insert into s2(id, y) select id + 10, y from a.s");
        did = execute(member, 5, last);
        assertTrue(did.endsWith("done"), did);
        assertEquals(did, execute(restored, 5, last));
        assertEquals(tables(member, 5), tables(restored, 5));
    }

    /** The table would go to the schema of the synonym. Statements that rename it or add a constraint do not take one either */
    @ParameterizedTest
    @ValueSource(strings = { "add column x int", "add column x int auto_increment", "add column x int unique", "alter column n varchar", "alter column n set default 3",
                             "drop column n", "rename to e", "add constraint u unique(n)" })
    public void aTableDoesNotChangeThroughASynonym(String change) throws Exception {
        var member = machine(true);
        genesis(member, "create schema a", "create table d(id int, n int)", "create synonym a.d for public.d", "create synonym a.s for public.d",
                "create synonym s2 for d", "insert into d values(1, 2)");
        var before = tables(member, 1);
        var height = 2;
        for (var synonym : List.of("a.d", "a.s", "s2")) {
            var did = execute(member, height, List.of("alter table " + synonym + " " + change));
            assertTrue(did.contains("not found"), did);
            assertEquals(before, tables(member, height++));
        }
        assertEquals(before, tables(restored(member, 4, true), 4));
        assertEquals(before, tables(startedAgain(member), 4));
    }

    /** The first view that is in the way is in the answer, and what was checked before it counts */
    @Test
    public void theViewsOfATableAreCheckedInOneOrder() throws Exception {
        var member = machine(true);
        genesis(member, "create table d(id int, n int, m int)", "create view p as select n from d", "create view z as select m from d",
                "create view o as select z.m from z join d on d.m = z.m", "create view b as select n, m from d", "create view y as select id from d");
        var restored = restored(member, 1, true);
        var height = 2;
        for (var change : List.of("alter table d drop column n", "alter table d drop column m", "drop table d restrict", "alter table d alter column n bigint",
                                  "alter table d drop column m", "alter table d add column x int", "drop view z cascade", "drop table d cascade")) {
            assertEquals(execute(member, height, List.of(change)), execute(restored, height, List.of(change)), change);
            assertEquals(tables(member, height), tables(restored, height), change);
            height++;
        }
    }

    /** H2 knew only the tables that the query itself reads, so the view kept its old columns, but not on a restored member */
    @ParameterizedTest
    @ValueSource(strings = { "select * from (select n from d) t", "select (select max(n) from d) as n from e",
                             "select t.n from e join (select n from (select n from d) i) t on t.n = e.id",
                             "select id as n from e union all (select x.n from (select n from d) x)",
                             "select id as n from e where exists (select 1 from d where d.n = e.id)",
                             "select id as n from e group by id having id >= (select min(d.n) from d)", "select n from (select n from s) t" })
    public void aViewKnowsTheTablesOfTheQueriesInsideOfIt(String query) throws Exception {
        var member = machine(true);
        genesis(member, "create table d(id int, n int)", "create synonym s for d", "create table e(id int)", "insert into d values(1, 1)",
                "insert into e values(1)", "create view v as " + query, "create view w as select n from (select n from v) t");
        var did = execute(member, 2, List.of("alter table d alter column n bigint"));
        assertTrue(did.endsWith("done"), did);
        var restored = restored(member, 2, true);
        var changes = List.of(List.of("create table made as select * from w"), List.of("alter table d drop column n"), List.of("drop table d restrict"),
                              List.of("alter table d alter column n varchar", "create table made2 as select * from w"), List.of("drop table d cascade"));
        for (int height = 3; height < 3 + changes.size(); height++) {
            var change = changes.get(height - 3);
            did = execute(member, height, change);
            assertEquals(did, execute(restored, height, change), change.toString());
            assertEquals(tables(member, height), tables(restored, height), change.toString());
            if (height == 4 || height == 5) {
                assertTrue(did.contains(height == 4 ? "may be referenced" : "depends on it"), did);
            }
        }
        assertTrue(!tables(member, 7).toString().contains("VIEW"), "the views went with the table");
    }

    /** Not each change makes a copy of the table, and only with one were the views compiled again */
    @ParameterizedTest
    @ValueSource(strings = { "alter table d alter column s varchar(50)", "alter table d alter column s set data type varchar(50)", "alter table d alter column p decimal(20, 2)",
                             "alter table d alter column b varbinary(50)", "alter table d alter column a int array[50]", "alter table d alter column n set not null",
                             "alter table d alter column m drop not null", "alter table d alter column s varchar(50) not null",
                             "alter table d alter column s set invisible", "alter table d alter column s set default 'x'", "alter table d alter column n selectivity 1" })
    public void aViewFollowsAChangeInPlace(String change) throws Exception {
        var views = List.of("create view v as select * from d", "create view w as select * from (select * from v) t",
                            "create view x as select n from d where n is null", "create view y as select m from d where m is null or s is not null",
                            "create view z as select count(m) as c, count(n) as d, coalesce(m, n) as e from d group by m, n");
        var member = machine(true);
        var other = machine(true);
        var genesis = Stream.concat(Stream.of("create table d(s varchar(5), p decimal(10, 2), b varbinary(5), a int array[5], n int, m int not null)",
                                                "insert into d values('a', 1, x'01', array[1], 1, 1)"), views.stream()).toArray(String[]::new);
        genesis(member, genesis);
        genesis(other, genesis);
        var did = execute(member, 2, List.of(change));
        assertTrue(did.endsWith("done"), did);
        var restored = restored(member, 2, true);
        assertEquals(did, execute(other, 2, List.of(change)));
        var again = startedAgain(other);
        var height = 3;
        for (var next : List.of(List.of("insert into d values('0123456789', 12345678901.25, x'01020304050607', array[1, 2, 3, 4, 5, 6, 7], null, null)"),
                                List.of("insert into d values('b', 2, x'02', array[2], 3, 3)"), List.of("create table made as select * from w"),
                                List.of("create table made2 as select * from v"), List.of("create table made3 as select x.n, y.m from x, y"), List.of("create table made4 as select * from z"),
                                List.of("alter table d alter column m drop not null", "insert into d values('c', 2, x'02', array[2], 3, null)"),
                                List.of("create table made5 as select x.n, y.m from x, y"), List.of("alter table d add column more int"))) {
            did = execute(member, height, next);
            assertEquals(did, execute(restored, height, next), next.toString());
            assertEquals(did, execute(again, height, next), next.toString());
            assertEquals(tables(member, height), tables(restored, height), next.toString());
            assertEquals(tables(member, height), tables(again, height), next.toString());
            height++;
        }
    }

    /** What the database wrote says VARCHAR, and a member that restores it would read that as another type */
    @Test
    public void whatVarcharMeansDoesNotChange() throws Exception {
        var member = machine(true);
        genesis(member, "create table d(s varchar)", "insert into d values('a')");
        var before = tables(member, 1);
        var did = execute(member, 2, List.of("set ignorecase true"));
        assertTrue(did.contains("SET IGNORECASE in a transaction"), did);
        assertEquals(before, tables(member, 2));
    }

    /** A database that has a synonym and a table or view of one name does not open again */
    @ParameterizedTest
    @ValueSource(strings = { "alter table t rename to s", "alter table a.u rename to t2", "alter table v rename to s", "create view s as select 1 as c", "create force view s as select 1 as c",
                             "create or replace view s as select 1 as c", "create table s(id int)", "create synonym t for d", "create synonym v for d" })
    public void nothingTakesTheNameOfASynonym(String change) throws Exception {
        var member = machine(true);
        genesis(member, "create schema a", "create table d(id int)", "create table t(id int)", "create view v as select id from t",
                "create synonym s for d", "create synonym a.s3 for d", "create synonym a.t2 for t", "create table a.u(id int)", "create synonym s3 for d");
        var before = tables(member, 1);
        var did = execute(member, 2, List.of(change));
        assertTrue(did.contains("already exists"), did);
        assertEquals(before, tables(member, 2));
        assertEquals(before, tables(startedAgain(member), 2));
    }

    @ParameterizedTest
    @ValueSource(strings = { "alter table d alter column id drop identity", "alter table d alter column id set default 5",
                             "alter table d alter column id drop default", "alter table d alter column id bigint" })
    public void aSequenceThatAColumnOnlyNamedStays(String change) throws Exception {
        var member = machine(true);
        genesis(member, "create sequence q", "create table d(id int sequence q, s int)");
        var did = execute(member, 2, List.of(change, "create table e(n int)", "insert into e values(next value for q)", "drop table d",
                                             "insert into e values(next value for q)"));
        assertTrue(did.endsWith("done"), did);
        var restored = restored(member, 2, true);
        assertEquals(tables(member, 2), tables(restored, 2));
        var next = List.of("insert into e values(next value for q)", "drop sequence q");
        assertEquals(execute(member, 3, next), execute(restored, 3, next));
        assertEquals(schema(member, 3), schema(restored, 3));
    }

    /** The domains of a checkpoint are in the order of their parents, whatever else they name */
    @ParameterizedTest
    @ValueSource(strings = { "create domain dm as int default cast(next value for q as p)", "create domain dm as int on update cast(next value for q as p)",
                             "create domain dm as int check (cast(value as p) > 0)", "alter domain p add constraint c check (cast(value as p) is not null)",
                             "alter domain p set default cast(next value for q as p)", "alter domain p set on update 1 + cast(next value for q as \"PUBLIC\".\"P\")",
                             "create domain dm as int default cast(coalesce(cast(next value for q as p), 1) as bigint)",
                             "create domain dm as int default cast(next value for q as \"\u00e9\".p)" })
    public void aDomainConvertsToNoDomain(String change) throws Exception {
        var member = machine(true);
        genesis(member, "create sequence q", "create domain p as int", "create table t(x p)", "create schema \"\u00e9\"", "create domain \"\u00e9\".p as int");
        var before = tables(member, 1);
        var did = execute(member, 2, List.of(change));
        assertTrue(did.contains("onversion to a domain"), did);
        assertEquals(before, tables(member, 2));
        did = execute(member, 3, List.of("create domain dm as varchar default 'AS \"' || cast(next value for q as varchar)", "insert into t values(cast(3 as p))"));
        assertTrue(did.endsWith("done"), did);
        assertEquals(tables(member, 3), tables(restored(member, 3, true), 3));
    }

    /** The members have other numbers for what is in the database, also those that take Java code */
    @Test
    public void aSenderDoesNotSeeTheNumbersOfTheObjects() throws Exception {
        for (var code : List.of(true, false)) {
            var member = machine(true);
            member.getExecutor().genesis(DIGEST.getOrigin(), List.of(transaction(Mutator.senderRules(code)), transaction(
            batch(List.of("create sequence q", "create table t(x varchar)")))));
            for (var function : List.of("db_object_id('SEQUENCE','PUBLIC','Q')", "db_object_sql('TABLE','PUBLIC','T')")) {
                var did = execute(member, 2, List.of("insert into t values(" + function + ")"));
                assertTrue(did.contains("refused"), did);
            }
        }
    }

    /** It has another name on a member that has restored a checkpoint */
    @Test
    public void theSequenceMadeForAColumnIsOfNoUseToOthers() throws Exception {
        var member = machine(true);
        genesis(member, "create table d(id int auto_increment, s int)", "insert into d(s) values(1)");
        var other = restored(member, 1, true);
        var name = owned(member);
        assertNotEquals(name, owned(other));
        int height = 2;
        for (var sql : List.of("create table e(o int sequence @, s int)", "alter table d add column o int sequence @",
                               "alter table d alter column s int sequence @", "insert into d(s) values(next value for @)",
                               "create table e(o int default next value for @)", "alter sequence @ restart with 50",
                               "drop sequence @", "drop sequence if exists @", "alter sequence if exists @ restart with 50",
                               "comment on sequence @ is 'mine'", "create sequence @", "create sequence if not exists @",
                               "create sequence \"SYSTEM_SEQUENCE_1\"", "alter table d add column z int", "insert into d(s) values(2)",
                               "alter table d alter column id restart with 90", "insert into d(s) values(3)")) {
            var change = List.of(sql.replace("@", '"' + name + '"'));
            var did = execute(member, height, change);
            assertEquals(did, execute(other, height, change), sql);
            assertEquals(schema(member, height), schema(other, height), sql);
            assertEquals(!sql.contains("SYSTEM_SEQ") && !sql.contains("@") || sql.contains("if exists"), did.endsWith("done"), did);
            height++;
        }
    }

    private static String owned(SqlStateMachine member) {
        return member.getSession().getDatabase().getSchema("PUBLIC").getAllSequences().iterator().next().getName();
    }

    @Test
    public void aSenderDoesNotSayWhoseASequenceIs() throws Exception {
        var member = machine(true);
        genesis(member, "create table t(v int)");
        var did = execute(member, 2, List.of("create sequence q belongs_to_table"));
        assertTrue(did.contains("BELONGS_TO_TABLE"), did);
        assertTrue(execute(member, 3, List.of("create table d(id int auto_increment)", "insert into d values(default)")).endsWith("done"));
        assertTrue(execute(startedAgain(member), 4, List.of("insert into d values(default)")).endsWith("done"));
    }

    /** What a check calls its table is not kept, as the table and the schema can get another name */
    @ParameterizedTest
    @ValueSource(strings = { "alter table z.a add column c int default 3 check (z.a.c > 0)",
                             "alter table z.a add column c int default 3 check (a.c > 0 and z.a.a > 0)",
                             "alter table z.a add constraint k check (z.a.a > 0)", "alter table z.a add constraint k check (a.a > 0)",
                             "alter table z.a add constraint k check (case when a.a in (1, 2) then z.a.a else a.a end > 0)" })
    public void aCheckOutlivesTheNameOfItsTable(String check) throws Exception {
        for (var renames : List.of(List.of("alter table z.a rename to b"), List.of("alter schema z rename to y"),
                                   List.of("alter table z.a rename to b", "alter schema z rename to y"))) {
            var member = machine(true);
            genesis(member, "create schema z", "create table z.a(a int)", "insert into z.a values(1)");
            assertTrue(execute(member, 2, List.of(check)).endsWith("done"));
            var did = execute(member, 3, renames);
            assertTrue(did.endsWith("done"), did);
            var before = schema(member, 3);
            var restored = restored(member, 3, true);
            assertEquals(tables(member, 3), tables(restored, 3));
            member = startedAgain(member);
            assertEquals(before, schema(member, 3));
            var table = (renames.toString().contains("rename to y") ? "y." : "z.") + (renames.toString().contains("rename to b") ? "b" : "a");
            for (var state : List.of(member, restored)) {
                assertTrue(execute(state, 4, List.of("update " + table + " set a = 2")).endsWith("done"));
                var refused = execute(state, 5, List.of("insert into " + table + "(a) values(-1)")).contains("onstraint");
                assertEquals(check.contains("a.a"), refused);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "c", "a.c", "public.a.c", "\"PUBLIC\".\"A\".\"C\"" })
    public void theCheckOfANewColumnCanNameTheTable(String column) throws Exception {
        var member = machine(true);
        genesis(member, "create table a(a int)", "insert into a values(1)");
        assertTrue(execute(member, 2, List.of("alter table a add column c int default 3 check (" + column + " > 0)")).endsWith("done"));
        member = startedAgain(member);
        assertTrue(execute(member, 3, List.of("insert into a values(1, 1)")).endsWith("done"));
        assertTrue(execute(member, 4, List.of("insert into a values(1, 0)")).contains("Check constraint violation"));
    }

    /** What is counted after the change can be refused, and must not take the change back in the store alone */
    @ParameterizedTest
    @ValueSource(strings = { "create view w as select id from c", "create index ca on a(a)", "alter table a rename to b",
                             "comment on table a is 'a'", "alter table a alter column a set default 1", "drop view v" })
    public void aSmallChangeIsMadeInFullOrNotAtAll(String change) throws Exception {
        final int limit = 5_000;
        var member = machine(true);
        member.getExecutor()
              .genesis(DIGEST.getOrigin(), List.of(transaction(Mutator.senderRules(true, limit, 0))));
        for (int i = 0; i < TABLES.length; i++) {
            assertTrue(execute(member, i + 1, List.of(TABLES[i])).endsWith("done"), TABLES[i]);
        }
        boolean refused = false;
        for (int left = 1, height = TABLES.length + 1; left < 600; left++, height++) {
            var before = tables(member, height - 1);
            var did = execute(member, height, List.of("set @v = (select sum(x) from system_range(1, " + (limit - left) + "))", change));
            var after = tables(member, height);
            if (!before.equals(after) || did.endsWith("done")) {
                assertTrue(refused, "Not refused: " + change);
                member = startedAgain(member);
                assertEquals(after, tables(member, height), change + ", with " + left + " steps left: " + did);
                return;
            }
            refused = true;
        }
        fail("Always refused: " + change);
    }

    private static void genesis(SqlStateMachine member, String... sql) throws Exception {
        member.getExecutor().genesis(DIGEST.getOrigin(), List.of(transaction(batch(List.of(sql)))));
    }

    /** What a checkpoint has, and the statistics, which it does not have */
    private static List<String> schema(SqlStateMachine member, int height) throws Exception {
        var schema = new ArrayList<String>();
        try (var reader = new BufferedReader(new InputStreamReader(new GZIPInputStream(
        new FileInputStream(member.getCheckpointer().apply(ULong.valueOf(height))))))) {
            reader.lines().forEach(schema::add);
        }
        try (var connection = member.newConnection(); var query = connection.createStatement();
             var results = query.executeQuery("select table_name, column_name, selectivity from information_schema.columns "
                                              + "where table_schema = 'PUBLIC' order by 1, 2")) {
            while (results.next()) {
                schema.add(results.getString(1) + "." + results.getString(2) + " " + results.getInt(3));
            }
        }
        return schema;
    }

    /** A sequence is written when the member stops, also when all values that it had drawn in advance are used */
    @Test
    public void sequencesGoOnWhereTheyWere() throws Exception {
        for (int used = 28; used < 36; used++) {
            var member = machine(true);
            member.getExecutor()
                  .genesis(DIGEST.getOrigin(),
                           List.of(transaction(batch(List.of("create schema a", "create sequence a.q", "create table t(v bigint)")))));
            assertTrue(execute(member, 1, List.of("insert into t values(next value for a.q)")).endsWith("done"));
            // this stores the sequence as it is now
            assertTrue(execute(member, 2, List.of("alter schema a rename to b")).endsWith("done"));
            assertTrue(execute(member, 3, List.of("insert into t select next value for b.q from system_range(1, " + used + ")"))
                       .endsWith("done"));
            member = startedAgain(member);
            assertTrue(execute(member, 4, List.of("insert into t values(next value for b.q)")).endsWith("done"));
            try (var connection = member.newConnection(); var query = connection.createStatement();
                 var results = query.executeQuery("select max(v), count(distinct v) from t")) {
                assertTrue(results.next());
                assertEquals(used + 2, results.getLong(1));
                assertEquals(used + 2, results.getLong(2));
            }
        }
    }

    private void run(long seed, boolean onDisk) throws Exception {
        var random = new Random(seed);
        var first = machine(onDisk);
        first.getExecutor()
             .genesis(DIGEST.getOrigin(),
                      List.of(transaction(Mutator.senderRules(true, seed % 2 == 0 ? 0 : 4_000, 0)),
                              transaction(batch(List.of(SCHEMA)))));
        var members = new ArrayList<>(List.of(first));
        var done = new HashMap<String, Integer>();

        for (int height = 1; height <= TRANSACTIONS; height++) {
            var sql = new ArrayList<String>();
            var kind = random.nextInt(STATEMENTS.length);
            sql.addAll(List.of(statement(kind, random).split("; ")));
            while (!isQuery(sql.getFirst()) && random.nextInt(3) == 0) {
                var next = statement(random.nextInt(STATEMENTS.length), random);
                if (!isQuery(next)) {
                    sql.addAll(List.of(next.split("; ")));
                }
            }

            String expected = null;
            for (int i = 0; i < members.size(); i++) {
                var did = execute(members.get(i), height, sql);
                if (i == 0) {
                    expected = did;
                    if (did.endsWith("done")) {
                        done.merge(STATEMENTS[kind], 1, Integer::sum);
                    }
                }
                assertEquals(expected, did, "transaction " + height + ", member " + i + ": " + sql);
            }

            // what one of them is asked locally must not change what it counts either
            var asked = statement(random.nextInt(STATEMENTS.length), random);
            if (isQuery(asked) && !asked.contains("next value")) {
                try (var connection = members.getLast().newConnection(); var query = connection.createStatement();
                     var results = query.executeQuery(asked)) {
                    while (results.next()) {
                        results.getObject(1);
                    }
                } catch (SQLException e) {
                    // what it reads is not there now
                }
            }
            if (height % (TRANSACTIONS / 6) == 0) {
                if (members.size() > 3) {
                    members.remove(1 + random.nextInt(3));
                }
                members.add(restored(members.get(random.nextInt(members.size())), height, onDisk));
            }
            if (onDisk && height % (TRANSACTIONS / 10) == 0) {
                members.replaceAll(member -> random.nextBoolean() ? startedAgain(member) : member);
            }
        }
        assertTrue(done.size() > STATEMENTS.length * 0.6, "Only " + done.size() + " of " + STATEMENTS.length + " were executed: " + done.keySet());
    }

    private static boolean isQuery(String sql) {
        return sql.startsWith("select") || sql.startsWith("with") || sql.startsWith("explain");
    }

    private static String statement(int kind, Random random) {
        var sql = new StringBuilder();
        for (var c : STATEMENTS[kind].replace("'%#%'", "'\u0000#\u0000'").toCharArray()) {
            switch (c) {
            case '#' -> sql.append(1 + random.nextInt(60));
            case '%' -> sql.append(1 + random.nextInt(5));
            case '\u0000' -> sql.append('%');
            default -> sql.append(c);
            }
        }
        return sql.toString();
    }

    private static Txn batch(List<String> sql) {
        return Txn.newBuilder().setBatch(Mutator.batch(sql.toArray(String[]::new))).build();
    }

    private static Transaction transaction(Txn txn) {
        return Transaction.newBuilder().setContent(txn.toByteString()).build();
    }

    private SqlStateMachine machine(boolean onDisk) {
        return machine("jdbc:h2:" + (onDisk ? new File(directory, "db-" + states.size()) : "mem:" + System.nanoTime()));
    }

    private SqlStateMachine machine(String url) {
        var state = new SqlStateMachine(DIGEST.getOrigin(), url, new Properties(),
                                        new File(directory, "checkpoints-" + states.size()));
        states.add(state);
        urls.put(state, url);
        return state;
    }

    private SqlStateMachine startedAgain(SqlStateMachine member) {
        member.close();
        states.remove(member);
        return machine(urls.get(member));
    }

    private SqlStateMachine restored(SqlStateMachine from, int height, boolean onDisk) throws Exception {
        var file = from.getCheckpointer().apply(ULong.valueOf(height));
        var state = machine(onDisk);
        state.getBootstrapper()
             .accept(CheckpointRestoreTest.block(height),
                     CheckpointRestoreTest.checkpoint(Files.readAllBytes(file.toPath())));
        return state;
    }

    /** @return what it did and counted */
    private static String execute(SqlStateMachine state, int height, List<String> sql) throws Exception {
        var result = new CompletableFuture<Object>();
        var executor = state.getExecutor();
        var hash = DIGEST.digest("" + height);
        Txn txn;
        try {
            txn = isQuery(sql.getFirst())
                  ? Txn.newBuilder().setStatement(state.getMutator(null).statement(sql.getFirst())).build() : batch(sql);
        } catch (Exception e) {
            return "not valid: " + firstLine(e);
        }
        executor.beginBlock(ULong.valueOf(height), hash);
        executor.execute(0, DIGEST.getOrigin(), transaction(txn), result);
        executor.endBlock(ULong.valueOf(height), hash);
        String outcome;
        try {
            result.get();
            outcome = "done";
        } catch (ExecutionException e) {
            outcome = "refused: " + firstLine(e.getCause());
        }
        var work = state.getLastWork();
        return work.getSteps() + " steps, " + work.getBytes() + " bytes, " + outcome;
    }

    private static String firstLine(Throwable e) {
        return String.valueOf(e.getMessage()).lines().findFirst().orElse("");
    }
}
