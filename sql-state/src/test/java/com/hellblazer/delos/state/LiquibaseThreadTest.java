/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.state.liquibase.ReplicatedChangeLogHistoryService;
import com.hellblazer.delos.state.proto.ChangeLog;
import com.hellblazer.delos.state.proto.Migration;
import com.hellblazer.delos.state.proto.Txn;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Blocks are executed on virtual threads. Liquibase must not be: when several members of a process first use it at the
 * same time, with few processors, they can wait for each other for good.
 *
 * @author hal.hildebrand
 */
public class LiquibaseThreadTest {
    private static final DigestAlgorithm DIGEST = DigestAlgorithm.DEFAULT;

    @TempDir
    private File directory;

    @Test
    public void liquibaseRunsOnAPlatformThread() throws Exception {
        var threads = ConcurrentHashMap.<Thread>newKeySet();
        var watch = new AppenderBase<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) { // on the thread that logs
                threads.add(Thread.currentThread());
            }
        };
        // it logs in here, from within an update
        var logger = (Logger) LoggerFactory.getLogger(ReplicatedChangeLogHistoryService.class);
        watch.setContext(logger.getLoggerContext());
        watch.start();
        logger.addAppender(watch);
        try {
            var state = state();
            on(Thread.ofVirtual().factory(), () -> genesis(state));
            assertFalse(threads.isEmpty(), "Liquibase logs nothing at genesis");
            assertTrue(threads.stream().noneMatch(Thread::isVirtual), "genesis on: " + threads);
            threads.clear();
            on(Thread.ofVirtual().factory(), () -> migrate(state, schema()));
            assertFalse(threads.isEmpty(), "Liquibase logs nothing in a migration");
            assertTrue(threads.stream().noneMatch(Thread::isVirtual), "migration on: " + threads);
        } finally {
            logger.detachAppender(watch);
        }
    }

    /** The clock and the entropy of the block go with it: what Liquibase writes is the same on every member */
    @Test
    public void theThreadMakesNoDifferenceToTheState() throws Exception {
        var histories = new ArrayList<String>();
        for (var factory : List.of(Thread.ofVirtual().factory(), Thread.ofPlatform().factory())) {
            var state = state();
            on(factory, () -> {
                genesis(state);
                return migrate(state, schema());
            });
            histories.add(history(state));
        }
        assertTrue(histories.getFirst().contains("basic-schema"), histories.getFirst());
        assertEquals(histories.getFirst(), histories.getLast());
    }

    @Test
    public void aFailureIsReportedAsBefore() throws Exception {
        var state = state();
        on(Thread.ofVirtual().factory(), () -> genesis(state));
        var none = ChangeLog.newBuilder().setRoot("none.xml").build();
        var failure = assertThrows(ExecutionException.class,
                                   () -> on(Thread.ofVirtual().factory(), () -> migrate(state, none)));
        var cause = failure.getCause();
        while (cause != null && !(cause instanceof SQLException)) {
            cause = cause.getCause();
        }
        assertNotNull(cause, "not an SQL exception: " + failure.getCause());
        assertEquals("Exception during migration", cause.getMessage());
    }

    private static <T> T on(ThreadFactory factory, Callable<T> action) throws Exception {
        var task = new FutureTask<>(action);
        factory.newThread(task).start();
        return task.get(60, TimeUnit.SECONDS);
    }

    private static Void genesis(SqlStateMachine state) {
        state.getExecutor().genesis(DIGEST.getLast(), SenderSqlTest.CODE_ALLOWED);
        return null;
    }

    private static Object migrate(SqlStateMachine state, ChangeLog changes) throws Exception {
        var result = new CompletableFuture<Object>();
        var migration = Migration.newBuilder().setUpdate(changes);
        state.getExecutor().beginBlock(ULong.valueOf(1), DIGEST.getOrigin().prefix("block"));
        state.getExecutor()
             .execute(0, Digest.NONE, Transaction.newBuilder()
                                                 .setContent(
                                                 Txn.newBuilder().setMigration(migration).build().toByteString())
                                                 .build(), result);
        try {
            return result.get(30, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw (Exception) e.getCause();
        }
    }

    private static ChangeLog schema() {
        return Mutator.changeLog(Path.of("src", "test", "resources", "determinism-test"), "basic-schema.xml");
    }

    // each row of what Liquibase keeps of the changes, with the times
    private static String history(SqlStateMachine state) throws SQLException {
        var rows = new StringBuilder();
        try (var connection = state.newConnection(); var statement = connection.createStatement();
             var result = statement.executeQuery("select * from databasechangelog order by orderexecuted")) {
            while (result.next()) {
                for (int i = 1; i <= result.getMetaData().getColumnCount(); i++) {
                    rows.append(result.getString(i)).append(' ');
                }
                rows.append('\n');
            }
        }
        return rows.toString();
    }

    private SqlStateMachine state() {
        return new SqlStateMachine("jdbc:h2:mem:" + UUID.randomUUID(), new Properties(),
                                   new File(directory, UUID.randomUUID().toString()));
    }
}
