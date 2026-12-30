/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package org.h2.engine;

import org.h2.jdbc.JdbcConnection;
import org.h2.util.MathUtils;
import org.h2.value.Value;
import org.h2.value.ValueChar;
import org.h2.value.ValueDecfloat;
import org.h2.value.ValueNumeric;
import org.h2.value.ValueVarbinary;
import org.h2.value.ValueVarchar;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What H2 takes from its process, and a member must not.
 *
 * @author hal.hildebrand
 */
public class SameOnAllMembersTest {
    private JdbcConnection connection;

    @BeforeEach
    public void open() throws Exception {
        MathUtils.SECURE_RANDOM.set(random());
        connection = new JdbcConnection("jdbc:h2:mem:" + UUID.randomUUID(), new Properties(), "", "", false);
    }

    @AfterEach
    public void close() throws Exception {
        connection.close();
        MathUtils.SECURE_RANDOM.remove();
    }

    /** The numbers are fixed: a hash that differs between two processes fails here in one of them */
    @Test
    public void theHashOfAValueIsNotOfTheProcess() {
        assertEquals(Value.VARCHAR ^ "a".hashCode(), ValueVarchar.get("a").hashCode());
        assertEquals(Value.CHAR ^ "a".hashCode(), ValueChar.get("a").hashCode());
        assertEquals(Value.NUMERIC * 31 + new BigDecimal("1.5").hashCode(),
                     ValueNumeric.get(new BigDecimal("1.5")).hashCode());
        assertEquals(Value.DECFLOAT * 31 + new BigDecimal("1.5").hashCode(),
                     ValueDecfloat.get(new BigDecimal("1.5")).hashCode());
        assertEquals(Value.DECFLOAT * 31 + 1, ValueDecfloat.NAN.hashCode());
        assertEquals(Value.DECFLOAT * 31 + 2, ValueDecfloat.POSITIVE_INFINITY.hashCode());
        assertEquals(Value.DECFLOAT * 31 + 3, ValueDecfloat.NEGATIVE_INFINITY.hashCode());
        assertEquals(90393, ValueVarbinary.get(new byte[] { 1, 2, 3 }).hashCode());
    }

    /** It is in the checkpoint. With the hash of the class it was 46, 51 or 52, depending on the process */
    @Test
    public void theSelectivityIsNotOfTheProcess() throws Exception {
        execute("create table t(v varchar array)",
                "insert into t select array[char(60 + a.x), char(300 + b.x)] from system_range(0, 40) a, system_range(0, 70) b",
                "analyze");
        assertEquals(List.of("46"),
                     query("select selectivity from information_schema.columns where table_name = 'T'"));
    }

    @Test
    public void aDropNamesTheFirstTableThatIsNeeded() throws Exception {
        var names = new ArrayList<String>();
        for (var i = 0; i < 20; i++) {
            names.add("T" + i);
            execute("create table t" + i + "(i int)", "create view v" + i + " as select * from t" + i);
        }
        var error = assertThrows(SQLException.class, () -> execute("drop table " + String.join(", ", names) + " restrict"));
        assertTrue(error.getMessage().startsWith("Cannot drop \"T0\""), error.getMessage());
    }

    @Test
    public void unixTimeIsInUtc() throws Exception {
        var zone = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"));
            execute("set mode MySQL");
            assertEquals(List.of("1970-01-01 00:00:00"), query("select from_unixtime(0)"));
            assertEquals(List.of("00"), query("select from_unixtime(0, '%H')"));
        } finally {
            TimeZone.setDefault(zone);
        }
    }

    /** A reader has no block, and may run on the thread of the one that has */
    @Test
    public void aReaderHasItsOwnRandomNumbers() throws Exception {
        execute("create table t(i int, j int)", "insert into t select x, mod(x * 7919, 1000) from system_range(1, 999)");
        MathUtils.SECURE_RANDOM.set(random());
        read("select random_uuid()", "select j from t order by j limit 3");
        assertEquals(random().nextLong(), MathUtils.secureRandomLong());

        MathUtils.SECURE_RANDOM.remove();
        assertEquals(List.of("1", "2", "3"), read("select j from t order by j limit 3"));
        assertEquals(1, read("select random_uuid()").size());
        assertThrows(SQLException.class, () -> query("select random_uuid()"));
        MathUtils.SECURE_RANDOM.set(random());
    }

    @Test
    public void aStatementIsNotPreparedWhileAnotherThreadHasTheSession() throws Exception {
        var session = (SessionLocal) connection.getSession();
        var prepared = new CompletableFuture<Object>();
        session.lock();
        try {
            Thread.ofVirtual().start(() -> prepared.complete(session.prepareCommand("select 1", 0)));
            assertThrows(TimeoutException.class, () -> prepared.get(200, TimeUnit.MILLISECONDS));
        } finally {
            session.unlock();
        }
        assertNotNull(prepared.get(10, TimeUnit.SECONDS));
    }

    private static SecureRandom random() throws Exception {
        var random = SecureRandom.getInstance("SHA1PRNG");
        random.setSeed(new byte[] { 6, 6, 6 });
        return random;
    }

    private void execute(String... statements) throws SQLException {
        try (var statement = connection.createStatement()) {
            for (var sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private List<String> query(String sql) throws SQLException {
        return query(connection, sql);
    }

    /** @return the rows of the last query */
    private List<String> read(String... queries) throws SQLException {
        var rows = List.<String>of();
        try (var reader = new JdbcConnection(ReadOnlySession.open((SessionLocal) connection.getSession()), "", "jdbc:h2:mem:")) {
            for (var sql : queries) {
                rows = query(reader, sql);
            }
        }
        return rows;
    }

    private static List<String> query(JdbcConnection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            var values = new ArrayList<String>();
            while (rows.next()) {
                values.add(rows.getString(1));
            }
            return values;
        }
    }
}
