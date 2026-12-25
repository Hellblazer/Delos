/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.delphinius;

import com.hellblazer.delos.delphinius.Oracle.Namespace;
import com.hellblazer.delos.delphinius.Oracle.Object;
import com.hellblazer.delos.delphinius.Oracle.Subject;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.api.Trigger;
import org.h2.jdbc.JdbcConnection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mapping and removing are part of the caller's transaction, take no name in the application's schema, and apply whole or
 * not at all
 *
 * @author hal.hildebrand
 */
public class TransactionTest {

    private Connection   connection;
    private DirectOracle oracle;
    private Namespace    ns;

    @BeforeEach
    public void before() throws Exception {
        var url = String.format("jdbc:h2:mem:transaction-test-%s;DB_CLOSE_DELAY=3", UUID.randomUUID());
        var setup = new JdbcConnection(url, new Properties(), "", "", false);
        var database = new H2Database();
        database.setConnection(new liquibase.database.jvm.JdbcConnection(setup));
        try (var liquibase = new Liquibase("/delphinius/initialize.xml", new ClassLoaderResourceAccessor(), database)) {
            liquibase.update((String) null);
        }
        connection = new JdbcConnection(url, new Properties(), "", "", false);
        oracle = new DirectOracle(connection);
        ns = Oracle.namespace("tx");
    }

    @Test
    public void aMappingKeepsAnApplicationTableNamedCandidates() throws Exception {
        execute("create table candidates(id int primary key)");
        execute("insert into candidates values (1)");

        oracle.map(subject("alice"), subject("team")).get();
        oracle.map(subject("team"), subject("org")).get();

        assertEquals(1, count("candidates"));
    }

    @Test
    public void removingKeepsAnApplicationTableNamedRowz() throws Exception {
        execute("create table rowz(id int primary key)");
        execute("insert into rowz values (1)");
        oracle.map(subject("alice"), subject("team")).get();
        oracle.map(subject("team"), subject("org")).get();

        oracle.remove(subject("alice"), subject("team")).get();
        oracle.delete(subject("org")).get();

        assertEquals(0, count("delphinius.edge"));
        assertEquals(1, count("rowz"));
    }

    @Test
    public void aMappingRollsBackWithItsTransaction() throws Exception {
        var doc = object("doc");
        oracle.add(subject("boss").assertion(doc)).get();

        connection.setAutoCommit(false);
        grant("carl", "doc");
        map("alice", "boss");
        connection.rollback();
        connection.setAutoCommit(true);

        assertFalse(oracle.check(subject("alice").assertion(doc)), "the mapping was rolled back");
        assertFalse(oracle.check(subject("carl").assertion(doc)), "the grant before it was rolled back");
    }

    @Test
    public void aRemovalRollsBackWithItsTransaction() throws Exception {
        var doc = object("doc");
        oracle.add(subject("boss").assertion(doc)).get();
        oracle.map(subject("alice"), subject("boss")).get();

        connection.setAutoCommit(false);
        remove("alice", "boss");
        connection.rollback();
        connection.setAutoCommit(true);

        assertTrue(oracle.check(subject("alice").assertion(doc)));
    }

    @Test
    public void aMappingAppliesWholeOrNotAtAll() throws Exception {
        oracle.map(subject("alice"), subject("team")).get();
        // fails when the mapping inserts what it implies, after the direct mapping
        execute("create trigger delphinius.refuse_derived before insert on delphinius.edge for each row call \""
                + RefuseDerived.class.getName() + "\"");

        assertThrows(Exception.class, () -> oracle.map(subject("team"), subject("org")).get());

        assertEquals(1, count("delphinius.edge"));
    }

    @Test
    public void aRemovalAppliesWholeOrNotAtAll() throws Exception {
        oracle.map(subject("alice"), subject("team")).get();
        oracle.map(subject("team"), subject("org")).get();
        // fails when the removal marks what was derived, after removing the direct mapping
        execute("create trigger delphinius.refuse_mark before update on delphinius.edge for each row call \""
                + Refuse.class.getName() + "\"");

        assertThrows(Exception.class, () -> oracle.remove(subject("alice"), subject("team")).get());

        assertEquals(3, count("delphinius.edge"));
    }

    @Test
    public void aProcedureCallUnderAutocommitAppliesWholeOrNotAtAll() throws Exception {
        map("alice", "team");
        map("team", "org");
        assertEquals(3, count("delphinius.edge"));

        // each fails after the direct mapping has been written or removed
        execute("create trigger delphinius.refuse_derived before insert on delphinius.edge for each row call \""
                + RefuseDerived.class.getName() + "\"");
        assertThrows(SQLException.class, () -> map("org", "top"));
        assertEquals(3, count("delphinius.edge"));
        assertEquals(0, count("delphinius.subject where name = 'top'"), "nothing of the refused call stays");

        execute("create trigger delphinius.refuse_mark before update on delphinius.edge for each row call \""
                + Refuse.class.getName() + "\"");
        assertThrows(SQLException.class, () -> remove("alice", "team"));
        assertEquals(3, count("delphinius.edge"));
        assertTrue(connection.getAutoCommit());
    }

    @Test
    public void aFailedProcedureCallLeavesTheRestOfItsTransaction() throws Exception {
        execute("create trigger delphinius.refuse_derived before insert on delphinius.edge for each row call \""
                + RefuseDerived.class.getName() + "\"");
        connection.setAutoCommit(false);
        map("alice", "team");

        assertThrows(SQLException.class, () -> map("team", "org"));

        assertEquals(1, count("delphinius.edge"), "the earlier call stands, nothing of the refused one does");
        connection.rollback();
        assertEquals(0, count("delphinius.edge"), "the refused call committed nothing");
    }

    @Test
    public void aDirectCallUnderAutocommitAppliesWholeOrNotAtAll() throws Exception {
        map("alice", "team");
        execute("create trigger delphinius.refuse_derived before insert on delphinius.edge for each row call \""
                + RefuseDerived.class.getName() + "\"");

        assertThrows(Exception.class,
                     () -> AbstractOracle.mapSubject(connection, ns.name(), "team", "", "", ns.name(), "org", "", "",
                                                     1));

        assertEquals(1, count("delphinius.edge"));
        assertEquals(0, count("delphinius.subject where name = 'org'"));
    }

    private int count(String table) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("select count(*) from " + table)) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private void execute(String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private void grant(String subject, String object) throws SQLException {
        AbstractOracle.addAssertion(connection, ns.name(), subject, "", "", ns.name(), object, "", "", 1);
    }

    private void map(String parent, String child) throws SQLException {
        call("call delphinius.mapSubject(?, ?, ?, ?, ?, ?, ?, ?, ?)", parent, child);
    }

    private void remove(String parent, String child) throws SQLException {
        call("call delphinius.removeSubject(?, ?, ?, ?, ?, ?, ?, ?, ?)", parent, child);
    }

    private void call(String sql, String parent, String child) throws SQLException {
        try (var call = connection.prepareCall(sql)) {
            var i = 1;
            for (var argument : new String[] { ns.name(), parent, "", "", ns.name(), child, "", "" }) {
                call.setString(i++, argument);
            }
            call.setLong(i, 1);
            call.execute();
        }
    }

    private Object object(String name) {
        return ns.object(name, Oracle.Relation.NO_RELATION);
    }

    private Subject subject(String name) {
        return ns.subject(name);
    }

    public static class Refuse implements Trigger {
        @Override
        public void fire(Connection conn, java.lang.Object[] oldRow, java.lang.Object[] newRow) throws SQLException {
            throw new SQLException("refused");
        }
    }

    public static class RefuseDerived implements Trigger {
        @Override
        public void fire(Connection conn, java.lang.Object[] oldRow, java.lang.Object[] newRow) throws SQLException {
            // id, parent, child, transitive, mark, type
            if (Boolean.TRUE.equals(newRow[3])) {
                throw new SQLException("refused");
            }
        }
    }
}
