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
import com.hellblazer.delos.h2.Work;
import com.hellblazer.delos.state.proto.BatchedTransaction;
import com.hellblazer.delos.state.proto.SenderRules;
import com.hellblazer.delos.state.proto.Script;
import com.hellblazer.delos.state.proto.Txn;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.nio.file.Files;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.StringJoiner;
import java.util.stream.IntStream;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A transaction that does too much, or takes too much memory, is refused, and by all members at the same place
 *
 * @author hal.hildebrand
 */
public class WorkTest {
    private static final DigestAlgorithm DIGEST = DigestAlgorithm.DEFAULT;
    private static final String[]        TABLE  = { "create table t(id int primary key, n int, s varchar)",
                                                    "create index tn on t(n)",
                                                    "insert into t select x, mod(x, 10), 'row ' || x from system_range(1, 1000)" };

    private final List<SqlStateMachine>         states  = new ArrayList<>();
    private final Map<SqlStateMachine, Integer> heights = new HashMap<>();

    @TempDir
    private File directory;

    @AfterEach
    public void stop() {
        states.forEach(SqlStateMachine::close);
    }

    @ParameterizedTest
    @ValueSource(strings = { //
    "select count(*) from t a, t b, t c", //
    "select sum(x) from system_range(1, 1000000000000)", //
    "insert into t(id) with recursive r(n) as (select 5000 union all select n + 1 from r) select n from r", //
    "insert into t select x + 1000, 1, 'a' from system_range(1, 100000000)", //
    "select repeat('x', 1000000000)", //
    "select repeat('xy', 2000000000)", //
    "select space(1000000000)", //
    "select lpad('x', 1000000000)", "select rpad('x', 1000000000, 'ab')", //
    "select cast('x' as char(1000000000))", //
    "select replace(repeat('x', 100000), 'x', repeat('y', 100000))", //
    "select repeat('x', 1000000) || repeat('x', 1000000)", //
    "select concat(repeat('x', 1000000), repeat('x', 1000000))", //
    "select array_agg(repeat('x', 1000000) || id) from t", //
    "create table u(c) as select listagg(s, repeat(',', 100000)) from t", //
    "create table u(c) as select json_arrayagg(repeat('x', 10000)) from t", //
    "create table u(c) as select json_objectagg(s: repeat('x', 10000)) from t", //
    "create table u(c) as select json_array(repeat('x', 500000), repeat('x', 500000), repeat('x', 500000))", //
    "select cast(1e999999999 as numeric) + 1", "select 1e999999999 + 1", //
    "select cast('1e999999999' as decfloat) + 1", //
    "select count(distinct x) from system_range(1, 100000000)", //
    "select x, count(*) from system_range(1, 100000000) group by x", //
    "select x from system_range(1, 100000000) order by -x", //
    "create table u(c) as select sum(a.n) over (order by a.id, b.id rows between 5000 preceding and 5000 following exclude current row) from t a, (select id from t limit 20) b", //
    "create table u(c) as select nth_value(a.n, 9000) over (order by a.id, b.id rows between unbounded preceding and unbounded following) from t a, (select id from t limit 20) b", //
    "select median(a.id * b.id) from t a, t b, t c", //
    "create table u(c) as select histogram(a.id * b.id + c.id) from t a, t b, t c", //
    "select count(*) from t a, t b where repeat('a', 5000) || a.id like '%a%a%a%a%b'", //
    "create table u(c) as select hash('SHA-256', 'x', 1000000000)", //
    "select count(*) from t a, t b where a.n in (select n from t c where c.id <> a.id + b.id)", //
    "select count(*) from t a, t b, t c where a.id = any(array(select id from t))", //
    "update t set s = (select listagg(b.s) from t b, t c where b.id <> t.id)", //
    "merge into t using system_range(1, 100000000) r on t.id = r.x when matched then update set n = 0", //
    "delete from t where (select count(*) from t a, t b where a.id > t.id) > 5", //
    "select count(*) from information_schema.columns a, information_schema.columns b, information_schema.columns c", //
    "create table u as select x from system_range(1, 100000000)", //
    "select array_agg(array[a.id, b.id, c.id]) from t a, t b, t c", //
    "select * from t a, t b, t c", //
    "select count(*) from (select a.id, b.s from t a, t b union select a.id, c.s from t a, t c)", //
    "select * from t a, t b, t c offset 900000000 rows fetch first 1 rows only", //
    "create table u(c) as select x from unnest(array(select x from system_range(1, 60000))) as v(x), t", //
    "create table u(c) as select sum(x) from generate_series(1, 100000000) g(x)", //
    "select cast(repeat('9', 30000) as numeric(100000)) * cast(repeat('9', 30000) as numeric(100000))", //
    "select count(*) from t a, t b where cast(repeat('9', 19000) || (a.id + b.id) as numeric(20000)) = 5", //
    "select count(*) from t a, t b where to_char(a.id * b.id, repeat('9', 100000)) = '5'", //
    "select count(*) from t a, t b where instr(repeat('a', 500000), repeat('a', 250000) || 'b' || a.id || b.id) = 5", //
    })
    public void isRefusedBeforeItHurts(String sql) throws Exception {
        var state = state(0, 0, TABLE);
        var before = System.nanoTime();
        var failure = assertThrows(ExecutionException.class, () -> execute(state, one(state, sql)), sql);
        var took = Duration.ofNanos(System.nanoTime() - before);
        assertTrue(failure.getCause().getMessage().contains("in a transaction"), failure.getCause().getMessage());
        assertTrue(took.toSeconds() < 30, took + " " + sql);
        execute(state, batch("insert into t values(0, 0, 'after')"));
    }

    /** It is the same for each member how much a transaction does, whatever it did before and has in its cache */
    @Test
    public void allMembersCountTheSame() throws Exception {
        var first = state(0, 0, TABLE);
        var big = new String[] { "create table big(id int primary key, s varchar, c clob)",
                                 "insert into big select x, repeat('s', 50000) || x, repeat('c', 60000) || x from system_range(1, 60)" };
        execute(first, batch(big));
        execute(first, batch("create view v as select a.id, b.s from t a join big b on b.id = a.n"));

        for (int i = 0; i < 2; i++) { // the other has not seen these
            execute(first, one(first, "select count(*), max(length(s)) from big"));
            execute(first, one(first, "select n, count(*) from t group by n"));
            execute(first, one(first, "select id, s from v where id < 100 order by s"));
        }

        var height = ULong.valueOf(heights.get(first));
        var file = first.getCheckpointer().apply(height);
        var restored = machine("mem:" + System.nanoTime());
        restored.getBootstrapper()
                .accept(CheckpointRestoreTest.block(height.longValue()),
                        CheckpointRestoreTest.checkpoint(Files.readAllBytes(file.toPath())));
        heights.put(restored, heights.get(first));

        for (var sql : List.of("select count(*), max(length(s)) from big", "select max(s) from big",
                               "select sum(length(c)) from big", "select id, s from v where id < 100 order by s",
                               "update big set s = s || 'x' where id > 30", "delete from big where s like '%5'",
                               "select count(*) from big a join big b on a.s = b.s", "create index bs on big(s)",
                               "alter table big add column z int default 3", "select n, count(*) from t group by n",
                               "select * from t a join t b on a.n = b.n where a.id < 20 order by b.s",
                               "insert into big select x, repeat('t', 50000) || x, 'c', 1 from system_range(100, 160)",
                               "select count(*) from information_schema.tables",
                               "drop table big cascade")) {
            for (int times = 0; times < 2; times++) {
                var counts = new ArrayList<String>();
                for (var state : List.of(first, restored)) {
                    if (times == 0 || sql.startsWith("select")) {
                        execute(state, one(state, sql));
                    }
                    counts.add(state.getLastWork().getSteps() + " steps, " + state.getLastWork().getBytes() + " bytes");
                }
                assertEquals(counts.get(0), counts.get(1), sql);
            }
        }
    }

    /** Views that read each other: a change to the table below them changes the work of planning each */
    @Test
    public void viewsOfViewsCountTheSameAfterAnIndex() throws Exception {
        var first = state(0, 0, TABLE);
        var names = List.of("m", "c", "x", "a", "q", "f", "z");
        execute(first, batch("create view m as select a.id, b.n from t a join t b on b.id = a.n join t c on c.id = b.n "
                             + "join t d on d.id = c.n join t e on e.id = d.n"));
        for (int i = 1; i < names.size(); i++) {
            execute(first, batch("create view " + names.get(i) + " as select id, n from " + names.get(i - 1)));
        }
        execute(first, batch("create index ts on t(s)"));

        var height = ULong.valueOf(heights.get(first));
        var file = first.getCheckpointer().apply(height);
        var restored = machine("mem:" + System.nanoTime());
        restored.getBootstrapper()
                .accept(CheckpointRestoreTest.block(height.longValue()),
                        CheckpointRestoreTest.checkpoint(Files.readAllBytes(file.toPath())));
        heights.put(restored, heights.get(first));
        var all = new ArrayList<String>();
        for (var name : names) {
            var sql = "select id, n from " + name + " where id = 5";
            var counts = new ArrayList<String>();
            for (var state : List.of(first, restored)) {
                execute(state, one(state, sql));
                counts.add(state.getLastWork().getSteps() + "/" + state.getLastWork().getBytes());
            }
            all.add(name + " " + counts);
        }
        for (var entry : all) {
            var counts = entry.substring(entry.indexOf('[') + 1, entry.indexOf(']')).split(", ");
            assertEquals(counts[0], counts[1], all.toString());
        }
    }

    /** What is below a view can be replaced by more than the view may read */
    @Test
    public void aViewThatBecomesTooHighIsInvalidForAll() throws Exception {
        var first = state(0, 0, TABLE);
        var more = " + 1".repeat(60);
        execute(first, batch("create view low as select id, n from t"));
        // written with a pair of parentheses for each operator, this is too deep to be read again
        assertThrows(ExecutionException.class,
                     () -> execute(first, batch("create view deep as select id, n" + " + 1".repeat(300) + " as n from t")));
        for (int i = 0; i < 5; i++) {
            execute(first, batch("create view a%d as select id, n%s as n from t".formatted(i, more).replace(
            "from t", "from " + (i == 0 ? "t" : "a" + (i - 1)))));
            execute(first, batch("create view b%d as select id, n%s as n from t".formatted(i, more).replace(
            "from t", "from " + (i == 0 ? "low" : "b" + (i - 1)))));
        }
        execute(first, one(first, "select n from b4 where id = 5"));
        execute(first, batch("create or replace force view low as select id, n from a4"));

        var height = ULong.valueOf(heights.get(first));
        var file = first.getCheckpointer().apply(height);
        var restored = machine("mem:" + System.nanoTime());
        restored.getBootstrapper()
                .accept(CheckpointRestoreTest.block(height.longValue()),
                        CheckpointRestoreTest.checkpoint(Files.readAllBytes(file.toPath())));
        heights.put(restored, heights.get(first));
        for (var state : List.of(first, restored)) {
            execute(state, one(state, "select n from low where id = 5"));
            assertThrows(ExecutionException.class, () -> execute(state, one(state, "select n from b4 where id = 5")));
            execute(state, batch("create or replace force view low as select id, n from t"));
            execute(state, one(state, "select n from b4 where id = 5"));
        }
    }

    /** What goes down in calls, or is executed by another statement, or is of the process: none may end or hold a member */
    @Test
    public void whatIsNotInTheStatementItselfIsLimitedToo() throws Exception {
        var state = state(false, 0, 0, TABLE);
        execute(state, batch("create table w(id int, s varchar)", "create table e(id int)"));
        var big = "set @a = repeat('x', 1000000)";

        refused(state, "levels", "set @s = 'execute immediate @s'", "execute immediate @s");
        refused(state, "after the genesis", "set lazy_query_execution 1");
        refused(state, "after the genesis", "set throttle 25000");
        refused(state, "after the genesis", "set query_timeout 1");
        refused(state, "after the genesis", "set cache_size 100000000");
        refused(state, "PREPARE", "prepare q as insert into e select 1");

        var nested = new ArrayList<String>(List.of("set @v = 1"));
        nested.addAll(Collections.nCopies(20_000, "set @v = array[@v]"));
        refused(state, "in each other", nested.toArray(String[]::new));
        refused(state, "in each other", "create table j1 as select ((repeat('[', 100000) || repeat(']', 100000)) format json)[1] "
                                        + "as x");

        var domains = new ArrayList<String>(List.of("create domain d0 as int check (value > 0)"));
        for (int i = 1; i < 2_000; i++) {
            domains.add("create domain d%d as d%d check (value > 0)".formatted(i, i - 1));
        }
        refused(state, "in each other", domains.toArray(String[]::new));
        // each converts to the one before in its check
        var checks = new ArrayList<String>(List.of("create domain c0 as int check (value > 0)"));
        for (int i = 1; i < 2_000; i++) {
            checks.add("create domain c%d as int check (cast(value as c%d) > 0)".formatted(i, i - 1));
        }
        checks.add("insert into e select cast(1 as c1999)");
        refused(state, "levels", checks.toArray(String[]::new));

        refused(state, "bytes", big, "set @x = '\"' || @a || '\"'",
                "create table p as select count(delos_internal.publish('c', @x)) c from system_range(1, 2400)");
        refused(state, "steps", "alter table w add check (greatest(" + IntStream.range(0, 60_000)
                                                                               .mapToObj(i -> "id + " + i)
                                                                               .collect(Collectors.joining(", ")) + ") >= 0)",
                "insert into w select x, '' from system_range(1, 100000)");
        refused(state, "steps", big, "set @b = repeat('x', 1000000)",
                "insert into e select x from system_range(1, 5000000) where @a = @b");

        // short texts, many ways to match
        refused(state, "steps", "insert into e select x from system_range(1, 100000) where repeat('a', 63) like '"
                                + "%a".repeat(9) + "%b'");
        refused(state, "levels", "insert into e select x from system_range(1, 2) where repeat('a', 30000) like '"
                                 + "%a".repeat(30_000) + "'");
        refused(state, "conversion", "insert into w select 1, cast('" + "GEOMETRYCOLLECTION (".repeat(20_000) + "POINT (1 1)"
                                 + ")".repeat(20_000) + "' as geometry)");
        refused(state, "conversion", "insert into w select 1, cast(cast(x'" + "000000000700000001".repeat(20_000)
                                 + "00000000013ff00000000000003ff0000000000000' as varbinary) as geometry)");
        refused(state, "regular expression",
                "execute immediate 'insert into e select id from w where s regexp ''^(.*a){10}$'''");

        // as many ways to the first role as 2 to the power of 60
        var roles = new ArrayList<String>(List.of("create role a0", "create role b0"));
        for (int i = 1; i < 60; i++) {
            for (var role : List.of("a", "b")) {
                roles.add("create role %s%d".formatted(role, i));
                roles.add("grant a%d to %s%d".formatted(i - 1, role, i));
                roles.add("grant b%d to %s%d".formatted(i - 1, role, i));
            }
        }
        execute(state, batch(roles.toArray(String[]::new)));
        assertThrows(ExecutionException.class, () -> execute(state, batch("grant a59 to a0")));
    }

    /** One row more takes this many steps more */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = { "select @a is null from system_range(1, ?) | 900",
                                          "select hash('SHA-512', @a) from system_range(1, ?) | 2700",
                                          "select @a is json from system_range(1, ?) | 4500",
                                          "insert into d(id) select x from system_range(1, ?) | 180",
                                          "update d set id = id + 1 where id < ? | 180",
                                          "insert into g(id) select x from system_range(1, ?) | 180",
                                          "select cast(x as checked) from system_range(1, ?) | 180" })
    public void whatEachRowTakes(String sql, long steps) throws Exception {
        var text = IntStream.range(0, 20_000).mapToObj(i -> "%s + " + i).collect(Collectors.joining(", ", "greatest(", ")"));
        var state = state(false, 0, 0, "create table d(id int, n int default " + text.replace("%s", "1 + extract(day from "
                          + "current_date)").substring(0, 400_000).replaceAll(", [^,]*$", ")") + ")",
                          "create table g(id int, n int generated always as (" + text.replace("%s", "id") + "))",
                          "create domain checked as int check (" + text.replace("%s", "value") + " > 0)");
        execute(state, batch("insert into d(id, n) select x, 0 from system_range(1, 100)",
                             "alter table d alter column n set on update " + text.replace("%s", "extract(day from current_date)")
                                                                               .substring(0, 400_000)
                                                                               .replaceAll(", [^,]*$", ")")));
        var taken = new long[2];
        for (int i = 0; i < 2; i++) {
            var statement = sql.replace("?", String.valueOf(10 + i * 10));
            execute(state, batch("set @a = '\"' || repeat('x', 1000000) || '\"'",
                                 statement.startsWith("select") ? "create table r" + i + " as " + statement.replaceFirst(
                                 " from", " as c from") : statement));
            taken[i] = state.getLastWork().getSteps();
        }
        assertTrue((taken[1] - taken[0]) / 10 >= steps, "steps for each row: " + (taken[1] - taken[0]) / 10);
    }

    /** The tree of a view, or of a constraint, can be as deep as the limits allow, and goes on to the next */
    @Test
    public void noStackIsTooSmall() throws Exception {
        var state = state(false, 0, 0, TABLE);
        execute(state, batch("create table e(id int)", "create domain d as int",
                             "alter domain d add constraint c check (" + "abs(".repeat(90) + "cast(value as d)"
                             + ")".repeat(90) + " is not null)"));
        // as another program could have it: the stack of who executes does not matter
        var failure = new AtomicReference<Throwable>();
        var small = new Thread(null, () -> {
            try {
                refused(state, "levels", "create table q as select cast(x as d) v from system_range(1, 1)");
                refused(state, "levels", "alter table t add (b int default 1, check (cast(b as d) is not null))");
                execute(state, batch("create force view v as select cast(1 as d) as x"));
                execute(state, batch("drop table if exists q;".repeat(6000)));
            } catch (Throwable e) {
                failure.set(e);
            }
        }, "small", 512 * 1024);
        small.start();
        small.join();
        assertNull(failure.get(), String.valueOf(failure.get()));
        assertThrows(ExecutionException.class, () -> execute(state, one(state, "select * from v")));
        sameWhenRestored(state, "select * from v", "insert into t(id, n, s) values(9000, 1, '')", "select * from t where id = 1");
    }

    /** It is compiled by each who changes what it reads, and by who restores a checkpoint, with limits of its own */
    @ParameterizedTest
    @ValueSource(strings = { "repeat('x', 1900000000)", "length(repeat('x', 2000000))", "hash('SHA-256', 'a', 60000000)" })
    public void aViewWhoseConstantsTakeTooMuchIsInvalid(String constant) throws Exception {
        var state = state(false, 0, 0, TABLE);
        execute(state, batch("create table e(id int)"));
        refused(state, "", "create view v as select " + constant + " as x");
        var before = System.nanoTime();
        execute(state, batch("create force view v as select " + constant + " as x"));
        execute(state, batch("create table z(id int)"));
        assertTrue(Duration.ofNanos(System.nanoTime() - before).toSeconds() < 5);
        assertThrows(ExecutionException.class, () -> execute(state, one(state, "select * from v")));
        sameWhenRestored(state, "select * from v", "create table y(id int)", "create or replace view v as select 1 as x",
                         "select * from v");
    }

    /** A constant expression is of a domain that has a check, and is compiled when the check is there */
    @Test
    public void aViewIsInvalidBecauseOfACheckWhereverItIsCompiled() throws Exception {
        var url = "file:" + Files.createTempDirectory("views").resolve("state");
        var state = machine(url);
        state.getExecutor().genesis(DIGEST.getOrigin(), List.of(transaction(Mutator.senderRules(false, 0, 0)),
                                                                transaction(batch("create domain d as int"))));
        execute(state, batch("create view early as select cast(1 as d) as x", "create view next as select x from early",
                             "alter domain d add constraint c check (value > 5)",
                             "create force view late as select cast(1 as d) as x"));
        var statements = new String[] { "select * from early", "select * from next", "select * from late" };
        sameWhenRestored(state, statements);
        var before = new ArrayList<String>();
        for (var sql : statements) {
            before.add(outcome(state, sql));
        }
        var height = heights.get(state);
        state.close();
        var again = machine(url);
        heights.put(again, height);
        for (int i = 0; i < statements.length; i++) {
            assertEquals(before.get(i), outcome(again, statements[i]));
        }
        sameWhenRestored(again, statements);
        execute(again, batch("alter domain d drop constraint c"));
        sameWhenRestored(again, statements);
        again.close();
    }

    /** What is over is over after the change, not in the midst of it */
    @Test
    public void aChangeIsCompleteOrNotThere() throws Exception {
        var state = state(false, 0, 0, TABLE);
        execute(state, batch("create table e(id int)", "create table big(id int primary key)",
                             "insert into big select x from system_range(1, 50000)"));
        for (int used = 9_990_000; used > 9_000_000; used -= 45_001) {
            var sql = List.of("set @x = (select sum(x) from system_range(1, " + used + "))",
                              "alter table big add column m int", "create index i on big(id)", "drop table big");
            execute(state, batch("create table if not exists big as select cast(x as int) id from system_range(1, 50000)"));
            for (int last = 2; last <= sql.size(); last++) {
                try {
                    execute(state, batch(sql.getFirst(), sql.get(last - 1)));
                } catch (ExecutionException e) {
                    assertTrue(e.getCause().getMessage().contains("steps"), e.getCause().getMessage());
                }
                execute(state, batch("drop index if exists i"));
            }
        }
        execute(state, batch("create table left_over as select count(*) c from information_schema.tables where table_name "
                             + "like '%COPY%'"));
        assertEquals(0, number(state, "select c from left_over"));
        execute(state, batch("create table if not exists big(id int)"));
        sameWhenRestored(state, "select count(*) from big", "insert into big(id) values(-1)");
    }

    /** The table with all that is in it is longer than a value may be, though no part of it is */
    @Test
    public void aTableWithALongTextIsReadAgain() throws Exception {
        var directory = Files.createTempDirectory("long");
        var url = "file:" + directory.resolve("state");
        var state = machine(url);
        state.getExecutor().genesis(DIGEST.getOrigin(), List.of(transaction(Mutator.senderRules(false, 0, 0)),
                                                                transaction(batch("create table u(x int, y int)"))));
        execute(state, batch("insert into u values(1, 1)"));
        for (var column : List.of("x", "y")) {
            execute(state, batch("comment on column u." + column + " is '" + column.repeat(700_000) + "'"));
        }
        sameWhenRestored(state, "update u set x = x + 1", "select * from u");
        var height = heights.get(state);
        execute(state, batch("update u set x = x + 1"));
        var update = state.getLastWork().getSteps();
        state.close();
        var again = machine(url);
        heights.put(again, height + 1);
        execute(again, batch("update u set x = x + 1"));
        assertEquals(update, again.getLastWork().getSteps());
        again.close();
    }

    @Test
    public void aBatchOfFailuresTakesNoLongerThanOneOfStatements() throws Exception {
        var state = state(false, 0, 0, TABLE);
        execute(state, batch("create table e(id int)"));
        refused(state, "", Collections.nCopies(100_000, "set @a = nosuch").toArray(String[]::new));
    }

    @Test
    public void whatIsNotInACheckpointIsRefused() throws Exception {
        var state = state(true, 0, 0, TABLE);
        execute(state, batch("create table e(id int)"));
        refused(state, "REFERENTIAL_INTEGRITY", "alter table t set referential_integrity false");
        refused(state(false, 0, 0, "create table e(id int)"), "CATALOG", "set catalog 'x'");
    }

    private int number(SqlStateMachine state, String sql) throws Exception {
        try (var connection = state.newConnection(); var statement = connection.createStatement();
             var result = statement.executeQuery(sql)) {
            assertTrue(result.next());
            return result.getInt(1);
        }
    }

    private void sameWhenRestored(SqlStateMachine state, String... statements) throws Exception {
        var height = ULong.valueOf(heights.get(state));
        var file = state.getCheckpointer().apply(height);
        var restored = machine("mem:" + System.nanoTime());
        restored.getBootstrapper()
                .accept(CheckpointRestoreTest.block(height.longValue()),
                        CheckpointRestoreTest.checkpoint(Files.readAllBytes(file.toPath())));
        heights.put(restored, heights.get(state));
        for (var sql : statements) {
            var outcomes = new ArrayList<String>();
            for (var member : List.of(state, restored)) {
                outcomes.add(outcome(member, sql));
            }
            assertEquals(outcomes.getFirst(), outcomes.getLast(), sql);
        }
    }

    private String outcome(SqlStateMachine member, String sql) throws Exception {
        String failure = null;
        try {
            execute(member, sql.startsWith("select") ? one(member, sql) : batch(sql));
        } catch (ExecutionException e) {
            failure = e.getCause().getMessage();
        }
        return failure + " " + member.getLastWork().getSteps() + "/" + member.getLastWork().getBytes();
    }

    /** A condition of 60,000 terms takes milliseconds for each row, whether a statement has it or a table */
    @Test
    public void aRowCostsWhatIsDoneWithIt() throws Exception {
        var state = state(false, 0, 0, TABLE);
        var terms = IntStream.range(0, 60_000).mapToObj(i -> "id + " + i).collect(Collectors.joining(", "));
        execute(state, batch("create table w(id int)", "create table c(id int)", "insert into w select x from system_range(1, 100)",
                             "alter table c add check (greatest(" + terms + ") >= 0)"));
        execute(state, batch("delete from w where greatest(" + terms + ") < 0"));
        assertTrue(state.getLastWork().getSteps() > 400_000, "steps: " + state.getLastWork().getSteps());
        execute(state, batch("insert into c select id from w"));
        assertTrue(state.getLastWork().getSteps() > 400_000, "steps: " + state.getLastWork().getSteps());

        // the rows that a statement brings along do not make each other dearer
        execute(state, batch("insert into w values " + IntStream.range(0, 20_000)
                                                                .mapToObj(i -> "(" + (1_000_000 + i) + ")")
                                                                .collect(Collectors.joining(", "))));
        assertTrue(state.getLastWork().getSteps() < 400_000, "steps: " + state.getLastWork().getSteps());
    }

    /** Each takes some ten microseconds or more for a row. What it costs is counted here, as how long it takes depends */
    @Test
    public void whatFunctionsMakeCostsByItsLength() throws Exception {
        var state = state(false, 0, 0, TABLE);
        execute(state, batch("create table e(id int)"));
        var time = "dateadd(second, x, timestamp '2026-01-01 00:00:00')";
        var number = "(cast(x as decfloat(900)) / 7)";
        for (var condition : List.of("replace(repeat('a', 990) || x, 'a', '') = 'q'", "rawtohex(repeat('a', 490) || x) = 'q'",
                                     number + " < 0", "mod(" + number + ", 3) < 0", "to_char(" + number + ") = 'q'",
                                     "mod(cast(x as numeric(1000, 990)), 3) < 0", "to_char(x, repeat('9', 1000)) = 'q'",
                                     "to_char(" + time + ", repeat('-', 1000)) = 'q'", "to_char(1000000 + x, 'RN') = 'q'")) {
            execute(state, batch("insert into e select x from system_range(1, 1000) where " + condition));
            assertTrue(state.getLastWork().getSteps() > 7_000, condition + ": " + state.getLastWork().getSteps());
        }
        // these have a price of their own, far above that of what they make
        for (var condition : List.of("to_char(" + time + ", repeat('-', 1000)) = 'q'", "mod(" + number + ", " + number + ") < 0")) {
            execute(state, batch("insert into e select x from system_range(1, 1000) where " + condition));
            assertTrue(state.getLastWork().getSteps() > (condition.startsWith("mod") ? 2_000_000 : 700_000),
                       condition + ": " + state.getLastWork().getSteps());
        }
        // and these take as long for a short value
        for (var condition : List.of("compress(cast(x as varbinary), 'DEFLATE') = x'00'", "replace(x, '1', '') = 'q'", "upper(x) = 'q'",
                                     "left(x, 3) = 'q'", "mod(cast('1e999' as decfloat), x) < 0")) {
            execute(state, batch("insert into e select 1 from system_range(1, 1000) where x + 1 < 0"));
            var without = state.getLastWork().getSteps();
            execute(state, batch("insert into e select 1 from system_range(1, 1000) where " + condition));
            assertTrue(state.getLastWork().getSteps() >= without + 1_000, condition + ": " + state.getLastWork().getSteps());
        }
        refused(state, "digits", "insert into e select x from system_range(1, 2) where cast(x as decfloat(19000)) / 7 < 0");
        refused(state, "digits", "insert into e select 1 where cast(1 as numeric(19000, 18000)) < 1");
        refused(state, "characters", "insert into e select 1 where to_char(2000000000, 'RN') = 'q'");
        // what numbers have when nobody says how many digits
        execute(state, batch("insert into e select 1 where cast(1 as numeric(20)) / 7 / 7 / 7 / 7 < 0 or 1e0 / 3 < 0 or 1e300 < 0 "
                             + "or cast(1.7e308 as numeric(400)) < 0"));
    }

    /** A value from a sequence takes a part of writing the sequence, which the member does for many values at once */
    @Test
    public void aValueOfASequenceCostsTheSameEachTime() throws Exception {
        var state = state(false, 0, 0, "create sequence q", "create sequence n no cache", "create table e(v bigint)");
        execute(state, batch("insert into e select 1 from system_range(1, 1000)"));
        var without = state.getLastWork().getSteps();
        for (var price : Map.of("q", 1, "n", 17).entrySet()) {
            var steps = new HashSet<Long>();
            for (int i = 0; i < 3; i++) {
                execute(state, batch("insert into e select next value for " + price.getKey() + " from system_range(1, 1000)"));
                steps.add(state.getLastWork().getSteps());
            }
            assertEquals(1, steps.size(), price.getKey() + ": " + steps);
            assertEquals(price.getValue().doubleValue(), (steps.iterator().next() - without) / 1000d, 0.1);
        }
    }

    /** H2 parses a geometry when it needs its bounds, and keeps those. That must not depend on where it happens first */
    @Test
    public void aGeometryCostsTheSameEachTime() throws Exception {
        var geometry = "cast('" + "GEOMETRYCOLLECTION (".repeat(100) + "POINT (1 1)" + ")".repeat(100) + "' as geometry)";
        var founding = new ArrayList<>(List.of("create table g(id int primary key, v geometry)", "create table w(id int)", "create table e(id int)",
                                               "create domain d0 as geometry check (value && cast('POINT (1 1)' as geometry))"));
        for (int i = 1; i <= 99; i++) {
            founding.add("create domain d" + i + " as geometry check (cast(value as d" + (i - 1) + ") is not null)");
        }
        var state = state(false, 0, 0, founding.toArray(String[]::new));
        execute(state, batch("insert into g select x, " + geometry + " from system_range(1, 2)"));
        var use = "insert into w select id from g where id = %d and cast(v as d99) is not null";
        try (var connection = state.newConnection(); var query = connection.createStatement();
             var results = query.executeQuery("select id from g where v && cast('POINT (1 1)' as geometry)")) {
            assertTrue(results.next());
        }
        execute(state, batch(use.formatted(2)));
        var after = state.getLastWork().getSteps();
        sameWhenRestored(state, use.formatted(1), "select * from w");
        execute(state, batch(use.formatted(1)));
        assertEquals(after, state.getLastWork().getSteps());

        for (var sender : List.of("cast('" + "GEOMETRYCOLLECTION (".repeat(101) + "POINT (1 1)" + ")".repeat(101) + "' as geometry)",
                                  "cast(cast(x'" + "000000000700000001".repeat(101)
                                  + "00000000013ff00000000000003ff0000000000000' as varbinary) as geometry)")) {
            refused(state, "conversion", "insert into g values(3, " + sender + ")");
            try (var connection = state.newConnection(); var query = connection.createStatement()) {
                assertThrows(SQLException.class, () -> query.executeQuery("select " + sender));
            }
        }
    }

    /** H2 keeps what it parsed for as long as there is memory, and a member that restored a checkpoint has nothing yet */
    @Test
    public void jsonCostsTheSameEachTime() throws Exception {
        var state = state(false, 0, 0, "create table j(id int primary key, d json)", "create table w(v json)", "create table n(v int)");
        execute(state, batch("insert into j select x, ('[' || repeat(repeat('7', 300) || ',', 100) || '1]') format json "
                             + "from system_range(1, 10)", "insert into j values (11, json '{\"a\": [1, 2, 3]}')"));
        var uses = new String[] { "insert into w select d[1] from j where id < 11", "insert into w select (d).\"a\" from j where id = 11",
                                  "insert into n select cardinality(d) from j where id < 11",
                                  "insert into w select c from unnest((select d from j where id = 1)) u(c)" };
        for (var use : uses) {
            execute(state, batch(use));
            var first = state.getLastWork().getSteps();
            execute(state, batch(use));
            assertEquals(first, state.getLastWork().getSteps(), use);
        }
        number(state, "select count(d[2]) from j");
        sameWhenRestored(state, uses);
        sameWhenRestored(state, uses);
    }

    /** The parameters are read once, and the text is gone through for each row */
    @Test
    public void aParameterCostsAQuarterOfWhatTextDoes() throws Exception {
        var state = state(false, 0, 0, TABLE);
        execute(state, batch("create table e(id int)"));
        var insert = "insert into e select 1 from system_range(1, 1000) where cast(x as varchar) = ";
        execute(state, Txn.newBuilder()
                          .setBatchUpdate(state.getMutator(null).batchOf(insert + "?", List.of(List.of("q".repeat(8000)))))
                          .build());
        var parameter = state.getLastWork().getSteps();
        execute(state, batch(insert + "'" + "q".repeat(8000) + "'"));
        assertTrue(parameter > 10_000 && parameter * 3 / 2 < state.getLastWork().getSteps(),
                   parameter + " and " + state.getLastWork().getSteps());
    }

    /** Rows given with VALUES go into a table one by one */
    @Test
    public void manyRowsInOneStatementAreTaken() throws Exception {
        var state = state(false, 0, 0, TABLE);
        execute(state, batch("create table bulk(id int primary key, s varchar)"));
        var rows = IntStream.range(0, 3000).mapToObj(i -> "(" + i + ", 'text " + i + "')").collect(Collectors.joining(", "));
        execute(state, batch("insert into bulk values " + rows));
        execute(state, batch("merge into bulk key(id) values " + rows));
        assertTrue(state.getLastWork().getSteps() < Work.DEFAULT_STEPS / 2, "steps: " + state.getLastWork().getSteps());
    }

    private void refused(SqlStateMachine state, String why, String... sql) throws Exception {
        var before = System.nanoTime();
        var failure = assertThrows(ExecutionException.class, () -> execute(state, batch(sql)), sql[sql.length - 1]);
        var seconds = Duration.ofNanos(System.nanoTime() - before).toSeconds();
        assertTrue(String.valueOf(failure.getCause().getMessage()).contains(why),
                   sql[sql.length - 1].lines().findFirst().map(s -> s.substring(0, Math.min(100, s.length()))).orElse("") + ": "
                   + String.valueOf(failure.getCause().getMessage()).substring(0, Math.min(300, String.valueOf(
                   failure.getCause().getMessage()).length())));
        assertTrue(seconds < 20, "seconds: " + seconds);
        execute(state, one(state, "select count(*) from e"));
    }

    /** Views that are invalid are in the checkpoint too, and those that read them */
    @ParameterizedTest
    @ValueSource(strings = { "create view low as select n, 1 as c from t;create view s as select 1 as c from low;"
                             + "alter table t alter column n rename to m",
                             "create force view x as select 1 as c from s;create force view s as select 1 as c from x;"
                             + "create index ts4 on t(n, id)",
                             "create force view x as select count(*) c from s;create force view s as select count(*) c from x",
                             "create force view x as select id from t where exists(select 1 from s);"
                             + "create force view s as select id from t where exists(select 1 from x);create table z(id int)" })
    public void aCheckpointWithInvalidViewsIsRestored(String statements) throws Exception {
        var first = state(0, 0, TABLE);
        for (var sql : statements.split(";")) {
            execute(first, batch(sql));
        }
        var height = ULong.valueOf(heights.get(first));
        var file = first.getCheckpointer().apply(height);
        var restored = machine("mem:" + System.nanoTime());
        restored.getBootstrapper()
                .accept(CheckpointRestoreTest.block(height.longValue()),
                        CheckpointRestoreTest.checkpoint(Files.readAllBytes(file.toPath())));
        heights.put(restored, heights.get(first));
        var results = new ArrayList<String>();
        for (var state : List.of(first, restored)) {
            var failure = assertThrows(ExecutionException.class, () -> execute(state, one(state, "select * from s")));
            results.add(failure.getCause().getMessage() + state.getLastWork().getSteps());
            execute(state, batch("create or replace view s as select 1 as c from t"));
            execute(state, one(state, "select * from s"));
            results.set(results.size() - 1, results.getLast() + " " + state.getLastWork().getSteps());
        }
        assertEquals(results.getFirst(), results.getLast());
    }

    @Test
    public void aStatementThatIsExecutedByAnotherIsFollowedByTheViews() throws Exception {
        var state = state(0, 0, TABLE);
        execute(state, batch("create view v as select n from t"));
        execute(state, batch("execute immediate 'alter table t alter column n rename to m'"));
        var failure = assertThrows(ExecutionException.class, () -> execute(state, one(state, "select * from v")));
        assertTrue(failure.getCause().getMessage().contains("invalid"), failure.getCause().getMessage());
    }

    /** The copy that H2 makes goes again, and the table is what it was */
    @Test
    public void aTableIsWholeAfterItsChangeWasRefused() throws Exception {
        var state = state(0, 0, "create table big(id int primary key, s varchar)");
        for (int i = 0; i < 4; i++) {
            execute(state, batch("insert into big select x + %d, space(900) from system_range(1, 20000)".formatted(i * 20000)));
        }
        assertThrows(ExecutionException.class, () -> execute(state, batch("alter table big add column n int")));
        execute(state, batch("create table result as select count(*) c from information_schema.tables where table_name like "
                             + "'%COPY%'", "create table rows as select count(*) c, max(length(s)) l from big"));
        try (var connection = state.newConnection(); var statement = connection.createStatement()) {
            for (var expected : Map.of("select c from result", 0, "select c from rows", 80000).entrySet()) {
                var result = statement.executeQuery(expected.getKey());
                assertTrue(result.next());
                assertEquals(expected.getValue(), result.getInt(1), expected.getKey());
            }
        }
    }

    /** Compiling it would not end, and the end of the stack stops a member */
    @Test
    public void aViewCannotReadItself() throws Exception {
        var state = state(0, 0, TABLE);
        execute(state, batch("create view low as select id, n from t", "create view a0 as select id, n from low",
                             "create view a1 as select x.id, y.n from a0 x join low y on x.id = y.id"));
        for (var query : List.of("select id, n from low", "select id, n from a0", "select id, n from a1",
                                 "select id, n from t where n in (select n from a1)",
                                 "select id, (select max(n) from a0) as n from t",
                                 "select id, n from (select id, n from a0) union all select id, n from t")) {
            for (var kind : List.of("view", "force view")) {
                var failure = assertThrows(ExecutionException.class,
                                           () -> execute(state, batch("create or replace " + kind + " low as " + query)));
                assertTrue(failure.getCause().getMessage().contains("reading itself"), failure.getCause().getMessage());
                execute(state, one(state, "select n from a1 where id = 5"));
            }
        }
        execute(state, batch("create force view s as select * from s"));
        assertThrows(ExecutionException.class, () -> execute(state, one(state, "select * from s")));
        execute(state, batch("create or replace view low as select id, n + 1 as n from t"));
        execute(state, one(state, "select n from a1 where id = 5"));
    }

    @Test
    public void theLimitsAreExact() throws Exception {
        var sql = "insert into t select x + 5000, 2, 'more' from system_range(1, 500)";
        var free = state(0, 0, TABLE);
        execute(free, batch(sql));
        var steps = free.getLastWork().getSteps();
        var bytes = free.getLastWork().getBytes();

        execute(state(steps, bytes, TABLE), batch(sql));
        var few = state(steps - 1, bytes, TABLE);
        assertThrows(ExecutionException.class, () -> execute(few, batch(sql)));
        var small = state(steps, bytes - 1, TABLE);
        assertThrows(ExecutionException.class, () -> execute(small, batch(sql)));
    }

    /** The whole transaction counts, and a script that catches the failure does not go on */
    @Test
    public void whatIsOverStaysOver() throws Exception {
        var state = state(0, 0, TABLE);
        var part = "update t set n = 1 where id = 1 and (select count(*) from t a, t b) > 0";
        execute(state, batch(part));
        assertThrows(ExecutionException.class,
                     () -> execute(state, batch(Collections.nCopies(12, part).toArray(String[]::new))));

        var script = Txn.newBuilder().setScript(state.getMutator(null).callScript("test.Again", "call", """
            package test;
            import java.sql.*;
            public class Again {
                public int call(Connection connection) throws SQLException {
                    try (Statement s = connection.createStatement()) {
                        s.execute("insert into t values(-1, 1, 'first')");
                        try {
                            s.execute("select count(*) from t a, t b, t c");
                        } catch (SQLException e) {
                            // goes on
                        }
                    }
                    return 1;
                }
            }""")).build();
        var failure = assertThrows(ExecutionException.class, () -> execute(state, script));
        assertTrue(failure.getCause().getMessage().contains("in a transaction"), failure.getCause().getMessage());
        try (var connection = state.newConnection(); var statement = connection.createStatement();
             var rows = statement.executeQuery("select count(*) from t where id = -1")) {
            assertTrue(rows.next());
            assertEquals(0, rows.getInt(1));
        }
    }

    @Test
    public void theGenesisMayDoTenTimesAsMuch() throws Exception {
        var sql = "insert into t select x + 5000, 2, 'more' from system_range(1, 50000)";
        var state = state(100_000, 0, TABLE[0], TABLE[1], TABLE[2], sql);
        try (var connection = state.newConnection(); var statement = connection.createStatement();
             var rows = statement.executeQuery("select count(*) from t")) {
            assertTrue(rows.next());
            assertEquals(51_000, rows.getInt(1));
        }
        assertThrows(ExecutionException.class,
                     () -> execute(state, batch("insert into t select id + 100000, n, s from t")));
    }

    @Test
    public void whatApplicationsDoIsFarBelowTheLimits() throws Exception {
        var state = state(0, 0, TABLE);
        var inserts = new String[1000];
        for (int i = 0; i < inserts.length; i++) {
            inserts[i] = "insert into t values(%d, %d, 'a row of an application')".formatted(i + 2000, i);
        }
        execute(state, batch(inserts));
        var work = state.getLastWork();
        assertTrue(work.getSteps() < Work.DEFAULT_STEPS / 100, "steps: " + work.getSteps());
        assertTrue(work.getBytes() < Work.DEFAULT_BYTES / 100, "bytes: " + work.getBytes());
    }

    /** What each change of the schema looks at grows with the number of tables */
    @Test
    public void manyTablesAreRefused() throws Exception {
        var state = state(0, 0, TABLE);
        var tables = new String[20_000];
        for (int i = 0; i < tables.length; i++) {
            tables[i] = "create table m%d(id int primary key)".formatted(i);
        }
        var failure = assertThrows(ExecutionException.class, () -> execute(state, batch(tables)));
        assertTrue(failure.getCause().getMessage().contains("in a transaction"), failure.getCause().getMessage());
    }

    /** The planner tries many orders of the tables, each with all conditions */
    @Test
    public void whatTakesLongToPlanIsRefused() throws Exception {
        var state = state(0, 0, TABLE);
        for (int tables : new int[] { 30, 60, 100, 1500 }) {
            var from = new StringJoiner(", ");
            var where = new StringJoiner(" and ");
            for (int i = 0; i < tables; i++) {
                from.add("t a" + i);
            }
            for (int i = 1; i < tables; i++) {
                where.add("a%d.id = a%d.id".formatted(i, i - 1));
            }
            var sql = "create table j%d as select a0.id from %s where %s".formatted(tables, from, where);
            var before = System.nanoTime();
            if (tables > 1000) {
                assertThrows(ExecutionException.class, () -> execute(state, batch(sql)));
            } else {
                execute(state, batch(sql));
            }
            assertTrue(Duration.ofNanos(System.nanoTime() - before).toSeconds() < 10, "tables: " + tables);
        }
        // each of them is cheap to plan
        var derived = "select a.id from t a, t b, t c, t d, t e, t f, t g where a.id = b.id and c.n = d.n and e.id = f.id";
        var many = "delete from t where id in (" + String.join(") or id in (", Collections.nCopies(3000, derived)) + ")";
        assertThrows(ExecutionException.class, () -> execute(state, batch(many)));
    }

    /** Where the stack ends is not the same for all members */
    @Test
    public void aLongCascadeIsRefused() throws Exception {
        var state = state(0, 0, "create table chain(id int primary key, p int references chain(id) on delete cascade)",
                          "insert into chain values(0, null)",
                          "insert into chain select x, x - 1 from system_range(1, 5000)",
                          "insert into chain select 10000 + x, nullif(x - 1, -1) + 10000 from system_range(0, 100)");
        var failure = assertThrows(ExecutionException.class,
                                   () -> execute(state, batch("delete from chain where id = 0")));
        assertTrue(failure.getCause().getMessage().contains("levels"), failure.getCause().getMessage());
        execute(state, batch("delete from chain where id = 10000"));
    }

    /** A regular expression can take for ever, or all of the stack, and none of it can be counted */
    @Test
    public void regularExpressionsAreForGroupsThatAllowCode() throws Exception {
        var expressions = List.of("update t set n = 1 where id = (select count(*) from t where s regexp 'row 1.*')",
                                  "update t set n = 1 where id = (select count(*) from t where regexp_like(s, 'row 1.*'))",
                                  "update t set n = 1 where id = (select count(regexp_replace(s, 'r.w', 'x')) from t)",
                                  "update t set n = 1 where id = (select count(regexp_substr(s, 'r.w')) from t)");
        var closed = state(false, 0, 0, TABLE);
        var open = state(true, 0, 0, TABLE);
        for (var sql : expressions) {
            var failure = assertThrows(ExecutionException.class, () -> execute(closed, batch(sql)), sql);
            assertTrue(failure.getCause().getMessage().contains("regular expression"), failure.getCause().getMessage());
            execute(open, batch(sql));
        }
    }

    @Test
    public void whatAScriptDoesCounts() throws Exception {
        var state = state(0, 0, TABLE);
        var script = Txn.newBuilder().setScript(state.getMutator(null).callScript("test.Much", "call", """
            package test;
            import java.sql.*;
            public class Much {
                public int call(Connection connection) throws SQLException {
                    try (Statement s = connection.createStatement()) {
                        s.execute("select count(*) from t a, t b, t c");
                    }
                    return 1;
                }
            }""")).build();
        assertThrows(ExecutionException.class, () -> execute(state, script));
        assertTrue(state.getLastWork().isOver());
    }

    @Test
    public void anEventCountsByItsLength() throws Exception {
        var state = state(0, 0, TABLE);
        execute(state, batch("call delos_internal.publish('c', '{\"a\": 1}')"));
        var small = state.getLastWork().getSteps();
        execute(state, batch("call delos_internal.publish('c', '{\"a\": \"" + "x".repeat(500_000) + "\"}')"));
        assertTrue(state.getLastWork().getSteps() > small + 400, small + " and " + state.getLastWork().getSteps());
    }

    /** Nor does a script that is refused make the error one of the transaction */
    @Test
    public void aMemberOutOfMemoryStopsWithARefusedScriptToo() throws Exception {
        var state = state(false, 0, 0, TABLE[0], "create alias too_much for '" + WorkTest.class.getName() + ".tooMuch'");
        var txn = Txn.newBuilder()
                     .setBatched(BatchedTransaction.newBuilder()
                                                   .addTransactions(batch("insert into t values(1, too_much(), '')"))
                                                   .addTransactions(Txn.newBuilder().setScript(Script.getDefaultInstance())))
                     .build();
        var failure = assertThrows(IllegalStateException.class, () -> execute(state, txn));
        assertInstanceOf(OutOfMemoryError.class, failure.getCause());
    }

    /** In a group that allows it: the time limit is of the transaction that sets it */
    @Test
    public void aTimeLimitDoesNotReachTheNextTransaction() throws Exception {
        var state = state(true, 0, 0, TABLE);
        execute(state, batch("set query_timeout 50", "update t set n = 1 where id = 1"));
        Thread.sleep(100);
        execute(state, batch("update t set n = (select count(*) from t a join t b on b.id = a.n) where id < 20"));
    }

    @Test
    public void aRestoredMemberHasTheLimitsOfTheGroup() throws Exception {
        var first = state(50_000, 2_000_000, TABLE);
        var height = ULong.valueOf(heights.get(first));
        var file = first.getCheckpointer().apply(height);
        var restored = machine("mem:" + System.nanoTime());
        restored.getBootstrapper()
                .accept(CheckpointRestoreTest.block(height.longValue()),
                        CheckpointRestoreTest.checkpoint(Files.readAllBytes(file.toPath())));
        heights.put(restored, heights.get(first));
        for (var state : List.of(first, restored)) {
            for (var sql : Map.of("create table x as select sum(x) c from system_range(1, 100000)", "50000 steps",
                                  "create table y as select space(1000) || x s from system_range(1, 3000)",
                                  "2000000 bytes").entrySet()) {
                var failure = assertThrows(ExecutionException.class, () -> execute(state, batch(sql.getKey())));
                assertTrue(failure.getCause().getMessage().contains(sql.getValue()), failure.getCause().getMessage());
            }
        }
    }

    @Test
    public void aLimitBelowZeroIsRefused() throws Exception {
        for (var limits : List.of(new long[] { -1, 0 }, new long[] { 0, -1 }, new long[] { Long.MAX_VALUE, 0 })) {
            assertThrows(IllegalArgumentException.class, () -> Mutator.senderRules(true, limits[0], limits[1]));
            var state = machine("mem:" + System.nanoTime());
            var rules = SenderRules.newBuilder().setCodeAllowed(true).setSteps(limits[0]).setBytes(limits[1]);
            state.getExecutor()
                 .genesis(DIGEST.getOrigin(), List.of(transaction(Txn.newBuilder().setSenders(rules).build()),
                                                      transaction(batch(TABLE))));
            execute(state, batch("insert into t values(0, 0, 'fine')"));
            assertThrows(ExecutionException.class,
                         () -> execute(state, one(state, "select count(*) from t a, t b, t c")));
        }
    }

    /** Whether the memory is enough can differ from member to member, so the transaction must not be what fails */
    @Test
    public void aMemberOutOfMemoryStops() throws Exception {
        var insert = batch("insert into t values(1, too_much(), '')");
        for (var txn : List.of(insert, Txn.newBuilder()
                                          .setBatched(BatchedTransaction.newBuilder().addTransactions(insert))
                                          .build())) {
            var state = state(0, 0, TABLE[0], "create alias too_much for '" + WorkTest.class.getName() + ".tooMuch'");
            var failure = assertThrows(IllegalStateException.class, () -> execute(state, txn));
            assertInstanceOf(OutOfMemoryError.class, failure.getCause());
            assertThrows(IllegalStateException.class, () -> execute(state, batch("insert into t values(2, 2, '')")));
        }
    }

    public static int tooMuch() {
        throw new OutOfMemoryError("for the test");
    }

    private SqlStateMachine state(long steps, long bytes, String... founding) {
        return state(true, steps, bytes, founding);
    }

    private SqlStateMachine state(boolean codeAllowed, long steps, long bytes, String... founding) {
        var state = machine("mem:" + System.nanoTime());
        state.getExecutor()
             .genesis(DIGEST.getOrigin(),
                      List.of(transaction(Mutator.senderRules(codeAllowed, steps, bytes)), transaction(batch(founding))));
        return state;
    }

    private SqlStateMachine machine(String where) {
        var state = new SqlStateMachine(DIGEST.getOrigin(), "jdbc:h2:" + where, new Properties(),
                                        new File(directory, "checkpoints-" + states.size()));
        states.add(state);
        heights.put(state, 0);
        return state;
    }

    private static Txn one(SqlStateMachine state, String sql) {
        return sql.startsWith("select") || sql.startsWith("with")
               ? Txn.newBuilder().setStatement(state.getMutator(null).statement(sql)).build() : batch(sql);
    }

    private static Txn batch(String... sql) {
        return Txn.newBuilder().setBatch(Mutator.batch(sql)).build();
    }

    private static Transaction transaction(Txn txn) {
        return Transaction.newBuilder().setContent(txn.toByteString()).build();
    }

    private Object execute(SqlStateMachine state, Txn txn) throws Exception {
        var result = new CompletableFuture<Object>();
        var height = ULong.valueOf(heights.merge(state, 1, Integer::sum));
        var executor = state.getExecutor();
        executor.beginBlock(height, DIGEST.digest("" + height));
        executor.execute(0, DIGEST.getOrigin(), transaction(txn), result);
        executor.endBlock(height, DIGEST.digest("" + height));
        return result.get();
    }
}
