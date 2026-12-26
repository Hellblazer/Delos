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
import com.hellblazer.delos.delphinius.Oracle.Relation;
import com.hellblazer.delos.delphinius.Oracle.Subject;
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

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deleting a subject, object, relation or namespace ends whatever was derived through what it deletes, however the row
 * came to be deleted
 *
 * @author hal.hildebrand
 */
public class DeleteNodeTest {

    private Connection   connection;
    private DirectOracle oracle;
    private Namespace    ns;
    private Relation     member;

    @BeforeEach
    public void before() throws Exception {
        var url = String.format("jdbc:h2:mem:delete-node-test-%s;DB_CLOSE_DELAY=3", UUID.randomUUID());
        var setup = new JdbcConnection(url, new Properties(), "", "", false);
        var database = new H2Database();
        database.setConnection(new liquibase.database.jvm.JdbcConnection(setup));
        try (var liquibase = new Liquibase("/delphinius/initialize.xml", new ClassLoaderResourceAccessor(), database)) {
            liquibase.update((String) null);
        }
        connection = new JdbcConnection(url, new Properties(), "", "", false);
        oracle = new DirectOracle(connection);
        ns = Oracle.namespace("delete");
        member = ns.relation("member");
    }

    @Test
    public void aDeletedGroupGivesNoAccess() throws Exception {
        var vault = object("vault");
        chain();

        oracle.delete(subject("team")).get();

        assertFalse(oracle.check(subject("alice").assertion(vault)));
        assertTrue(oracle.check(subject("org").assertion(vault)));
        assertEquals(List.of(), oracle.expand(subject("alice")));
        assertEquals(List.of(subject("org")), oracle.expand(vault));
        assertEquals(0, edges());
        // nothing is left to make this a cycle
        oracle.map(subject("org"), subject("alice")).get();
    }

    @Test
    public void aDeletedFolderGivesNoAccess() throws Exception {
        var reader = subject("reader");
        oracle.map(object("doc"), object("folder")).get();
        oracle.map(object("folder"), object("root")).get();
        oracle.add(reader.assertion(object("root"))).get();
        assertTrue(oracle.check(reader.assertion(object("doc"))));

        oracle.delete(object("folder")).get();

        assertFalse(oracle.check(reader.assertion(object("doc"))));
        assertTrue(oracle.check(reader.assertion(object("root"))));
        assertEquals(0, edges());
    }

    @Test
    public void aDeletedRelationMappingGoesWithWhatItImplied() throws Exception {
        oracle.map(ns.relation("a"), ns.relation("b")).get();
        oracle.map(ns.relation("b"), ns.relation("c")).get();

        oracle.delete(ns.relation("b")).get();

        assertEquals(0, edges());
        oracle.map(ns.relation("c"), ns.relation("a")).get();
    }

    @Test
    public void deletingARelationEndsAccessThroughItsSubjects() throws Exception {
        var vault = object("vault");
        var alice = ns.subject("alice");
        var org = ns.subject("org");
        oracle.map(alice, subject("team")).get();
        oracle.map(subject("team"), org).get();
        oracle.add(org.assertion(vault)).get();
        assertTrue(oracle.check(alice.assertion(vault)));

        oracle.delete(member).get();

        // the vault went with the relation; another object for the same holder shows what the holder's members keep
        oracle.add(org.assertion(ns.object("other", Relation.NO_RELATION))).get();
        assertFalse(oracle.check(alice.assertion(ns.object("other", Relation.NO_RELATION))));
        assertEquals(0, edges());
    }

    @Test
    public void deletingANamespaceEndsAccessThroughWhatWasInIt() throws Exception {
        var other = Oracle.namespace("other");
        var vault = object("vault");
        var team = other.subject("team", member);
        oracle.map(subject("alice"), team).get();
        oracle.map(subject("bob"), subject("alice")).get();
        oracle.map(team, subject("org")).get();
        oracle.add(subject("org").assertion(vault)).get();
        assertTrue(oracle.check(subject("bob").assertion(vault)));

        oracle.delete(other).get();

        assertFalse(oracle.check(subject("alice").assertion(vault)));
        assertFalse(oracle.check(subject("bob").assertion(vault)));
        assertEquals(1, edges(), "bob is still mapped to alice");
    }

    @Test
    public void whatAnotherPathGivesStays() throws Exception {
        var vault = object("vault");
        chain();
        oracle.map(subject("alice"), subject("club")).get();
        oracle.map(subject("club"), subject("org")).get();
        oracle.map(subject("carol"), subject("alice")).get();

        oracle.delete(subject("team")).get();

        assertTrue(oracle.check(subject("alice").assertion(vault)));
        assertTrue(oracle.check(subject("carol").assertion(vault)));
        oracle.delete(subject("club")).get();
        assertFalse(oracle.check(subject("alice").assertion(vault)));
        assertFalse(oracle.check(subject("carol").assertion(vault)));
        assertEquals(1, edges(), "carol is still mapped to alice");
    }

    @Test
    public void theRowNeedNotBeDeletedByTheOracle() throws Exception {
        chain();

        try (var statement = connection.createStatement()) {
            statement.execute("delete from delphinius.subject where name = 'team'");
        }

        assertFalse(oracle.check(subject("alice").assertion(object("vault"))));
        assertEquals(0, edges());
    }

    @Test
    public void aDeletionThatIsRolledBackKeepsTheMappings() throws Exception {
        chain();

        connection.setAutoCommit(false);
        try (var call = connection.prepareCall("call delphinius.deleteSubject(?, ?, ?, ?, ?)")) {
            call.setString(1, ns.name());
            call.setString(2, "team");
            call.setString(3, ns.name());
            call.setString(4, member.name());
            call.setLong(5, 1);
            call.execute();
        }
        connection.rollback();
        connection.setAutoCommit(true);

        assertTrue(oracle.check(subject("alice").assertion(object("vault"))));
        assertEquals(3, edges());
    }

    // alice is in team, team is in org, and org may read the vault
    private void chain() throws Exception {
        oracle.map(subject("alice"), subject("team")).get();
        oracle.map(subject("team"), subject("org")).get();
        oracle.add(subject("org").assertion(object("vault"))).get();
        assertTrue(oracle.check(subject("alice").assertion(object("vault"))));
    }

    private int edges() throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("select count(*) from delphinius.edge")) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private Object object(String name) {
        return ns.object(name, member);
    }

    private Subject subject(String name) {
        return ns.subject(name, member);
    }
}
