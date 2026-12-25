/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.delphinius;

import com.hellblazer.delos.delphinius.Oracle.Assertion;
import com.hellblazer.delos.delphinius.Oracle.Namespace;
import com.hellblazer.delos.delphinius.Oracle.Object;
import com.hellblazer.delos.delphinius.Oracle.Relation;
import com.hellblazer.delos.delphinius.Oracle.Subject;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbc.JdbcConnection;
import org.jooq.exception.DataAccessException;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Random mappings, grants, revocations and deletions, compared with a model that keeps only the direct mappings and the
 * grants, and walks them. The model also keeps what was allowed at each time, which the oracle does not: a check for a
 * past time has to give that or refuse
 *
 * @author hal.hildebrand
 */
public class ModelTest {

    private static final int SEEDS = 12;
    private static final int STEPS = 80;

    // How the past checks were answered, so that a run cannot pass by refusing them all, or by never being asked one
    private int refused;
    private int past;

    @Test
    public void theOracleAgreesWithTheModel() throws Exception {
        for (int seed = 1; seed <= SEEDS; seed++) {
            run(seed);
        }
        assertTrue(refused > 1_000, "refused: " + refused);
        assertTrue(past > 1_000, "answered from the past through a mapping: " + past);
    }

    private void run(int seed) throws Exception {
        var url = String.format("jdbc:h2:mem:model-test-%s;DB_CLOSE_DELAY=3", UUID.randomUUID());
        var setup = new JdbcConnection(url, new Properties(), "", "", false);
        var database = new H2Database();
        database.setConnection(new liquibase.database.jvm.JdbcConnection(setup));
        try (var liquibase = new Liquibase("/delphinius/initialize.xml", new ClassLoaderResourceAccessor(), database)) {
            liquibase.update((String) null);
        }
        var connection = new JdbcConnection(url, new Properties(), "", "", false);
        var now = new AtomicLong(100);
        var oracle = new DirectOracle(connection, () -> ULong.valueOf(now.get()));
        var model = new Model();
        var r = new Random(seed);
        var log = new ArrayList<String>();

        var namespaces = List.of(Oracle.namespace("n"), Oracle.namespace("m"));
        var relations = List.of(Relation.NO_RELATION, namespaces.get(0).relation("a"), namespaces.get(1).relation("b"));
        var subjects = new ArrayList<Subject>();
        var objects = new ArrayList<Object>();
        for (var name : List.of("c", "d", "e", "f", "g")) {
            subjects.add(new Subject(pick(r, namespaces), name, pick(r, relations)));
            objects.add(new Object(pick(r, namespaces), name, pick(r, relations)));
        }

        for (int step = 0; step < STEPS; step++) {
            // grants and revocations may share a time
            now.addAndGet(r.nextInt(2));
            var s = pick(r, subjects);
            var o = pick(r, objects);
            var kind = r.nextInt(100);
            if (kind < 22) {
                var parent = pick(r, subjects);
                log.add("map " + s + " -> " + parent);
                model.map(s, parent, now.get(), () -> oracle.map(s, parent));
            } else if (kind < 38) {
                var parent = pick(r, objects);
                log.add("map " + o + " -> " + parent);
                model.map(o, parent, now.get(), () -> oracle.map(o, parent));
            } else if (kind < 44) {
                var a = pick(r, relations);
                var b = pick(r, relations);
                log.add("map " + a + " -> " + b);
                model.map(a, b, now.get(), () -> oracle.map(a, b));
            } else if (kind < 62) {
                var assertion = s.assertion(o);
                log.add("add " + assertion);
                var added = oracle.add(assertion).get().added();
                assertEquals(model.grant(assertion, now.get()), added, () -> "added, after " + log);
            } else if (kind < 72) {
                var assertion = model.grants.isEmpty() || r.nextBoolean() ? s.assertion(o)
                                                                          : pick(r, model.open(s.assertion(o)));
                log.add("delete " + assertion);
                oracle.delete(assertion).get();
                model.revoke(assertion, now.get());
            } else if (kind < 84) {
                if (model.edges.isEmpty()) {
                    continue;
                }
                var edge = pick(r, List.copyOf(model.edges));
                log.add("remove " + edge);
                if (edge.from instanceof Subject from) {
                    oracle.remove(from, (Subject) edge.to).get();
                } else if (edge.from instanceof Object from) {
                    oracle.remove(from, (Object) edge.to).get();
                } else {
                    oracle.remove((Relation) edge.from, (Relation) edge.to).get();
                }
                model.edges.remove(edge);
                model.overwrite(now.get());
            } else if (kind < 90) {
                log.add("delete " + s);
                oracle.delete(s).get();
                model.drop(s::equals, now.get());
            } else if (kind < 95) {
                log.add("delete " + o);
                oracle.delete(o).get();
                model.drop(o::equals, now.get());
            } else if (kind < 98) {
                var relation = relations.get(1 + r.nextInt(2));
                log.add("delete " + relation);
                oracle.delete(relation).get();
                model.drop(n -> n.equals(relation) || n instanceof Subject x && x.relation().equals(relation)
                || n instanceof Object y && y.relation().equals(relation), now.get());
            } else {
                var namespace = pick(r, namespaces);
                log.add("delete namespace " + namespace.name());
                oracle.delete(namespace).get();
                model.drop(n -> in(n, namespace), now.get());
            }
            model.remember(now.get(), subjects, objects);
            compare(oracle, connection, model, subjects, relations, objects, now.get(), r, log);
        }
        oracle.close();
        connection.close();
        setup.close();
    }

    private static boolean in(java.lang.Object node, Namespace namespace) {
        if (node instanceof Subject s) {
            return s.namespace().equals(namespace) || s.relation().namespace().equals(namespace);
        }
        if (node instanceof Object o) {
            return o.namespace().equals(namespace) || o.relation().namespace().equals(namespace);
        }
        return ((Relation) node).namespace().equals(namespace);
    }

    private static <T> T pick(Random r, List<T> list) {
        return list.get(r.nextInt(list.size()));
    }

    private void compare(DirectOracle oracle, Connection connection, Model model, List<Subject> subjects,
                         List<Relation> relations, List<Object> objects, long now, Random r, List<String> log)
    throws Exception {
        past(oracle, model, subjects, objects, 100 + r.nextInt((int) (now - 99)), log);
        // the last time that is refused, and the first that is answered
        past(oracle, model, subjects, objects, Math.max(100, model.overwritten - 1), log);
        past(oracle, model, subjects, objects, Math.max(100, model.overwritten), log);
        for (var s : subjects) {
            var allowed = new HashSet<Object>();
            for (var o : objects) {
                var assertion = s.assertion(o);
                var expected = model.check(s, o);
                assertEquals(expected, oracle.check(assertion), () -> assertion + " after " + log);
                if (expected && model.objects.contains(o)) {
                    allowed.add(o);
                }
            }
            if (model.subjects.contains(s)) {
                var expanded = oracle.expand(s);
                assertEquals(allowed.size(), expanded.size(), () -> "expand " + s + " after " + log);
                assertEquals(allowed, new HashSet<>(expanded), () -> "expand " + s + " after " + log);
            }
        }
        for (var o : objects) {
            if (!model.objects.contains(o)) {
                continue;
            }
            var holders = new HashSet<Subject>();
            for (var s : subjects) {
                if (model.subjects.contains(s) && model.check(s, o)) {
                    holders.add(s);
                }
            }
            var expanded = oracle.expand(o);
            assertEquals(holders.size(), expanded.size(), () -> "expand " + o + " after " + log);
            assertEquals(holders, new HashSet<>(expanded), () -> "expand " + o + " after " + log);
        }
        closed(connection, model.edges.size(), log);
    }

    /**
     * A check for a past time gives what was allowed then, or is refused: it is refused exactly when there is no grant
     * of its own to answer it, and something was overwritten since
     */
    private void past(DirectOracle oracle, Model model, List<Subject> subjects, List<Object> objects, long then,
                      List<String> log) throws Exception {
        var assertions = new ArrayList<Assertion>();
        var answers = new ArrayList<Boolean>();
        var whole = true;
        for (var s : subjects) {
            for (var o : objects) {
                var assertion = s.assertion(o);
                Supplier<String> where = () -> assertion + " at " + then + " after " + log;
                var granted = model.granted(assertion, then);
                if (!granted && model.overwritten > then) {
                    assertThrows(PastCheckRefusedException.class,
                                 () -> oracle.check(assertion, ULong.valueOf(then)), where);
                    refused++;
                    whole = false;
                } else {
                    var expected = model.allowed(assertion, then);
                    assertEquals(expected, oracle.check(assertion, ULong.valueOf(then)), where);
                    if (expected && !granted) {
                        past++;
                    }
                    answers.add(expected);
                }
                assertions.add(assertion);
            }
        }
        if (whole) {
            assertEquals(answers, oracle.batchCheck(assertions, ULong.valueOf(then)),
                         () -> "batch at " + then + " after " + log);
        } else {
            assertThrows(PastCheckRefusedException.class, () -> oracle.batchCheck(assertions, ULong.valueOf(then)),
                         () -> "batch at " + then + " after " + log);
        }
    }

    /**
     * EDGE holds the direct mappings and exactly what they imply, between nodes that exist
     */
    private void closed(Connection connection, int mappings, List<String> log) throws SQLException {
        record Pair(String type, long parent, long child) {
        }
        var direct = new ArrayList<Pair>();
        var all = new HashSet<Pair>();
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("select type, parent, child, transitive, mark from delphinius.edge")) {
            while (rows.next()) {
                var pair = new Pair(rows.getString(1), rows.getLong(2), rows.getLong(3));
                all.add(pair);
                if (!rows.getBoolean(4)) {
                    direct.add(pair);
                }
                assertFalse(rows.getBoolean(5), () -> "marked, after " + log);
            }
        }
        var implied = new HashSet<>(direct);
        for (var grew = true; grew; ) {
            grew = false;
            for (var a : List.copyOf(implied)) {
                for (var b : direct) {
                    if (a.type.equals(b.type) && a.child == b.parent) {
                        grew |= implied.add(new Pair(a.type, a.parent, b.child));
                    }
                }
            }
        }
        assertEquals(mappings, direct.size(), () -> "direct mappings, after " + log);
        assertEquals(implied, all, () -> "closure, after " + log);
        for (var table : Map.of("s", "subject", "r", "relation", "o", "object").entrySet()) {
            var sql = String.format(
            "select count(*) from delphinius.edge e where e.type = '%s' and (not exists (select 1 from delphinius.%s n where n.id = e.parent) or not exists (select 1 from delphinius.%s n where n.id = e.child))",
            table.getKey(), table.getValue(), table.getValue());
            try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
                rows.next();
                assertEquals(0, rows.getInt(1), () -> "edges of deleted " + table.getValue() + "s, after " + log);
            }
        }
    }

    private record Edge(java.lang.Object from, java.lang.Object to) {
    }

    private static class Grant {
        private final long from;
        private       Long until;

        private Grant(long from) {
            this.from = from;
        }
    }

    private static class Model {
        private final Set<Edge>                    edges    = new LinkedHashSet<>();
        private final Map<Assertion, List<Grant>>  grants   = new LinkedHashMap<>();
        private final Set<Subject>                 subjects = new HashSet<>();
        private final Set<Object>                  objects  = new HashSet<>();
        // what was allowed, from each time on
        private final TreeMap<Long, Set<Assertion>> history = new TreeMap<>();
        // the last time at which a mapping was made or removed, or a grant was deleted with its subject or object
        private       long                          overwritten;

        private boolean allowed(Assertion assertion, long time) {
            var at = history.floorEntry(time);
            return at != null && at.getValue().contains(assertion);
        }

        private void overwrite(long time) {
            overwritten = Math.max(overwritten, time);
        }

        private void remember(long time, List<Subject> subjects, List<Object> objects) {
            var allowed = new HashSet<Assertion>();
            for (var s : subjects) {
                for (var o : objects) {
                    if (check(s, o)) {
                        allowed.add(s.assertion(o));
                    }
                }
            }
            history.put(time, allowed);
        }

        private boolean check(Subject s, Object o) {
            for (var subject : reach(s)) {
                for (var object : reach(o)) {
                    if (isOpen(new Assertion((Subject) subject, (Object) object))) {
                        return true;
                    }
                }
            }
            return false;
        }

        private void drop(Predicate<java.lang.Object> gone, long time) {
            var mappings = edges.removeIf(e -> gone.test(e.from) || gone.test(e.to));
            var granted = grants.keySet().removeIf(a -> gone.test(a.subject()) || gone.test(a.object()));
            if (mappings || granted) {
                overwrite(time);
            }
            subjects.removeIf(gone::test);
            objects.removeIf(gone::test);
        }

        private boolean grant(Assertion assertion, long time) {
            add(assertion.subject());
            add(assertion.object());
            if (isOpen(assertion)) {
                return false;
            }
            grants.computeIfAbsent(assertion, a -> new ArrayList<>()).add(new Grant(time));
            return true;
        }

        private boolean granted(Assertion assertion, long time) {
            return grants.getOrDefault(assertion, List.of())
                         .stream()
                         .anyMatch(g -> g.from <= time && (g.until == null || g.until > time));
        }

        private boolean isOpen(Assertion assertion) {
            return grants.getOrDefault(assertion, List.of()).stream().anyMatch(g -> g.until == null);
        }

        private void map(java.lang.Object from, java.lang.Object to, long time, Runnable mapping) {
            // a cycle is refused, and nothing of the refused mapping stays
            if (!edges.contains(new Edge(from, to)) && reach(to).contains(from)) {
                assertThrows(DataAccessException.class, mapping::run);
                return;
            }
            mapping.run();
            if (edges.add(new Edge(from, to))) {
                overwrite(time);
            }
            add(from);
            add(to);
        }

        private void add(java.lang.Object node) {
            if (node instanceof Subject s) {
                subjects.add(s);
            } else if (node instanceof Object o) {
                objects.add(o);
            }
        }

        // the assertions that are open, or the fallback alone when none is
        private List<Assertion> open(Assertion fallback) {
            var open = grants.keySet().stream().filter(this::isOpen).toList();
            return open.isEmpty() ? List.of(fallback) : open;
        }

        private Set<java.lang.Object> reach(java.lang.Object node) {
            var reached = new LinkedHashSet<java.lang.Object>();
            var queue = new ArrayDeque<java.lang.Object>();
            reached.add(node);
            queue.add(node);
            while (!queue.isEmpty()) {
                var next = queue.poll();
                for (var e : edges) {
                    if (e.from.equals(next) && reached.add(e.to)) {
                        queue.add(e.to);
                    }
                }
            }
            return reached;
        }

        private void revoke(Assertion assertion, long time) {
            for (var grant : grants.getOrDefault(assertion, List.of())) {
                if (grant.until == null) {
                    grant.until = time;
                }
            }
        }
    }
}
