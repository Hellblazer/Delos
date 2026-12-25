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

import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What another path still gives stays when a mapping is removed, however long that path is and wherever it leaves what
 * was above the removed mapping
 *
 * @author hal.hildebrand
 */
public class RederiveTest {

    private DirectOracle oracle;
    private Namespace    ns;
    private Relation     member;
    private Object       vault;

    @BeforeEach
    public void before() throws Exception {
        var url = String.format("jdbc:h2:mem:rederive-test-%s;DB_CLOSE_DELAY=3", UUID.randomUUID());
        var setup = new JdbcConnection(url, new Properties(), "", "", false);
        var database = new H2Database();
        database.setConnection(new liquibase.database.jvm.JdbcConnection(setup));
        try (var liquibase = new Liquibase("/delphinius/initialize.xml", new ClassLoaderResourceAccessor(), database)) {
            liquibase.update((String) null);
        }
        oracle = new DirectOracle(new JdbcConnection(url, new Properties(), "", "", false));
        ns = Oracle.namespace("rederive");
        member = ns.relation("member");
        vault = ns.object("vault", member);
    }

    @Test
    public void aPathOfTwoMappingsStays() throws Exception {
        map("p", "a");
        map("a", "b");
        map("b", "c");
        map("p", "y");
        map("y", "c");
        grant("c");

        oracle.remove(subject("a"), subject("b")).get();

        assertTrue(allowed("p"), "p is in y and y in c");
        oracle.remove(subject("y"), subject("c")).get();
        assertFalse(allowed("p"));
    }

    @Test
    public void aPathThatLeavesInItsMiddleStays() throws Exception {
        // p is in x, x is in a, a is in b, b is in y, y is in c; x is also in z, and z in y. Once a is out of b, p reaches
        // c only by way of x, z and y: neither end of that path alone gives it
        map("p", "x");
        map("x", "a");
        map("a", "b");
        map("b", "y");
        map("y", "c");
        map("x", "z");
        map("z", "y");
        grant("c");

        oracle.remove(subject("a"), subject("b")).get();

        assertTrue(allowed("p"), "p is in x, x in z, z in y and y in c");
        assertTrue(allowed("x"));
        assertFalse(allowed("a"));
        oracle.remove(subject("x"), subject("z")).get();
        assertFalse(allowed("p"));
        assertFalse(allowed("x"));
    }

    @Test
    public void aPathPastADeletedSubjectStays() throws Exception {
        map("p", "x");
        map("x", "a");
        map("a", "y");
        map("y", "c");
        map("x", "z");
        map("z", "y");
        grant("c");

        oracle.delete(subject("a")).get();

        assertTrue(allowed("p"));
        oracle.delete(subject("z")).get();
        assertFalse(allowed("p"));
    }

    @Test
    public void aMappingThatWasAlsoImpliedLeavesNothingWhenRemoved() throws Exception {
        map("p", "c");
        map("p", "a");
        map("a", "b");
        map("b", "c");
        grant("c");

        oracle.remove(subject("a"), subject("b")).get();
        assertTrue(allowed("p"), "p is in c itself");
        oracle.remove(subject("p"), subject("c")).get();

        assertFalse(allowed("p"), "what the longer path implied went with it");
    }

    private boolean allowed(String name) throws Exception {
        return oracle.check(subject(name).assertion(vault));
    }

    private void grant(String name) throws Exception {
        oracle.add(subject(name).assertion(vault)).get();
    }

    private void map(String member, String group) throws Exception {
        oracle.map(subject(member), subject(group)).get();
    }

    private Subject subject(String name) {
        return ns.subject(name, member);
    }
}
