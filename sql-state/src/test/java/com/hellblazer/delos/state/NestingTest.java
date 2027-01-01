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
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.File;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A statement that is nested too deeply is refused at the same place by all members, long before the stack of a thread
 * ends, which is not at the same place
 *
 * @author hal.hildebrand
 */
public class NestingTest {
    private static final DigestAlgorithm DIGEST = DigestAlgorithm.DEFAULT;
    /** Half of the stack that a thread has by default on most systems */
    private static final int             STACK  = 512 * 1024;

    private SqlStateMachine state;
    private int             height = 1;

    @TempDir
    private File checkpoints;

    /** Ways to nest, each with the most levels that are allowed */
    enum Nested {
        PARENTHESES(90) {
            @Override
            String query(int levels) {
                return "select " + "(1 + ".repeat(levels) + "1" + ")".repeat(levels);
            }
        }, FUNCTIONS(90) {
            @Override
            String query(int levels) {
                return "select " + "abs(".repeat(levels) + "1" + ")".repeat(levels);
            }
        }, NOT(99) {
            @Override
            String query(int levels) {
                return "select " + "not ".repeat(levels) + "true";
            }
        }, MINUS(99) {
            @Override
            String query(int levels) {
                return "select " + "- ".repeat(levels) + "1";
            }
        }, SUM(900) {
            @Override
            String query(int levels) {
                return "select n" + " + 1".repeat(levels) + " from t";
            }
        }, COMPARISONS(900) {
            @Override
            String query(int levels) {
                return "select n = 1" + " = true".repeat(levels) + " from t";
            }
        }, CASTS(900) {
            @Override
            String query(int levels) {
                return "select n" + "::int".repeat(levels) + " from t";
            }
        }, SUBQUERIES(30) {
            @Override
            String query(int levels) {
                return "select n from t where n in (".repeat(levels) + "1" + ")".repeat(levels);
            }
        }, DERIVED(10) {
            @Override
            String query(int levels) {
                return "select n from (".repeat(levels) + "select n from t" + ")".repeat(levels);
            }
        }, WITH(5) {
            @Override
            String query(int levels) {
                var query = new StringBuilder("with w0 as (select n from t)");
                for (int i = 1; i <= levels; i++) {
                    query.append(", w").append(i).append(" as (select n from w").append(i - 1).append(")");
                }
                return query + " select n from w" + levels;
            }
        }, UNIONS(300) {
            @Override
            String query(int levels) {
                return "select n from t" + " union all select n from t".repeat(levels);
            }
        }, JOINS(50) {
            @Override
            String query(int levels) {
                return "select 1 from " + "(".repeat(levels) + "t" + " cross join t)".repeat(levels);
            }
        }, CASES(90) {
            @Override
            String query(int levels) {
                return "select " + "case when n = 1 then ".repeat(levels) + "1" + " end".repeat(levels) + " from t";
            }
        }, TYPES(900) {
            @Override
            String query(int levels) {
                return "select cast(null as int" + " array".repeat(levels) + ")";
            }
        };

        private final int allowed;

        Nested(int allowed) {
            this.allowed = allowed;
        }

        abstract String query(int levels);
    }

    @BeforeEach
    public void start() {
        state = new SqlStateMachine(DIGEST.getOrigin(), "jdbc:h2:mem:nesting-" + System.nanoTime(), new Properties(),
                                    checkpoints);
        state.getExecutor().genesis(DIGEST.getOrigin(), List.of(transaction("create table t(n int)",
                                                                            "insert into t values(1)")));
    }

    @AfterEach
    public void stop() {
        state.close();
    }

    @ParameterizedTest
    @EnumSource(Nested.class)
    public void whatIsAllowedFitsOnHalfAStackAndMoreIsRefused(Nested nested) throws Exception {
        assertNull(query(nested.query(nested.allowed)), "allowed");
        for (var levels : List.of(1001, 20_000)) {
            var refused = query(nested.query(levels));
            assertNotNull(refused, "not refused: " + levels);
            assertTooMuch(refused);
        }
    }

    /** They are not nested, whatever their count */
    @Test
    public void longListsAreAllowed() throws Exception {
        for (var list : List.of("select * from t where n = 1" + " or n = 2".repeat(5000),
                                "select * from t where n > 0" + " and n < 9".repeat(5000),
                                "select 'a'" + " || 'b'".repeat(5000),
                                "select * from t where n in (1" + ", 2".repeat(5000) + ")",
                                "insert into t values (1)" + ", (1 + 1)".repeat(5000))) {
            assertNull(list.startsWith("insert") ? execute(list) : query(list), () -> list.substring(0, 40));
        }
    }

    @Test
    public void viewsCountWithWhatTheyRead() throws Exception {
        assertNull(execute("create view v0 as select n from t"));
        ExecutionException refused = null;
        int views = 0;
        while (refused == null && views < 100) {
            views++;
            refused = execute("create view v%s as select n from v%s".formatted(views, views - 1));
        }
        assertNotNull(refused, "views on views without end");
        assertTooMuch(refused);
        assertTrue(views > 5, "views: " + views);
        assertNull(execute("insert into t select n from v" + (views - 1)));
    }

    /** Each is planned again for every table that reads it, so few views are enough to keep a member busy for ever */
    @Test
    public void viewsThatReadAViewManyTimesAreCounted() throws Exception {
        assertNull(execute("create view v0 as select n from t"));
        ExecutionException refused = null;
        for (int view = 1; view < 10 && refused == null; view++) {
            refused = execute("create view v%s as select 1 as n from v%2$s a, v%2$s b, v%2$s c, v%2$s d".formatted(view,
                                                                                                                view - 1));
        }
        assertNotNull(refused, "tables without end");
        assertTooMuch(refused);
    }

    private static void assertTooMuch(ExecutionException refused) {
        assertTrue(refused.getMessage().contains("nesting of more than") || refused.getMessage()
                                                                                   .contains("planned more than"),
                   () -> "" + refused);
    }

    private ExecutionException execute(String sql) throws Exception {
        return execute(transaction(sql));
    }

    private ExecutionException query(String sql) throws Exception {
        var statement = state.getMutator(null).statement(sql);
        return execute(Transaction.newBuilder()
                                  .setContent(Txn.newBuilder().setStatement(statement).build().toByteString())
                                  .build());
    }

    private ExecutionException execute(Transaction transaction) throws Exception {
        var completion = new CompletableFuture<Object>();
        var thrown = new AtomicReference<Throwable>();
        var thread = new Thread(null, () -> {
            var block = ULong.valueOf(height++);
            var executor = state.getExecutor();
            executor.beginBlock(block, DIGEST.digest(block.toString()));
            executor.execute(0, DIGEST.getOrigin(), transaction, completion);
            executor.endBlock(block, DIGEST.digest(block.toString()));
        }, "member", STACK);
        thread.setUncaughtExceptionHandler((t, e) -> thrown.set(e));
        thread.start();
        thread.join();
        if (thrown.get() != null) {
            throw new AssertionError("the member stopped", thrown.get());
        }
        try {
            completion.get();
            return null;
        } catch (ExecutionException e) {
            return e;
        }
    }

    private static Transaction transaction(String... sql) {
        return Transaction.newBuilder()
                          .setContent(Txn.newBuilder().setBatch(Mutator.batch(sql)).build().toByteString())
                          .build();
    }
}
