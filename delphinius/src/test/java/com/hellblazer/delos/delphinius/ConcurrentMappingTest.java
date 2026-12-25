/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.delphinius;

import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbc.JdbcConnection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Writes that change mappings on two connections at once: each works out what is derived from what it reads, so the
 * second has to wait for the first
 *
 * @author hal.hildebrand
 */
public class ConcurrentMappingTest {

    private String     url;
    private Connection first;
    private Connection second;

    @BeforeEach
    public void before() throws Exception {
        url = String.format("jdbc:h2:mem:concurrent-mapping-test-%s;DB_CLOSE_DELAY=3", UUID.randomUUID());
        var setup = open();
        var database = new H2Database();
        database.setConnection(new liquibase.database.jvm.JdbcConnection(setup));
        try (var liquibase = new Liquibase("/delphinius/initialize.xml", new ClassLoaderResourceAccessor(), database)) {
            liquibase.update((String) null);
        }
        first = open();
        second = open();
        try (var statement = second.createStatement()) {
            statement.execute("set lock_timeout 30000");
        }
    }

    @Test
    public void aMapWaitsForAnUncommittedRemove() throws Exception {
        map(first, "a", "b");

        first.setAutoCommit(false);
        remove(first, "a", "b");
        var other = start(() -> {
            map(second, "x", "a");
            map(second, "b", "y");
        });
        finish(other);

        // x is in a and b is in y, and nothing joins them
        assertEquals(List.of(2, 0), mappings());
    }

    @Test
    public void aRemoveWaitsForAnUncommittedMap() throws Exception {
        map(first, "a", "b");

        first.setAutoCommit(false);
        map(first, "x", "a");
        var other = start(() -> remove(second, "a", "b"));
        finish(other);

        assertEquals(List.of(1, 0), mappings());
    }

    @Test
    public void aDeletionWaitsForAnUncommittedMap() throws Exception {
        map(first, "a", "b");

        first.setAutoCommit(false);
        map(first, "x", "a");
        var other = start(() -> delete(second, "b"));
        finish(other);

        assertEquals(List.of(1, 0), mappings());
    }

    @Test
    public void aMapWaitsForAnUncommittedDeletion() throws Exception {
        map(first, "a", "b");

        first.setAutoCommit(false);
        delete(first, "b");
        var other = start(() -> map(second, "x", "a"));
        finish(other);

        assertEquals(List.of(1, 0), mappings());
    }

    @Test
    public void aDeletionByPlainSqlWaitsForAnUncommittedMap() throws Exception {
        map(first, "a", "b");

        first.setAutoCommit(false);
        map(first, "x", "a");
        var other = start(() -> {
            try (var statement = second.createStatement()) {
                statement.execute("delete from delphinius.subject where name = 'b'");
            }
        });
        finish(other);

        assertEquals(List.of(1, 0), mappings());
    }

    @Test
    public void aDeletionTakesItsPlaceBeforeItTouchesTheRow() throws Exception {
        map(first, "a", "b");

        first.setAutoCommit(false);
        map(first, "x", "a");
        var other = start(() -> delete(second, "b"));
        other.thread.join(500);
        assertTrue(other.thread.isAlive(), "waits");

        // the row the waiting deletion is about to delete is still free for the transaction it waits on
        delete(first, "b");
        first.commit();
        join(other);

        assertEquals(List.of(1, 0), mappings());
    }

    @Test
    public void aMapTakesItsPlaceBeforeItCreatesNames() throws Exception {
        first.setAutoCommit(false);
        map(first, "x", "y");
        var other = start(() -> map(second, "n", "h"));
        other.thread.join(500);
        assertTrue(other.thread.isAlive(), "waits");

        // the names of the waiting map are still free for the transaction it waits on
        map(first, "n", "g");
        first.commit();
        join(other);

        assertEquals(List.of(3, 0), mappings());
    }

    /**
     * Adds and writes of mappings at the same time, on the same names. An add takes no part in the order of the writes of
     * mappings: it may lose the race to create a name, as two adds may, but never to a deadlock or a lock that is not let
     * go
     */
    @Test
    public void addsAndWritesOfMappingsOfTheSameNamesNeverDeadlock() throws Exception {
        try (var statement = first.createStatement()) {
            statement.execute("set lock_timeout 30000");
        }
        var adds = start(() -> {
            for (var i = 0; i < 300; i++) {
                var name = "n" + i % 7;
                var time = (long) i;
                loseOnlyTheRaceForAName(() -> AbstractOracle.addAssertion(first, "c", name, "", "", "c", "doc", "", "",
                                                                          time));
                AbstractOracle.deleteAssertion(first, "c", name, "", "", "c", "doc", "", "", time);
            }
        });
        var maps = start(() -> {
            for (var i = 0; i < 300; i++) {
                var name = "n" + i % 7;
                var parent = "g" + i % 3;
                loseOnlyTheRaceForAName(() -> map(second, name, parent));
                if (i % 3 == 0) {
                    remove(second, name, parent);
                }
                if (i % 5 == 0) {
                    delete(second, name);
                }
            }
        });
        join(adds);
        join(maps);
    }

    /**
     * The one order that can deadlock: a transaction of the caller's that adds a name and only then maps. The database
     * sees it and fails one of the two, and the other goes through
     */
    @Test
    public void aCallersTransactionThatAddsBeforeItMapsCanDeadlockAndOneGivesWay() throws Exception {
        first.setAutoCommit(false);
        AbstractOracle.addSubject(first, "c", "x", "", "");
        var other = start(() -> map(second, "x", "y"));
        other.thread.join(500);
        assertTrue(other.thread.isAlive(), "waits for the uncommitted x");

        var failed = false;
        try {
            map(first, "a", "b");
            first.commit();
        } catch (Exception e) {
            failed = true;
            first.rollback();
        }
        other.thread.join(30_000);
        assertFalse(other.thread.isAlive(), "hung");

        var gaveWay = other.failure.get();
        assertTrue(failed ^ gaveWay != null, "one of the two gives way");
        assertEquals(List.of(1, 0), mappings());
    }

    private record Running(Thread thread, AtomicReference<Throwable> failure) {
    }

    private interface Work {
        void run() throws Exception;
    }

    // the database's code for a name that is already there
    private static void loseOnlyTheRaceForAName(Work work) throws Exception {
        try {
            work.run();
        } catch (Exception e) {
            Throwable cause = e;
            while (cause != null && !(cause instanceof SQLException s && s.getErrorCode() == 23505)) {
                cause = cause.getCause();
            }
            if (cause == null) {
                throw e;
            }
        }
    }

    private static void call(Connection connection, String procedure, Object... arguments) throws SQLException {
        var places = String.join(", ", java.util.Collections.nCopies(arguments.length, "?"));
        try (var call = connection.prepareCall("call delphinius." + procedure + "(" + places + ")")) {
            for (var i = 0; i < arguments.length; i++) {
                call.setObject(i + 1, arguments[i]);
            }
            call.execute();
        }
    }

    private static void delete(Connection connection, String name) throws SQLException {
        call(connection, "deleteSubject", "c", name, "", "", 1L);
    }

    // The first transaction is still open: the other has to wait for it
    private void finish(Running other) throws Exception {
        other.thread.join(500);
        var waiting = other.thread.isAlive();
        first.commit();
        join(other);
        assertTrue(waiting, "went ahead of the uncommitted write");
    }

    private static void join(Running running) throws InterruptedException {
        running.thread.join(60_000);
        assertFalse(running.thread.isAlive(), "hung");
        if (running.failure.get() != null) {
            fail(running.failure.get());
        }
    }

    private static void map(Connection connection, String parent, String child) throws SQLException {
        call(connection, "mapSubject", "c", parent, "", "", "c", child, "", "", 1L);
    }

    // the direct mappings, and the derived pairs
    private List<Integer> mappings() throws SQLException {
        try (var connection = open(); var statement = connection.createStatement();
             var rows = statement.executeQuery("select count(*) filter (where not transitive), "
             + "count(*) filter (where transitive) from delphinius.edge")) {
            rows.next();
            return List.of(rows.getInt(1), rows.getInt(2));
        }
    }

    private JdbcConnection open() throws SQLException {
        return new JdbcConnection(url, new Properties(), "", "", false);
    }

    private static void remove(Connection connection, String parent, String child) throws SQLException {
        call(connection, "removeSubject", "c", parent, "", "", "c", child, "", "", 1L);
    }

    private static Running start(Work work) {
        var failure = new AtomicReference<Throwable>();
        var thread = new Thread(() -> {
            try {
                work.run();
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        thread.setDaemon(true);
        thread.start();
        return new Running(thread, failure);
    }
}
