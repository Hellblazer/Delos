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
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * expand answers who holds an assertion, and what a subject holds; check decides access. They agree
 *
 * @author hal.hildebrand
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
public class ExpandTest {

    private final Oracle.Namespace users     = Oracle.namespace("User");
    private final Oracle.Namespace documents = Oracle.namespace("Document");
    private final Oracle.Relation  member    = users.relation("member");
    private final Oracle.Relation  view      = documents.relation("view");
    private final Oracle.Relation  owns      = documents.relation("own");

    private Oracle oracle;

    @BeforeEach
    public void before() throws Exception {
        final var url = "jdbc:h2:mem:expand-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=3";
        var connection = new JdbcConnection(url, new Properties(), "", "", false);
        var database = new H2Database();
        database.setConnection(new liquibase.database.jvm.JdbcConnection(connection));
        try (var liquibase = new Liquibase("/delphinius/initialize.xml", new ClassLoaderResourceAccessor(), database)) {
            liquibase.update((String) null);
        }
        oracle = new DirectOracle(new JdbcConnection(url, new Properties(), "", "", false));
    }

    @Test
    public void aSubjectAssertedDirectlyAndMappedNowhere() throws Exception {
        var alice = users.subject("alice", member);
        var doc = documents.object("doc", view);
        oracle.add(doc.assertion(alice)).get();

        assertExpansion(doc, alice);
        assertExpansion(alice, doc);
        assertEquals(List.of(alice), oracle.expand(member, doc));
        assertEquals(List.of(doc), oracle.expand(view, alice));
        assertEquals(List.of(), oracle.expand(owns, alice));
        assertEquals(List.of(), oracle.expand(users.relation("admin"), doc));
    }

    @Test
    public void aSubjectAssertedOnlyThroughAMapping() throws Exception {
        var alice = users.subject("alice", member);
        var editors = users.subject("editors", member);
        oracle.map(alice, editors).get();
        var doc = documents.object("doc", view);
        oracle.add(doc.assertion(editors)).get();

        assertExpansion(doc, alice, editors);
        assertExpansion(alice, doc);
        assertExpansion(editors, doc);
    }

    @Test
    public void membershipDoesNotFlowFromTheMemberToTheGroup() throws Exception {
        var alice = users.subject("alice", member);
        var editors = users.subject("editors", member);
        oracle.map(alice, editors).get();
        var doc = documents.object("doc", view);
        oracle.add(doc.assertion(alice)).get();

        assertFalse(oracle.check(doc.assertion(editors)));
        assertExpansion(doc, alice);

        oracle.add(doc.assertion(editors)).get();
        assertExpansion(doc, alice, editors);
    }

    @Test
    public void anObjectReachedThroughAnObjectMapping() throws Exception {
        var alice = users.subject("alice", member);
        var bob = users.subject("bob", member);
        var doc = documents.object("doc", view);
        var folder = documents.object("folder", view);
        oracle.map(doc, folder).get();
        oracle.add(folder.assertion(alice)).get();
        oracle.add(doc.assertion(bob)).get();

        assertTrue(oracle.check(doc.assertion(alice)));
        assertFalse(oracle.check(folder.assertion(bob)));
        assertExpansion(doc, alice, bob);
        assertExpansion(folder, alice);
        assertExpansion(alice, doc, folder);
        assertExpansion(bob, doc);
    }

    @Test
    public void aRevokedAssertionIsNotExpanded() throws Exception {
        var alice = users.subject("alice", member);
        var doc = documents.object("doc", view);
        oracle.add(doc.assertion(alice)).get();
        oracle.delete(doc.assertion(alice)).get();

        assertFalse(oracle.check(doc.assertion(alice)));
        assertExpansion(doc);
        assertExpansion(alice);
    }

    @Test
    public void aRevokedAssertionIsNotRead() throws Exception {
        var alice = users.subject("alice", member);
        var doc = documents.object("doc", view);
        oracle.add(doc.assertion(alice)).get();
        assertEquals(List.of(alice), oracle.read(doc));
        oracle.delete(doc.assertion(alice)).get();

        assertEquals(List.of(), oracle.read(doc));
        assertEquals(List.of(), oracle.read(member, doc));
        assertEquals(List.of(), oracle.read(alice));
        assertEquals(List.of(), oracle.read(view, alice));
    }

    @ParameterizedTest
    @ValueSource(longs = { 1, 2, 3, 4, 5, 6, 7, 8 })
    public void checkAndExpandAgree(long seed) throws Exception {
        var entropy = new Random(seed);
        var relations = List.of(view, owns);
        var subjects = new ArrayList<Oracle.Subject>();
        var objects = new ArrayList<Oracle.Object>();
        for (var i = 0; i < 9; i++) {
            subjects.add(users.subject("s" + i, i % 3 == 0 ? users.relation("admin") : member));
            objects.add(documents.object("o" + i, relations.get(i % 2)));
        }
        for (var s : subjects) {
            oracle.add(s).get();
        }
        for (var o : objects) {
            oracle.add(o).get();
        }
        // mappings only run from a lower index to a higher one, so there is no cycle
        for (var i = 0; i < 10; i++) {
            var from = entropy.nextInt(8);
            var to = from + 1 + entropy.nextInt(8 - from);
            var lower = subjects.get(from);
            var higher = subjects.get(to);
            tolerateImplied(() -> oracle.map(lower, higher));
            from = entropy.nextInt(8);
            to = from + 1 + entropy.nextInt(8 - from);
            var inner = objects.get(from);
            var outer = objects.get(to);
            tolerateImplied(() -> oracle.map(inner, outer));
        }
        var asserted = new ArrayList<Oracle.Assertion>();
        for (var i = 0; i < 14; i++) {
            var assertion = objects.get(entropy.nextInt(9)).assertion(subjects.get(entropy.nextInt(9)));
            oracle.add(assertion).get();
            asserted.add(assertion);
        }
        for (var i = 0; i < 4; i++) {
            oracle.delete(asserted.get(entropy.nextInt(asserted.size()))).get();
        }

        var granted = 0;
        for (var o : objects) {
            var holders = oracle.expand(o);
            assertEquals(holders.size(), new HashSet<>(holders).size(), "duplicates for " + o);
            for (var s : subjects) {
                var check = oracle.check(o.assertion(s));
                granted += check ? 1 : 0;
                assertEquals(check, holders.contains(s), "seed " + seed + " expand(" + o + ") and check of " + s);
                assertEquals(check, oracle.expand(s).contains(o),
                             "seed " + seed + " expand(" + s + ") and check of " + o);
                assertEquals(check && s.relation().equals(member), oracle.expand(member, o).contains(s),
                             "seed " + seed + " expand(member, " + o + ") of " + s);
                assertEquals(check && o.relation().equals(view), oracle.expand(view, s).contains(o),
                             "seed " + seed + " expand(view, " + s + ") of " + o);
            }
        }
        assertTrue(granted > 0, "seed " + seed + " granted nothing");
    }

    private void assertExpansion(Oracle.Object object, Oracle.Subject... expected) throws Exception {
        assertEquals(Set.of(expected), new HashSet<>(oracle.expand(object)), "expand(" + object + ")");
        for (var s : expected) {
            assertTrue(oracle.check(object.assertion(s)), "check " + s);
        }
    }

    private void assertExpansion(Oracle.Subject subject, Oracle.Object... expected) throws Exception {
        assertEquals(Set.of(expected), new HashSet<>(oracle.expand(subject)), "expand(" + subject + ")");
        for (var o : expected) {
            assertTrue(oracle.check(o.assertion(subject)), "check " + o);
        }
    }

    /** A mapping already implied by two others is refused */
    private void tolerateImplied(Supplier<CompletableFuture<?>> mapping) throws Exception {
        try {
            mapping.get().get();
        } catch (DataAccessException e) {
            assertTrue(e.getCause().getMessage().contains("Cycle inserting"), e.getCause().toString());
        }
    }
}
