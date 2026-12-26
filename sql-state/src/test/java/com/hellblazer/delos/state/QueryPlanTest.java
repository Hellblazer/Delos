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
import com.hellblazer.delos.state.proto.Txn;
import deterministic.org.h2.command.query.Query;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The order in which a query joins its tables is the order of the rows that a statement without ORDER BY writes, so it
 * has to be the same on a fast member and on a slow one
 *
 * @author hal.hildebrand
 */
public class QueryPlanTest {
    private static final DigestAlgorithm DIGEST = DigestAlgorithm.DEFAULT;

    @TempDir
    private File checkpoints;

    @ParameterizedTest
    @ValueSource(ints = { 6, 7, 8 })
    public void allMembersJoinInTheSameOrder(int tables) throws Exception {
        var members = 10;
        var found = new TreeMap<Integer, Integer>();
        for (int member = 0; member < members; member++) {
            found.merge(rowsOf(tables, "%s-%s".formatted(tables, member)).hashCode(), 1, Integer::sum);
        }
        assertEquals(1, found.size(), () -> "different rows, by count of members: " + found.values());
    }

    /** The members above are equally fast most of the time, and would not show a clock each time */
    @Test
    public void theSearchForAPlanReadsNoClock() throws Exception {
        try (var planner = Query.class.getResourceAsStream("Optimizer.class")) {
            var names = new String(planner.readAllBytes(), StandardCharsets.ISO_8859_1);
            assertTrue(names.contains("calculateBestPlan"), "not the class with the search");
            assertFalse(names.contains("nanoTime") || names.contains("currentTimeMillis"), "the search reads a clock");
        }
    }

    @Test
    public void aResultGoesToDiskAtTheSameSizeWhateverMemoryAMemberHas() throws Exception {
        var state = new SqlStateMachine(DIGEST.getOrigin(), "jdbc:h2:mem:plan-memory", new Properties(),
                                        new File(checkpoints, "memory"));
        try {
            assertEquals(40_000, state.getSession().getDatabase().getMaxMemoryRows());
        } finally {
            state.close();
        }
    }

    private String rowsOf(int tables, String name) throws Exception {
        var genesis = new ArrayList<String>();
        var from = new StringJoiner(", ");
        var where = new StringJoiner(" and ");
        var key = new StringJoiner(" || ',' || ");
        for (int t = 0; t < tables; t++) {
            from.add("system_range(1, 3) r" + t);
            key.add("r%s.x".formatted(t));
            for (int condition = 0; condition < t; condition++) { // the later ones are better first
                where.add("r%s.x > -%s".formatted(t, condition));
            }
        }
        genesis.add("create table o(n int generated always as identity, k varchar)");
        var state = new SqlStateMachine(DIGEST.getOrigin(), "jdbc:h2:mem:plan-" + name, new Properties(),
                                        new File(checkpoints, name));
        try {
            var executor = state.getExecutor();
            executor.genesis(DIGEST.getOrigin(), List.of(transaction(genesis.toArray(String[]::new))));
            var block = ULong.valueOf(1);
            var completion = new CompletableFuture<Object>();
            executor.beginBlock(block, DIGEST.digest("1"));
            executor.execute(0, DIGEST.getOrigin(),
                             transaction("insert into o(k) select %s from %s where %s".formatted(key, from, where)),
                             completion);
            executor.endBlock(block, DIGEST.digest("1"));
            completion.get();
            try (var reader = state.newConnection(); var statement = reader.createStatement();
                 var rows = statement.executeQuery("select k from o order by n")) {
                var all = new StringJoiner(";");
                while (rows.next()) {
                    all.add(rows.getString(1));
                }
                return all.toString();
            }
        } finally {
            state.close();
        }
    }

    private static Transaction transaction(String... sql) {
        return Transaction.newBuilder()
                          .setContent(Txn.newBuilder().setBatch(Mutator.batch(sql)).build().toByteString())
                          .build();
    }
}
