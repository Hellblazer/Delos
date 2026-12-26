/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.choam.Session;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.state.proto.EXECUTION;
import com.hellblazer.delos.state.proto.Txn;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.Time;
import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The arguments of statements and calls, and what comes back
 *
 * @author hal.hildebrand
 */
public class ArgumentsTest {

    private final TimeZone zone = TimeZone.getDefault();
    private SqlStateMachine machine;
    private Mutator         mutator;
    private int             index;

    @BeforeEach
    public void before() throws Exception {
        machine = new SqlStateMachine("jdbc:h2:mem:arguments-" + UUID.randomUUID(), new Properties(),
                                      new File("target/chkpoints"));
        mutator = machine.getMutator((Session) null);
        machine.getExecutor().genesis(DigestAlgorithm.DEFAULT.getLast(), Collections.emptyList());
        machine.getExecutor().beginBlock(ULong.valueOf(1), DigestAlgorithm.DEFAULT.getOrigin());
        // a statement that answers no rows fails until then
        submit(Txn.newBuilder().setIdempotency(Mutator.idempotencyConfig(0)));
    }

    @AfterEach
    public void after() {
        TimeZone.setDefault(zone);
        machine.close();
    }

    @SuppressWarnings("unchecked")
    private <T> T submit(Txn.Builder txn) throws Exception {
        var done = new CompletableFuture<Object>();
        machine.getExecutor()
               .execute(index++, DigestAlgorithm.DEFAULT.getOrigin(),
                        Transaction.newBuilder().setContent(txn.build().toByteString()).build(), done);
        return (T) done.get(10, TimeUnit.SECONDS);
    }

    private List<ResultSet> statement(EXECUTION execution, String sql, Object... args) throws Exception {
        return submit(Txn.newBuilder().setStatement(mutator.statement(execution, sql, args)));
    }

    @Test
    public void aStatementHasItsArguments() throws Exception {
        submit(Txn.newBuilder().setBatch(Mutator.batch("create table t(id int, name varchar)")));
        statement(EXECUTION.UPDATE, "insert into t values (?, ?)", 7, "seven");
        var rows = statement(EXECUTION.QUERY, "select name from t where id = ?", 7).getFirst();
        assertTrue(rows.next());
        assertEquals("seven", rows.getString(1));
        assertFalse(rows.next());
    }

    @Test
    public void aDateIsTheSameDayInEveryZone() throws Exception {
        submit(Txn.newBuilder().setBatch(Mutator.batch("create table t(d date, t time(3))")));
        for (var id : List.of("America/Los_Angeles", "UTC", "Asia/Tokyo")) {
            TimeZone.setDefault(TimeZone.getTimeZone(id));
            var date = Date.valueOf("2020-06-15");
            var time = new Time(Time.valueOf("23:30:01").getTime() + 250);
            statement(EXECUTION.UPDATE, "insert into t values (?, ?)", date, time);

            var text = statement(EXECUTION.QUERY, "select cast(d as varchar), cast(t as varchar) from t").getFirst();
            assertTrue(text.next());
            assertEquals("2020-06-15", text.getString(1), id);
            assertEquals("23:30:01.25", text.getString(2), id);

            var rows = statement(EXECUTION.QUERY, "select d, t from t").getFirst();
            assertTrue(rows.next());
            assertEquals(date, rows.getDate(1), id);
            assertEquals(time, rows.getTime(2), id);

            var call = this.<SqlStateMachine.CallResult>submit(Txn.newBuilder().setCall(
            mutator.call(EXECUTION.EXECUTE, "? = call cast(? as date)", List.<java.sql.SQLType>of(java.sql.JDBCType.DATE),
                         LocalDate.of(2020, 6, 15))));
            assertEquals(date, call.outValues.getFirst(), id);
            var script = this.<ResultSet>submit(Txn.newBuilder().setScript(mutator.callScript("test.Days", "days", """
                package test;
                public class Days {
                    public java.sql.ResultSet days(java.sql.Connection connection) throws java.sql.SQLException {
                        return connection.createStatement().executeQuery("select d, t from t");
                    }
                }""")));
            assertTrue(script.next());
            assertEquals(date, script.getDate(1), id);
            assertEquals(time, script.getTime(2), id);
            statement(EXECUTION.UPDATE, "delete from t");
        }
    }
}
