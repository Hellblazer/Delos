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
import com.hellblazer.delos.state.proto.BatchedTransaction;
import com.hellblazer.delos.state.proto.Txn;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A script fails in whatever way: the transaction fails, and the state machine goes on. Else one sender stops the member
 * it submits to, or all of them.
 *
 * @author hal.hildebrand
 */
public class FailingScriptTest {
    private static final DigestAlgorithm DIGEST = DigestAlgorithm.DEFAULT;

    @TempDir
    private File directory;

    @ParameterizedTest
    @ValueSource(strings = { //
    "{ static { RAN; if (true) throw new Error(\"initializer\"); } public static void call() { } }", //
    "{ static { RAN; } static long[] a = new long[Integer.MAX_VALUE]; public static void call() { } }", //
    "{ public Failing() { RAN; throw new Error(\"constructor\"); } public static void call() { } }", //
    "{ public static void call() { RAN; throw new Error(\"method\"); } }", //
    // causes in a circle
    "{ public static void call() { RAN; RuntimeException a = new RuntimeException(\"a\");"
    + " a.initCause(new RuntimeException(\"b\", a)); throw a; } }", //
    // causes without end
    "extends RuntimeException { public Throwable getCause() { return new Failing(); }"
    + " public static void call() { RAN; throw new Failing(); } }", //
    // the constructor with a message sets the cause
    "{ public static void call() throws Exception { RAN;"
    + " throw new ClassNotFoundException(\"a\", new Exception(\"b\")); } }", //
    // a failure that fails when it is looked at
    "extends RuntimeException { public String getMessage() { throw new Error(\"message\"); }"
    + " public String toString() { throw new Error(\"string\"); }"
    + " public static void call() { RAN; throw new Failing(); } }", //
    "extends Error { public Failing() { } public Failing(String m) { throw new Error(m); }"
    + " public static void call() { RAN; throw new Failing(); } }" })
    public void failsAlone(String body) throws Exception {
        for (var batched : List.of(false, true)) {
            for (var submitted : List.of(true, false)) {
                goesOnAfter(body, batched, submitted);
            }
        }
    }

    /** The class of a failure can be the sender's. Whoever is told of it must not run its code */
    @Test
    public void theSenderIsToldInAClassOfOurs() {
        class Theirs extends RuntimeException {
            Theirs() {
                super("theirs", new IllegalArgumentException("cause"));
            }
        }
        // of the application, though it has no constructor to use
        assertEquals(RuntimeException.class, ExceptionNormalizer.normalize(new Theirs()).getClass());
        var cause = ExceptionNormalizer.normalize(new Theirs()).getCause();
        assertEquals(IllegalArgumentException.class, cause.getClass());
        assertEquals("cause", cause.getMessage());
    }

    private void goesOnAfter(String body, boolean batched, boolean submitted) throws Exception {
        var how = " batched: " + batched + " submitted: " + submitted;
        var state = new SqlStateMachine(DIGEST.getOrigin(), "jdbc:h2:mem:" + UUID.randomUUID(), new Properties(),
                                        new File(directory, "checkpoints"));
        try {
            var executor = state.getExecutor();
            executor.genesis(DIGEST.getOrigin(), List.of(transaction(Mutator.senderRules(true)),
                                                         sql("create table t (id int primary key)")));
            executor.beginBlock(ULong.valueOf(1), DIGEST.getLast());
            var script = Txn.newBuilder()
                            .setScript(new Mutator(null, state.getSession()).callScript("test.Failing", "call",
                                                                                       "package test; public class Failing "
                                                                                       + body.replace("RAN",
                                                                                                    "System.setProperty(\"failing.ran\", \"\")")))
                            .build();
            var failed = submitted ? new CompletableFuture<Object>() : null;

            executor.execute(0, DIGEST.getOrigin(), transaction(batched ? Txn.newBuilder()
                                                                             .setBatched(
                                                                             BatchedTransaction.newBuilder()
                                                                                               .addTransactions(script))
                                                                             .build() : script), failed);

            assertNotNull(System.clearProperty("failing.ran"), "the script did not get as far as to fail" + how);
            if (submitted) {
                var failure = assertThrows(ExecutionException.class, () -> failed.get(10, TimeUnit.SECONDS));
                for (var t = failure.getCause(); t != null; t = t.getCause()) {
                    assertFalse(t.getClass().getName().startsWith("test."), "of the sender: " + t.getClass() + how);
                }
            }
            var next = new CompletableFuture<Object>();
            executor.execute(1, DIGEST.getOrigin(), sql("insert into t values (1)"), next);
            next.get(10, TimeUnit.SECONDS);
            assertDoesNotThrow(() -> executor.endBlock(ULong.valueOf(1), DIGEST.getLast()), how);
        } finally {
            state.close();
        }
    }

    private static Transaction sql(String sql) {
        return transaction(Txn.newBuilder().setBatch(Mutator.batch(sql)).build());
    }

    private static Transaction transaction(Txn txn) {
        return Transaction.newBuilder().setContent(txn.toByteString()).build();
    }
}
