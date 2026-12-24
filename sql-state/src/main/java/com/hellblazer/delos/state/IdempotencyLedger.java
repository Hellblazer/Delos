/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.state.SqlStateMachine.CallResult;
import com.hellblazer.delos.state.proto.*;
import org.joou.ULong;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * The idempotency keys the replicated state remembers, in <code>delos_internal.idempotency</code>. Its tables are
 * ordinary replicated state: they are created by an {@link IdempotencyConfig} transaction, ride the checkpoint and are
 * pruned by block height, so every member decides alike. Until that transaction the tables do not exist and the state is
 * the one of a member that knows nothing of keys.
 * <p>
 * Not thread safe: called only by the state machine, from its execution thread.
 *
 * @author hal.hildebrand
 */
class IdempotencyLedger implements AutoCloseable {

    static final long DEFAULT_RETENTION_BLOCKS = 10_000;
    // larger first results are not kept; the key still is
    private static final int MAX_OUTCOME_BYTES = 64 * 1024;
    // of a declared digest and of a note
    private static final int MAX_DECLARED_BYTES = 64;

    private static final String SETTING_EXISTS  = "SELECT COUNT(*) FROM information_schema.tables WHERE UPPER(table_schema) = 'DELOS_INTERNAL' AND UPPER(table_name) = 'IDEMPOTENCY_SETTING'";
    private static final String CREATE_KEYS     = "CREATE TABLE IF NOT EXISTS delos_internal.idempotency(idem_key VARBINARY("
    + IdempotencyKey.MAX_BYTES + ") NOT NULL, digest VARBINARY(" + MAX_DECLARED_BYTES
    + ") NOT NULL, height BIGINT NOT NULL, note VARBINARY(" + MAX_DECLARED_BYTES + ") NOT NULL, outcome VARBINARY("
    + MAX_OUTCOME_BYTES + "), CONSTRAINT idempotency_pk PRIMARY KEY(idem_key))";
    private static final String CREATE_INDEX    = "CREATE INDEX IF NOT EXISTS delos_internal.idempotency_height ON delos_internal.idempotency(height)";
    private static final String CREATE_SETTING  = "CREATE TABLE IF NOT EXISTS delos_internal.idempotency_setting(_u INT NOT NULL, retention BIGINT NOT NULL)";
    private static final String MERGE_SETTING   = "MERGE INTO delos_internal.idempotency_setting(_u, retention) KEY(_u) VALUES(1, ?)";
    private static final String SELECT_SETTING  = "SELECT retention FROM delos_internal.idempotency_setting WHERE _u = 1";
    private static final String SELECT_KEY      = "SELECT digest, height, note, outcome FROM delos_internal.idempotency WHERE idem_key = ?";
    private static final String INSERT_KEY      = "INSERT INTO delos_internal.idempotency(idem_key, digest, height, note, outcome) VALUES(?, ?, ?, ?, ?)";
    private static final String DELETE_BELOW    = "DELETE FROM delos_internal.idempotency WHERE height < ?";

    private PreparedStatement select;
    private PreparedStatement insert;
    private PreparedStatement delete;
    private long              retention;

    @Override
    public void close() throws SQLException {
        var statements = new PreparedStatement[] { select, insert, delete };
        select = insert = delete = null;
        for (var statement : statements) {
            if (statement != null) {
                statement.close();
            }
        }
    }

    /**
     * Create the tables if they are not there and set the retention
     */
    void configure(Connection connection, long retentionBlocks) throws SQLException {
        if (retentionBlocks < 0) {
            throw new IllegalArgumentException("Negative idempotency key retention: " + retentionBlocks);
        }
        try (var statement = connection.createStatement()) {
            statement.execute(CREATE_KEYS);
            statement.execute(CREATE_INDEX);
            statement.execute(CREATE_SETTING);
        }
        try (var merge = connection.prepareStatement(MERGE_SETTING)) {
            merge.setLong(1, retentionBlocks == 0 ? DEFAULT_RETENTION_BLOCKS : retentionBlocks);
            merge.execute();
        }
        load(connection);
    }

    boolean enabled() {
        return select != null;
    }

    /**
     * @return what is recorded under the key, or null if nothing is
     */
    Recorded find(ByteString key) throws SQLException {
        select.setBytes(1, key.toByteArray());
        try (var results = select.executeQuery()) {
            return results.next() ? new Recorded(key, ByteString.copyFrom(results.getBytes(1)),
                                                 ULong.valueOf(results.getLong(2)),
                                                 ByteString.copyFrom(results.getBytes(3)), results.getBytes(4)) : null;
        }
    }

    /**
     * Take the setting from the state, as it is at start up, after a restore and after a configuration
     */
    void load(Connection connection) throws SQLException {
        close();
        try (var statement = connection.createStatement()) {
            try (var results = statement.executeQuery(SETTING_EXISTS)) {
                if (!results.next() || results.getInt(1) == 0) {
                    return;
                }
            }
            try (var results = statement.executeQuery(SELECT_SETTING)) {
                if (!results.next()) {
                    return;
                }
                retention = results.getLong(1);
            }
        }
        select = connection.prepareStatement(SELECT_KEY);
        insert = connection.prepareStatement(INSERT_KEY);
        delete = connection.prepareStatement(DELETE_BELOW);
    }

    /**
     * Forget the keys recorded more than the retention below the height
     */
    void prune(ULong height) throws SQLException {
        if (!enabled()) {
            return;
        }
        var cutoff = height.longValue() - retention;
        if (cutoff > 0) {
            delete.setLong(1, cutoff);
            delete.execute();
        }
    }

    /**
     * What a later transaction under the key must match to be the same write: the digest its sender declared, else the
     * digest of the bytes that were ordered, which every member has alike
     */
    static ByteString digestOf(Txn txn, ByteString content) {
        return txn.getIdempotencyDigest().isEmpty() ? ByteString.copyFrom(
        DigestAlgorithm.DEFAULT.digest(content).getBytes()) : txn.getIdempotencyDigest();
    }

    /**
     * Record the key of a transaction that has been applied, with its result when that can be kept
     */
    void record(Txn txn, ByteString digest, ULong height, Object result) throws SQLException {
        var outcome = outcomeOf(txn, result);
        insert.setBytes(1, txn.getIdempotencyKey().toByteArray());
        insert.setBytes(2, digest.toByteArray());
        insert.setLong(3, height.longValue());
        insert.setBytes(4, txn.getIdempotencyNote().toByteArray());
        insert.setBytes(5, outcome == null || outcome.getSerializedSize() > MAX_OUTCOME_BYTES ? null
                                                                                            : outcome.toByteArray());
        insert.execute();
    }

    /**
     * Refuse the keys that cannot be honoured
     */
    void validate(Txn txn) {
        if (txn.getIdempotencyKey().size() > IdempotencyKey.MAX_BYTES) {
            throw new IllegalArgumentException(
            "Idempotency key of " + txn.getIdempotencyKey().size() + " bytes, the maximum is "
            + IdempotencyKey.MAX_BYTES);
        }
        if (txn.getIdempotencyDigest().size() > MAX_DECLARED_BYTES
        || txn.getIdempotencyNote().size() > MAX_DECLARED_BYTES) {
            throw new IllegalArgumentException(
            "Idempotency digest or note of more than " + MAX_DECLARED_BYTES + " bytes");
        }
        if (txn.hasBatched()) {
            validateElements(txn.getBatched());
        }
    }

    private static void validateElements(BatchedTransaction batched) {
        for (var element : batched.getTransactionsList()) {
            if (!element.getIdempotencyKey().isEmpty()) {
                throw new IllegalArgumentException(
                "An element of a batched transaction carries an idempotency key; the key belongs to the transaction");
            }
            if (element.hasBatched()) {
                validateElements(element.getBatched());
            }
        }
    }

    // The result as the given kind of transaction returns it, or null if the outcome is of another kind
    private static Decoded decode(Txn txn, Outcome outcome, ULong height, ByteString note) {
        return switch (txn.getExecutionCase()) {
            case CALL -> outcome.hasCall() ? new Decoded(
            new CallResult(outcome.getCall().getValuesList().stream().map(IdempotencyLedger::valueOf).toList(),
                           new ArrayList<>(), height, note)) : null;
            case STATEMENT -> outcome.hasCounts() ? new Decoded(new ArrayList<>()) : null;
            case BATCH, BATCHUPDATE -> outcome.hasCounts() ? new Decoded(
            outcome.getCounts().getCountsList().stream().mapToInt(Integer::intValue).toArray()) : null;
            case MIGRATION, IDEMPOTENCY -> outcome.hasFlag() ? new Decoded(outcome.getFlag()) : null;
            case SCRIPT -> outcome.hasValue() ? new Decoded(valueOf(outcome.getValue())) : null;
            case BATCHED -> outcome.hasBatched() ? decode(txn.getBatched(), outcome.getBatched(), height) : null;
            default -> null;
        };
    }

    private static Decoded decode(BatchedTransaction batched, Outcomes outcomes, ULong height) {
        if (batched.getTransactionsCount() != outcomes.getOutcomesCount()) {
            return null;
        }
        List<Object> results = new ArrayList<>();
        for (int i = 0; i < outcomes.getOutcomesCount(); i++) {
            var element = decode(batched.getTransactions(i), outcomes.getOutcomes(i), height, ByteString.EMPTY);
            if (element == null) {
                return null;
            }
            results.add(element.result());
        }
        return new Decoded(results);
    }

    // The result in the form it is kept in, or null if it cannot be kept
    private static Outcome outcomeOf(Txn txn, Object result) {
        var outcome = Outcome.newBuilder();
        switch (txn.getExecutionCase()) {
        case CALL -> {
            if (!(result instanceof CallResult call)) {
                return null;
            }
            var values = Values.newBuilder();
            for (var value : call.outValues) {
                var scalar = scalarOf(value);
                if (scalar == null) {
                    return null;
                }
                values.addValues(scalar);
            }
            outcome.setCall(values);
        }
        case STATEMENT -> {
            // result sets are not kept, so only a statement that answered none has a result to keep
            if (!(result instanceof List<?> rows) || !rows.isEmpty()) {
                return null;
            }
            outcome.setCounts(UpdateCounts.getDefaultInstance());
        }
        case BATCH, BATCHUPDATE -> {
            if (!(result instanceof int[] counts)) {
                return null;
            }
            var builder = UpdateCounts.newBuilder();
            for (var count : counts) {
                builder.addCounts(count);
            }
            outcome.setCounts(builder);
        }
        case MIGRATION, IDEMPOTENCY -> {
            if (!(result instanceof Boolean flag)) {
                return null;
            }
            outcome.setFlag(flag);
        }
        case SCRIPT -> {
            var scalar = scalarOf(result);
            if (scalar == null) {
                return null;
            }
            outcome.setValue(scalar);
        }
        case BATCHED -> {
            var batched = txn.getBatched();
            if (!(result instanceof List<?> results) || results.size() != batched.getTransactionsCount()) {
                return null;
            }
            var builder = Outcomes.newBuilder();
            for (int i = 0; i < results.size(); i++) {
                var element = outcomeOf(batched.getTransactions(i), results.get(i));
                if (element == null) {
                    return null;
                }
                builder.addOutcomes(element);
            }
            outcome.setBatched(builder);
        }
        default -> {
            return null;
        }
        }
        return outcome.build();
    }

    private static Scalar scalarOf(Object value) {
        var scalar = Scalar.newBuilder();
        switch (value) {
        case null -> {
        }
        case Boolean b -> scalar.setBoolean(b);
        case Integer i -> scalar.setInteger(i);
        case Long l -> scalar.setBigint(l);
        case byte[] bytes -> scalar.setBinary(ByteString.copyFrom(bytes));
        case String s -> scalar.setText(s);
        default -> {
            return null;
        }
        }
        return scalar.build();
    }

    private static Object valueOf(Scalar scalar) {
        return switch (scalar.getValueCase()) {
            case BOOLEAN -> scalar.getBoolean();
            case INTEGER -> scalar.getInteger();
            case BIGINT -> scalar.getBigint();
            case BINARY -> scalar.getBinary().toByteArray();
            case TEXT -> scalar.getText();
            case VALUE_NOT_SET -> null;
        };
    }

    private record Decoded(Object result) {
    }

    record Recorded(ByteString key, ByteString digest, ULong height, ByteString note, byte[] outcome) {

        /**
         * @return the outcome for a later transaction carrying the key
         */
        RuntimeException refusal(Txn txn, ByteString content) {
            if (!digest.equals(digestOf(txn, content))) {
                return new IdempotencyKeyConflictException(new IdempotencyKey(key));
            }
            Decoded decoded = null;
            if (outcome != null) {
                try {
                    decoded = decode(txn, Outcome.parseFrom(outcome), height, note);
                } catch (InvalidProtocolBufferException e) {
                    throw new IllegalStateException("Unreadable outcome recorded for an idempotency key", e);
                }
            }
            return new AlreadyAppliedException(new IdempotencyKey(key), decoded != null,
                                               decoded == null ? null : decoded.result());
        }
    }
}
