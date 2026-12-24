/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.state.proto.*;
import com.hellblazer.delos.state.proto.ChangeLog.Builder;
import com.hellblazer.delos.choam.Session;
import com.hellblazer.delos.choam.support.InvalidTransaction;
import com.hellblazer.delos.state.SqlStateMachine.CallResult;
import deterministic.org.h2.value.Value;
import deterministic.org.h2.value.ValueToObjectConverter;
import liquibase.Contexts;
import liquibase.LabelExpression;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Serial;
import java.net.URL;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLType;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The mutation API for the materialized view
 *
 * @author hal.hildebrand
 */
public class Mutator {
    private final deterministic.org.h2.engine.Session h2Session;
    private final Session                             session;

    public Mutator(Session session, deterministic.org.h2.engine.Session h2Session) {
        this.session = session;
        this.h2Session = h2Session;
    }

    public static BatchedTransaction batch(Message... messages) {
        BatchedTransaction.Builder builder = BatchedTransaction.newBuilder();
        for (Message message : messages) {
            switch (message) {
            case Call call -> builder.addTransactions(Txn.newBuilder().setCall(call));
            case Batch batch -> builder.addTransactions(Txn.newBuilder().setBatch(batch));
            case BatchUpdate batchUpdate -> builder.addTransactions(Txn.newBuilder().setBatchUpdate(batchUpdate));
            case Statement statement -> builder.addTransactions(Txn.newBuilder().setStatement(statement));
            case null, default -> throw new IllegalArgumentException(
            "Unknown transaction batch element type: " + (message == null ? "null" : message.getClass()));
            }
        }
        return builder.build();
    }

    public static Batch batch(String... statements) {
        Batch.Builder builder = Batch.newBuilder();
        for (String sql : statements) {
            builder.addStatements(sql);
        }
        return builder.build();
    }

    public static ChangeLog changeLog(ByteString resources, String root) {
        return changeLog(resources, root, null, null).build();
    }

    public static Builder changeLog(ByteString resources, String root, Contexts context, LabelExpression labels) {
        final var builder = ChangeLog.newBuilder().setResources(resources).setRoot(root);
        if (context != null && !context.getContexts().isEmpty()) {
            builder.setContext(String.join(",", context.getContexts()));
        }
        if (labels != null && !labels.getLabels().isEmpty()) {
            builder.setLabels(String.join(",", labels.getLabels()));
        }
        return builder;
    }

    public static ChangeLog changeLog(int count, ByteString resources, String root, Contexts context,
                                      LabelExpression labels) {
        return changeLog(resources, root, context, labels).setCount(count).build();
    }

    public static ChangeLog changeLog(int count, Map<Path, URL> resources, String root, Contexts context,
                                      LabelExpression labels) {
        return changeLog(resourcesFrom(resources), root, context, labels).setCount(count).build();
    }

    public static ChangeLog changeLog(int count, Path resources, String root, Contexts context,
                                      LabelExpression labels) {
        return changeLog(resourcesFrom(resources), root, context, labels).setCount(count).build();
    }

    public static ChangeLog changeLog(Map<Path, URL> resources, String root) {
        return changeLog(resourcesFrom(resources), root, null, null).build();
    }

    public static ChangeLog changeLog(Path resources, String root) {
        return changeLog(resourcesFrom(resources), root, null, null).build();
    }

    public static ChangeLog changeLog(String tag, ByteString resources, String root, Contexts context,
                                      LabelExpression labels) {
        return changeLog(resources, root, context, labels).setTag(tag).build();
    }

    public static ChangeLog changeLog(String tag, Map<Path, URL> resources, String root, Contexts context,
                                      LabelExpression labels) {
        return changeLog(resourcesFrom(resources), root, context, labels).setTag(tag).build();
    }

    public static ChangeLog changeLog(String tag, Path resources, String root, Contexts context,
                                      LabelExpression labels) {
        return changeLog(resourcesFrom(resources), root, context, labels).setTag(tag).build();
    }

    public static ByteString resourcesFrom(Map<Path, URL> resources) {
        final var baos = new ByteArrayOutputStream();
        try (ZipOutputStream zs = new ZipOutputStream(baos)) {
            resources.forEach((key, value) -> {
                ZipEntry zipEntry = new ZipEntry(key.toString());
                try {
                    zs.putNextEntry(zipEntry);
                    try (var is = value.openStream()) {
                        is.transferTo(zs);
                    }
                    zs.closeEntry();
                } catch (IOException e) {
                    throw new IllegalStateException("error creating entry: " + key, e);
                }
            });
        } catch (IOException e) {
            throw new IllegalStateException("error creating resources: " + resources, e);
        }
        return ByteString.copyFrom(baos.toByteArray());
    }

    public static ByteString resourcesFrom(Path sourceDirectory, FileVisitOption... options) {
        final var baos = new ByteArrayOutputStream();
        try (ZipOutputStream zs = new ZipOutputStream(baos)) {
            Files.walk(sourceDirectory, options).filter(path -> !Files.isDirectory(path)).forEach(path -> {
                ZipEntry zipEntry = new ZipEntry(sourceDirectory.relativize(path).toString());
                try {
                    zs.putNextEntry(zipEntry);
                    Files.copy(path, zs);
                    zs.closeEntry();
                } catch (IOException e) {
                    throw new IllegalStateException("error creating entry: " + path, e);
                }
            });
        } catch (IOException e) {
            throw new IllegalStateException("error creating resources: " + sourceDirectory, e);
        }
        return ByteString.copyFrom(baos.toByteArray());
    }

    /**
     * @param retentionBlocks how many block heights a recorded key is remembered for; 0 for the default
     * @return the transaction body that turns idempotency keys on, or changes the retention
     */
    public static IdempotencyConfig idempotencyConfig(long retentionBlocks) {
        return IdempotencyConfig.newBuilder().setRetentionBlocks(retentionBlocks).build();
    }

    public static Migration update(ChangeLog changeLog) {
        return Migration.newBuilder().setUpdate(changeLog).build();
    }

    public BatchBuilder batch() {
        return new BatchBuilder(session);
    }

    public BatchUpdate batch(String sql, List<List<Value>> batch) {
        BatchUpdate.Builder builder = BatchUpdate.newBuilder().setSql(sql);
        for (List<Value> arguments : batch) {
            StreamTransfer tfr = new StreamTransfer(h2Session);
            builder.addBatch(Arguments.newBuilder().setVersion(tfr.getVersion()).setArgs(tfr.write(arguments)));
        }

        return builder.build();
    }

    public BatchUpdate batchOf(String sql, List<List<Object>> batch) {
        return batch(sql, batch.stream()
                               .map(args -> args.stream().map(this::convert).collect(Collectors.toList()))
                               .collect(Collectors.toList()));
    }

    public Call call(EXECUTION execution, String sql, List<SQLType> outParameters, Object... arguments) {
        Value[] argValues = new Value[arguments.length];
        for (int i = 0; i < arguments.length; i++) {
            argValues[i] = convert(arguments[i]);
        }
        return call(execution, sql, outParameters, argValues);
    }

    public Call call(EXECUTION execution, String sql, List<SQLType> outParameters, Value... arguments) {
        StreamTransfer tfr = new StreamTransfer(h2Session);
        return Call.newBuilder()
                   .setExecution(execution)
                   .addAllOutParameters(outParameters.stream().map(SQLType::getVendorTypeNumber).toList())
                   .setSql(sql)
                   .setArgs(Arguments.newBuilder()
                                     .setVersion(tfr.getVersion())
                                     .setArgs(
                                     arguments == null ? ByteString.EMPTY : tfr.write(Arrays.asList(arguments))))
                   .build();
    }

    public Call call(String sql) {
        return call(EXECUTION.EXECUTE, sql, Collections.emptyList());
    }

    public Call call(String sql, List<SQLType> outParameters, Object... arguments) {
        return call(EXECUTION.EXECUTE, sql, outParameters, arguments);
    }

    public Call call(String sql, Object... arguments) {
        return call(EXECUTION.EXECUTE, sql, Collections.emptyList(), arguments);
    }

    public Script callScript(String className, String method, String source, Value... args) {
        StreamTransfer tfr = new StreamTransfer(h2Session);
        return Script.newBuilder()
                     .setClassName(className)
                     .setMethod(method)
                     .setSource(source)
                     .setArgs(
                     Arguments.newBuilder().setVersion(tfr.getVersion()).setArgs(tfr.write(Arrays.asList(args))))
                     .build();
    }

    public Value convert(Object x) {
        return ValueToObjectConverter.objectToValue(h2Session, x, Value.UNKNOWN);
    }

    public CompletableFuture<int[]> execute(Batch batch, Duration timeout) throws InvalidTransaction {
        return execute(batch, 1, timeout);
    }

    public CompletableFuture<int[]> execute(BatchUpdate batchUpdate, Duration timeout) throws InvalidTransaction {
        return execute(batchUpdate, 1, timeout);
    }

    public CompletableFuture<CallResult> execute(Call call, Duration timeout) throws InvalidTransaction {
        return execute(call, 1, timeout);
    }

    public CompletableFuture<Boolean> execute(Migration migration, Duration timeout) throws InvalidTransaction {
        return execute(migration, 1, timeout);
    }

    public <T> CompletableFuture<T> execute(Script script, Duration timeout) throws InvalidTransaction {
        return execute(script, 1, timeout);
    }

    public CompletableFuture<List<ResultSet>> execute(Statement statement, Duration timeout) throws InvalidTransaction {
        return execute(statement, 1, timeout);
    }

    public CompletableFuture<int[]> execute(Batch batch, int retries, Duration timeout) throws InvalidTransaction {
        return session.submit(Txn.newBuilder().setBatch(batch).build(), retries, timeout);
    }

    public CompletableFuture<int[]> execute(BatchUpdate batchUpdate, int retries, Duration timeout)
    throws InvalidTransaction {
        return session.submit(Txn.newBuilder().setBatchUpdate(batchUpdate).build(), retries, timeout);
    }

    public CompletableFuture<CallResult> execute(Call call, int retries, Duration timeout) throws InvalidTransaction {
        return session.submit(Txn.newBuilder().setCall(call).build(), retries, timeout);
    }

    public CompletableFuture<Boolean> execute(Migration migration, int retries, Duration timeout)
    throws InvalidTransaction {
        return session.submit(Txn.newBuilder().setMigration(migration).build(), retries, timeout);
    }

    public <T> CompletableFuture<T> execute(Script script, int retries, Duration timeout) throws InvalidTransaction {
        return session.submit(Txn.newBuilder().setScript(script).build(), retries, timeout);
    }

    public CompletableFuture<List<ResultSet>> execute(Statement statement, int retries, Duration timeout)
    throws InvalidTransaction {
        return session.submit(Txn.newBuilder().setStatement(statement).build(), retries, timeout);
    }

    /**
     * {@link #execute(Batch, Duration)} under an idempotency key: every attempt carries the key, so at most one of them
     * is applied.
     */
    public CompletableFuture<int[]> execute(Batch batch, Duration timeout, IdempotencyKey key)
    throws InvalidTransaction {
        return execute(batch, 1, timeout, key);
    }

    public CompletableFuture<int[]> execute(Batch batch, int retries, Duration timeout, IdempotencyKey key)
    throws InvalidTransaction {
        return submit(session, Txn.newBuilder().setBatch(batch), retries, timeout, key);
    }

    /**
     * {@link #execute(BatchUpdate, Duration)} under an idempotency key: every attempt carries the key, so at most one
     * of them is applied.
     */
    public CompletableFuture<int[]> execute(BatchUpdate batchUpdate, Duration timeout, IdempotencyKey key)
    throws InvalidTransaction {
        return execute(batchUpdate, 1, timeout, key);
    }

    public CompletableFuture<int[]> execute(BatchUpdate batchUpdate, int retries, Duration timeout, IdempotencyKey key)
    throws InvalidTransaction {
        return submit(session, Txn.newBuilder().setBatchUpdate(batchUpdate), retries, timeout, key);
    }

    /**
     * {@link #execute(Call, Duration)} under an idempotency key: every attempt carries the key, so at most one of them
     * is applied.
     */
    public CompletableFuture<CallResult> execute(Call call, Duration timeout, IdempotencyKey key)
    throws InvalidTransaction {
        return execute(call, 1, timeout, key);
    }

    public CompletableFuture<CallResult> execute(Call call, int retries, Duration timeout, IdempotencyKey key)
    throws InvalidTransaction {
        return submit(session, Txn.newBuilder().setCall(call), retries, timeout, key);
    }

    /**
     * {@link #execute(Migration, Duration)} under an idempotency key: every attempt carries the key, so at most one of
     * them is applied.
     */
    public CompletableFuture<Boolean> execute(Migration migration, Duration timeout, IdempotencyKey key)
    throws InvalidTransaction {
        return execute(migration, 1, timeout, key);
    }

    public CompletableFuture<Boolean> execute(Migration migration, int retries, Duration timeout, IdempotencyKey key)
    throws InvalidTransaction {
        return submit(session, Txn.newBuilder().setMigration(migration), retries, timeout, key);
    }

    /**
     * {@link #execute(Script, Duration)} under an idempotency key: every attempt carries the key, so at most one of
     * them is applied.
     */
    public <T> CompletableFuture<T> execute(Script script, Duration timeout, IdempotencyKey key)
    throws InvalidTransaction {
        return execute(script, 1, timeout, key);
    }

    public <T> CompletableFuture<T> execute(Script script, int retries, Duration timeout, IdempotencyKey key)
    throws InvalidTransaction {
        return submit(session, Txn.newBuilder().setScript(script), retries, timeout, key);
    }

    /**
     * {@link #execute(Statement, Duration)} under an idempotency key: every attempt carries the key, so at most one of
     * them is applied.
     */
    public CompletableFuture<List<ResultSet>> execute(Statement statement, Duration timeout, IdempotencyKey key)
    throws InvalidTransaction {
        return execute(statement, 1, timeout, key);
    }

    public CompletableFuture<List<ResultSet>> execute(Statement statement, int retries, Duration timeout,
                                                      IdempotencyKey key)
    throws InvalidTransaction {
        return submit(session, Txn.newBuilder().setStatement(statement), retries, timeout, key);
    }

    /**
     * Turns idempotency keys on for the replicated state, or changes the retention. Every member must already run code
     * that knows this transaction: one that does not ignores it, and then executes the duplicates the others refuse.
     */
    public CompletableFuture<Boolean> execute(IdempotencyConfig config, Duration timeout) throws InvalidTransaction {
        return session.submit(Txn.newBuilder().setIdempotency(config).build(), 1, timeout);
    }

    public Session getSession() {
        return session;
    }

    /**
     * As {@link #execute(Call, Duration, IdempotencyKey)}, for a call that carries a value its sender reads afresh each
     * time, such as a clock reading
     *
     * @param sameWriteAs the call without that value: a repeat under the key has to match it, not the call itself
     * @param note        kept with the key, at most 64 bytes. The result's note is the one of the attempt that was
     *                    applied
     */
    public CompletableFuture<CallResult> execute(Call call, Call sameWriteAs, ByteString note, Duration timeout,
                                                 IdempotencyKey key) throws InvalidTransaction {
        var digest = DigestAlgorithm.DEFAULT.digest(Txn.newBuilder().setCall(sameWriteAs).build().toByteString());
        return submit(session, Txn.newBuilder()
                                  .setCall(call)
                                  .setIdempotencyDigest(ByteString.copyFrom(digest.getBytes()))
                                  .setIdempotencyNote(note), 1, timeout, key);
    }

    // One logical write: the key is part of the message, so every resubmission of it carries the key
    private static <T> CompletableFuture<T> submit(Session session, Txn.Builder txn, int retries, Duration timeout,
                                                   IdempotencyKey key) throws InvalidTransaction {
        Objects.requireNonNull(key, "key cannot be null");
        var transaction = txn.setIdempotencyKey(key.bytes()).build();
        CompletableFuture<Attempt<T>> attempts = Session.retryNesting(() -> attempt(session, transaction, timeout),
                                                                      retries);
        return attempts.thenCompose(Attempt::toFuture);
    }

    // One submission. "Already applied" is its final answer and must not be retried, so it does not fail the attempt
    private static <T> CompletableFuture<Attempt<T>> attempt(Session session, Txn transaction, Duration timeout) {
        CompletableFuture<T> submitted;
        try {
            submitted = session.submit(transaction, timeout);
        } catch (InvalidTransaction e) {
            throw new IllegalStateException("Invalid txn", e);
        }
        return submitted.handle(Attempt::of);
    }

    public Statement statement(EXECUTION execution, String sql, Object... args) {
        Value[] paramValues = new Value[args == null ? 0 : args.length];
        for (int i = 0; i < (args == null ? 0 : args.length); i++) {
            paramValues[i] = convert(args[i]);
        }

        return statement(execution, sql, paramValues);
    }

    public Statement statement(EXECUTION execution, String sql, Value... args) {
        var tfr = new StreamTransfer(h2Session);
        return Statement.newBuilder()
                        .setSql(sql)
                        .setExecution(execution)
                        .setArgs(
                        Arguments.newBuilder().setVersion(tfr.getVersion()).setArgs(tfr.write(Arrays.asList(args))))
                        .build();
    }

    public Statement statement(String sql) {
        return statement(EXECUTION.EXECUTE, sql, (Object[]) null);
    }

    public Statement statement(String sql, Object... args) {
        return statement(EXECUTION.EXECUTE, sql, args);
    }

    public static class BatchBuilder {
        private final BatchedTransaction.Builder batch = BatchedTransaction.newBuilder();
        private final Session                    session;

        public BatchBuilder(Session session) {
            this.session = session;
        }

        public BatchedTransaction build() {
            return batch.build();
        }

        public BatchBuilder execute(BatchUpdate update) {
            batch.addTransactions(Txn.newBuilder().setBatchUpdate(update));
            return this;
        }

        public BatchBuilder execute(Call call) {
            batch.addTransactions(Txn.newBuilder().setCall(call));
            return this;
        }

        public BatchBuilder execute(Migration migration) {
            batch.addTransactions(Txn.newBuilder().setMigration(migration));
            return this;
        }

        public BatchBuilder execute(Script script) {
            batch.addTransactions(Txn.newBuilder().setScript(script));
            return this;
        }

        public BatchBuilder execute(Statement statement) {
            batch.addTransactions(Txn.newBuilder().setStatement(statement));
            return this;
        }

        @SuppressWarnings("unchecked")
        public CompletableFuture<List<?>> submit(Duration timeout) throws InvalidTransaction {
            CompletableFuture<?> submit = session.submit(Txn.newBuilder().setBatched(build()).build(), timeout);
            return (CompletableFuture<List<?>>) submit;
        }

        /**
         * {@link #submit(Duration)} under an idempotency key
         */
        public CompletableFuture<List<?>> submit(Duration timeout, IdempotencyKey key) throws InvalidTransaction {
            return submit(0, timeout, key);
        }

        public CompletableFuture<List<?>> submit(int retries, Duration timeout, IdempotencyKey key)
        throws InvalidTransaction {
            return Mutator.submit(session, Txn.newBuilder().setBatched(build()), retries, timeout, key);
        }
    }

    private record Attempt<T>(T result, RuntimeException refused) {

        @SuppressWarnings("unchecked")
        private static <T> Attempt<T> of(T result, Throwable failure) {
            if (failure == null) {
                return new Attempt<>(result, null);
            }
            var cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause()
                                                                                            : failure;
            if (cause instanceof AlreadyAppliedException applied) {
                return applied.hasResult() ? new Attempt<>((T) applied.result(), null) : new Attempt<>(null, applied);
            }
            if (cause instanceof IdempotencyKeyConflictException conflict) {
                return new Attempt<>(null, conflict);
            }
            throw failure instanceof CompletionException completion ? completion : new CompletionException(failure);
        }

        private CompletableFuture<T> toFuture() {
            return refused == null ? CompletableFuture.completedFuture(result)
                                   : CompletableFuture.failedFuture(refused);
        }
    }

    public static class BatchedTransactionException extends Exception {

        @Serial
        private static final long serialVersionUID = 1L;

        private final int index;

        public BatchedTransactionException(int index, String message, Throwable cause) {
            super(message, cause);
            this.index = index;
        }

        public BatchedTransactionException(int index, Throwable cause) {
            this(index, "Exception in " + index, cause);
        }

        public int getIndex() {
            return index;
        }

    }
}
