/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.state.SqlStateMachine.CallResult;
import com.hellblazer.delos.state.proto.EXECUTION;
import com.hellblazer.delos.state.proto.Txn;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.JDBCType;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the caller of a keyed Mutator method gets for a write that was already applied
 *
 * @author hal.hildebrand
 */
public class MutatorIdempotencyTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    private Emulator emulator;
    private Mutator  mutator;

    @BeforeEach
    public void before() throws Exception {
        emulator = new Emulator();
        emulator.start(Mutator.senderRules(true),
                       Txn.newBuilder().setIdempotency(Mutator.idempotencyConfig(0)).build());
        mutator = emulator.getMutator();
        emulator.newBlock();
        mutator.execute(mutator.batch("create schema s", "create table s.log(v varchar(20))",
                                      "create alias s.negate for '" + IdempotencyTest.class.getName() + ".negate'"),
                        TIMEOUT).get(10, TimeUnit.SECONDS);
    }

    @Test
    public void aRepeatedCallReturnsTheFirstResult() throws Exception {
        var key = IdempotencyKey.random();
        var first = mutator.execute(mutator.call("{ ? = call s.negate(?) }", List.of(JDBCType.INTEGER), -7), TIMEOUT, key)
                           .get(10, TimeUnit.SECONDS);
        var second = mutator.execute(mutator.call("{ ? = call s.negate(?) }", List.of(JDBCType.INTEGER), -7), TIMEOUT, key)
                            .get(10, TimeUnit.SECONDS);
        assertEquals(7, (int) first.get(0));
        assertEquals(7, (int) second.<Integer>get(0));
    }

    @Test
    public void aRepeatedBatchedSubmissionReturnsTheFirstResults() throws Exception {
        var key = IdempotencyKey.random();
        var builder = mutator.batch();
        builder.execute(mutator.batchOf("insert into s.log values (?)", List.of(List.of("a"))));
        var applied = builder.submit(TIMEOUT, key).get(10, TimeUnit.SECONDS);
        var repeated = builder.submit(TIMEOUT, key).get(10, TimeUnit.SECONDS);

        assertArrayEquals((int[]) applied.get(0), (int[]) repeated.get(0));
        assertEquals(1, logged());
    }

    @Test
    public void aRepeatWithoutAKeptResultFailsWithTheTypedOutcome() throws Exception {
        var key = IdempotencyKey.random();
        var query = mutator.statement(EXECUTION.QUERY, "select * from s.log");
        mutator.execute(query, TIMEOUT, key).get(10, TimeUnit.SECONDS);

        var repeated = mutator.execute(query, 3, TIMEOUT, key);

        var failure = assertThrows(ExecutionException.class, () -> repeated.get(10, TimeUnit.SECONDS));
        assertInstanceOf(AlreadyAppliedException.class, failure.getCause());
    }

    @Test
    public void aRepeatedStatementThatAnswersNoRowsCompletesNormally() throws Exception {
        var key = IdempotencyKey.random();
        var insert = mutator.statement(EXECUTION.UPDATE, "insert into s.log values ('a')");
        var first = mutator.execute(insert, TIMEOUT, key).get(10, TimeUnit.SECONDS);
        var second = mutator.execute(insert, TIMEOUT, key).get(10, TimeUnit.SECONDS);

        assertEquals(List.of(), first);
        assertEquals(List.of(), second);
        assertEquals(1, logged());
    }

    @Test
    public void aDifferentWriteUnderTheKeyFails() throws Exception {
        var key = IdempotencyKey.random();
        mutator.execute(mutator.call("{ ? = call s.negate(?) }", List.of(JDBCType.INTEGER), -7), TIMEOUT, key)
               .get(10, TimeUnit.SECONDS);

        var other = mutator.execute(mutator.call("{ ? = call s.negate(?) }", List.of(JDBCType.INTEGER), -9), 3, TIMEOUT,
                                    key);

        var failure = assertThrows(ExecutionException.class, () -> other.get(10, TimeUnit.SECONDS));
        assertInstanceOf(IdempotencyKeyConflictException.class, failure.getCause());
    }

    private int logged() throws SQLException {
        try (var connection = emulator.newConnector();
             var statement = connection.createStatement();
             var results = statement.executeQuery("select count(*) from s.log")) {
            assertTrue(results.next());
            return results.getInt(1);
        }
    }
}
