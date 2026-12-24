/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.delphinius;

import com.hellblazer.delos.delphinius.Oracle.Namespace;
import com.hellblazer.delos.delphinius.Oracle.Relation;
import com.hellblazer.delos.delphinius.Oracle.Subject;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbc.JdbcConnection;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mappings of subjects, relations and objects are separate graphs, though the ids of their nodes overlap, and none of
 * them has a cycle
 *
 * @author hal.hildebrand
 */
public class EdgeTest {

    private DirectOracle oracle;
    private Namespace    ns;
    private Relation     member;

    @BeforeEach
    public void before() throws Exception {
        var url = String.format("jdbc:h2:mem:edge-test-%s;DB_CLOSE_DELAY=3", UUID.randomUUID());
        var connection = new JdbcConnection(url, new Properties(), "", "", false);
        var database = new H2Database();
        database.setConnection(new liquibase.database.jvm.JdbcConnection(connection));
        try (var liquibase = new Liquibase("/delphinius/initialize.xml", new ClassLoaderResourceAccessor(), database)) {
            liquibase.update((String) null);
        }
        oracle = new DirectOracle(new JdbcConnection(url, new Properties(), "", "", false));
        ns = Oracle.namespace("edges");
        member = ns.relation("member");
    }

    @Test
    public void aMappingThatIsAlreadyImpliedIsAccepted() throws Exception {
        var a = subject("a");
        var b = subject("b");
        var c = subject("c");
        oracle.map(a, b).get();
        oracle.map(b, c).get();
        oracle.map(a, c).get();

        var doc = ns.object("doc", member);
        oracle.add(c.assertion(doc)).get();
        oracle.remove(b, c).get();
        assertTrue(oracle.check(a.assertion(doc)), "mapped to c directly");
        assertFalse(oracle.check(b.assertion(doc)));
    }

    @Test
    public void cyclesAreRefused() throws Exception {
        // more than 127, the ids that boxing makes identical
        for (int i = 0; i < 130; i++) {
            oracle.add(subject("filler-" + i)).get();
        }
        var a = subject("a");
        var b = subject("b");
        var c = subject("c");
        oracle.map(a, b).get();
        oracle.map(b, c).get();

        assertThrows(DataAccessException.class, () -> oracle.map(a, a).get());
        assertThrows(DataAccessException.class, () -> oracle.map(b, a).get());
        assertThrows(DataAccessException.class, () -> oracle.map(c, a).get(), "by way of b");
    }

    @Test
    public void mappingsOfObjectsDoNotHideThoseOfSubjects() throws Exception {
        // the same ids as the subjects
        oracle.map(ns.object("1", member), ns.object("2", member)).get();
        oracle.map(ns.object("2", member), ns.object("3", member)).get();

        oracle.map(subject("1"), subject("2")).get();
        oracle.map(subject("2"), subject("3")).get();

        var doc = ns.object("doc", member);
        oracle.add(subject("3").assertion(doc)).get();
        assertTrue(oracle.check(subject("1").assertion(doc)));
    }

    @Test
    public void removingAMappingOfObjectsLeavesThoseOfSubjects() throws Exception {
        for (int i = 1; i < 4; i++) {
            oracle.map(subject("" + i), subject("" + (i + 1))).get();
            oracle.map(ns.object("" + i, member), ns.object("" + (i + 1), member)).get();
        }
        var doc = ns.object("doc", member);
        oracle.add(subject("4").assertion(doc)).get();
        assertTrue(oracle.check(subject("1").assertion(doc)));

        oracle.remove(ns.object("2", member), ns.object("3", member)).get();
        assertTrue(oracle.check(subject("1").assertion(doc)));

        // and the subjects do not keep an object mapping that is gone
        var reader = subject("reader");
        oracle.add(reader.assertion(ns.object("4", member))).get();
        assertTrue(oracle.check(reader.assertion(ns.object("3", member))));
        assertFalse(oracle.check(reader.assertion(ns.object("1", member))));
    }

    @Test
    public void removingAMappingOfObjectsIsNotUndoneByThoseOfSubjects() throws Exception {
        for (int i = 1; i < 4; i++) {
            oracle.map(ns.object("" + i, member), ns.object("" + (i + 1), member)).get();
        }
        // the same ids as the objects
        for (int i = 1; i < 4; i++) {
            oracle.map(subject("" + i), subject("" + (i + 1))).get();
        }
        var reader = subject("reader");
        oracle.add(reader.assertion(ns.object("4", member))).get();
        assertTrue(oracle.check(reader.assertion(ns.object("1", member))));

        oracle.remove(ns.object("2", member), ns.object("3", member)).get();
        assertFalse(oracle.check(reader.assertion(ns.object("1", member))));
        assertTrue(oracle.check(reader.assertion(ns.object("3", member))));
    }

    private Subject subject(String name) {
        return ns.subject(name, member);
    }
}
