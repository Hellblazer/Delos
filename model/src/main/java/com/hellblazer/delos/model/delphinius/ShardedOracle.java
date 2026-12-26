/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model.delphinius;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.choam.support.InvalidTransaction;
import com.hellblazer.delos.delphinius.AbstractOracle;
import com.hellblazer.delos.delphinius.FutureCheckRefusedException;
import com.hellblazer.delos.state.IdempotencyKey;
import com.hellblazer.delos.state.IdempotencyKeyConflictException;
import com.hellblazer.delos.state.Mutator;
import com.hellblazer.delos.state.SqlStateMachine.CallResult;
import com.hellblazer.delos.state.proto.Call;
import org.joou.ULong;

import java.nio.ByteBuffer;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import javax.sql.DataSource;
import java.sql.JDBCType;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static com.hellblazer.delos.choam.Session.retryNesting;

/**
 * Oracle where write ops are JDBC stored procedure calls operating on the shared sql state.
 * Thread-safe: uses connection pool for concurrent read operations.
 * <p>
 * Each write operation has one {@link IdempotencyKey}, carried by every attempt at it, so that it is applied at most once
 * while the replicated state has idempotency keys enabled.
 * <p>
 * The methods that take no key generate one for that call: it covers the retries made inside the call, the Mutator's and
 * those of the <code>(x, retries)</code> methods, and calling again is a new write. The methods that take a key cover
 * the caller's own repeats as well, for as long as the key is remembered. A repeat is answered as the first application
 * was, and a different write under the key fails with
 * {@link com.hellblazer.delos.state.IdempotencyKeyConflictException}. A write returns the height of the block that
 * applied it, and adding or deleting an assertion the time it wrote, so the clock has to count block heights.
 * <p>
 * A write that maps, removes or deletes records the time at which it was submitted, after which a check for an earlier
 * time may be refused. It is applied later than that: a check for a time between the two can still be answered, by the
 * mappings as they are after it.
 *
 * @author hal.hildebrand
 */
public class ShardedOracle extends AbstractOracle {

    private static final ULong NO_TIME = ULong.valueOf(0);

    private final Mutator         mutator;
    private final Duration        timeout;
    private final Supplier<ULong> clock;

    /**
     * Thread-safe constructor using connection pool.
     * JOOQ manages connection lifecycle per operation via DataSource.
     */
    public ShardedOracle(DataSource connectionPool, Mutator mutator, Duration timeout, Supplier<ULong> clock) {
        super(connectionPool);
        this.mutator = mutator;
        this.timeout = timeout;
        this.clock = clock;
    }

    @Override
    public CompletableFuture<Asserted> add(Assertion assertion) {
        return add(assertion, IdempotencyKey.random());
    }

    public CompletableFuture<Asserted> add(Assertion assertion, IdempotencyKey key) {
        return add(assertion, clock.get(), key);
    }

    public CompletableFuture<Asserted> add(Assertion assertion, int retries) {
        return add(assertion, retries, IdempotencyKey.random());
    }

    public CompletableFuture<Asserted> add(Assertion assertion, int retries, IdempotencyKey key) {
        var timestamp = clock.get();
        return retrying(() -> add(assertion, timestamp, key), retries);
    }

    @Override
    public CompletableFuture<ULong> add(Namespace namespace) {
        return add(namespace, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> add(Namespace namespace, IdempotencyKey key) {
        return write(addCall(namespace), key);
    }

    public CompletableFuture<ULong> add(Namespace namespace, int retries) {
        return add(namespace, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> add(Namespace namespace, int retries, IdempotencyKey key) {
        return retrying(() -> add(namespace, key), retries);
    }

    @Override
    public CompletableFuture<ULong> add(Object object) {
        return add(object, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> add(Object object, IdempotencyKey key) {
        return write(addCall(object), key);
    }

    public CompletableFuture<ULong> add(Object object, int retries) {
        return add(object, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> add(Object object, int retries, IdempotencyKey key) {
        return retrying(() -> add(object, key), retries);
    }

    @Override
    public CompletableFuture<ULong> add(Relation relation) {
        return add(relation, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> add(Relation relation, IdempotencyKey key) {
        return write(addCall(relation), key);
    }

    public CompletableFuture<ULong> add(Relation relation, int retries) {
        return add(relation, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> add(Relation relation, int retries, IdempotencyKey key) {
        return retrying(() -> add(relation, key), retries);
    }

    @Override
    public CompletableFuture<ULong> add(Subject subject) {
        return add(subject, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> add(Subject subject, IdempotencyKey key) {
        return write(addCall(subject), key);
    }

    public CompletableFuture<ULong> add(Subject subject, int retries) {
        return add(subject, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> add(Subject subject, int retries, IdempotencyKey key) {
        return retrying(() -> add(subject, key), retries);
    }

    @Override
    public boolean check(Assertion assertion, ULong valid) throws SQLException {
        var now = clock.get();
        if (valid.compareTo(now) > 0) {
            throw new FutureCheckRefusedException(valid, now);
        }
        // Use temporal check at the specified timestamp
        return checkAt(assertion, valid.longValue());
    }

    @Override
    public CompletableFuture<ULong> delete(Assertion assertion) {
        return delete(assertion, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> delete(Assertion assertion, IdempotencyKey key) {
        return delete(assertion, clock.get(), key);
    }

    public CompletableFuture<ULong> delete(Assertion assertion, int retries) {
        return delete(assertion, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> delete(Assertion assertion, int retries, IdempotencyKey key) {
        var timestamp = clock.get();
        return retrying(() -> delete(assertion, timestamp, key), retries);
    }

    @Override
    public CompletableFuture<ULong> delete(Namespace namespace) {
        return delete(namespace, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> delete(Namespace namespace, IdempotencyKey key) {
        return write(time -> deleteCall(namespace, time), key);
    }

    public CompletableFuture<ULong> delete(Namespace namespace, int retries) {
        return delete(namespace, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> delete(Namespace namespace, int retries, IdempotencyKey key) {
        return retrying(() -> delete(namespace, key), retries);
    }

    @Override
    public CompletableFuture<ULong> delete(Object object) {
        return delete(object, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> delete(Object object, IdempotencyKey key) {
        return write(time -> deleteCall(object, time), key);
    }

    public CompletableFuture<ULong> delete(Object object, int retries) {
        return delete(object, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> delete(Object object, int retries, IdempotencyKey key) {
        return retrying(() -> delete(object, key), retries);
    }

    @Override
    public CompletableFuture<ULong> delete(Relation relation) {
        return delete(relation, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> delete(Relation relation, IdempotencyKey key) {
        return write(time -> deleteCall(relation, time), key);
    }

    public CompletableFuture<ULong> delete(Relation relation, int retries) {
        return delete(relation, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> delete(Relation relation, int retries, IdempotencyKey key) {
        return retrying(() -> delete(relation, key), retries);
    }

    @Override
    public CompletableFuture<ULong> delete(Subject subject) {
        return delete(subject, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> delete(Subject subject, IdempotencyKey key) {
        return write(time -> deleteCall(subject, time), key);
    }

    public CompletableFuture<ULong> delete(Subject subject, int retries) {
        return delete(subject, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> delete(Subject subject, int retries, IdempotencyKey key) {
        return retrying(() -> delete(subject, key), retries);
    }

    @Override
    public CompletableFuture<ULong> map(Object parent, Object child) {
        return map(parent, child, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> map(Object parent, Object child, IdempotencyKey key) {
        return write(time -> mapCall(parent, child, time), key);
    }

    public CompletableFuture<ULong> map(Object parent, Object child, int retries) {
        return map(parent, child, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> map(Object parent, Object child, int retries, IdempotencyKey key) {
        return retrying(() -> map(parent, child, key), retries);
    }

    @Override
    public CompletableFuture<ULong> map(Relation parent, Relation child) {
        return map(parent, child, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> map(Relation parent, Relation child, IdempotencyKey key) {
        return write(time -> mapCall(parent, child, time), key);
    }

    public CompletableFuture<ULong> map(Relation parent, Relation child, int retries) {
        return map(parent, child, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> map(Relation parent, Relation child, int retries, IdempotencyKey key) {
        return retrying(() -> map(parent, child, key), retries);
    }

    @Override
    public CompletableFuture<ULong> map(Subject parent, Subject child) {
        return map(parent, child, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> map(Subject parent, Subject child, IdempotencyKey key) {
        return write(time -> mapCall(parent, child, time), key);
    }

    public CompletableFuture<ULong> map(Subject parent, Subject child, int retries) {
        return map(parent, child, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> map(Subject parent, Subject child, int retries, IdempotencyKey key) {
        return retrying(() -> map(parent, child, key), retries);
    }

    @Override
    public CompletableFuture<ULong> remove(Object parent, Object child) {
        return remove(parent, child, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> remove(Object parent, Object child, IdempotencyKey key) {
        return write(time -> removeCall(parent, child, time), key);
    }

    public CompletableFuture<ULong> remove(Object parent, Object child, int retries) {
        return remove(parent, child, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> remove(Object parent, Object child, int retries, IdempotencyKey key) {
        return retrying(() -> remove(parent, child, key), retries);
    }

    @Override
    public CompletableFuture<ULong> remove(Relation parent, Relation child) {
        return remove(parent, child, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> remove(Relation parent, Relation child, IdempotencyKey key) {
        return write(time -> removeCall(parent, child, time), key);
    }

    public CompletableFuture<ULong> remove(Relation parent, Relation child, int retries) {
        return remove(parent, child, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> remove(Relation parent, Relation child, int retries, IdempotencyKey key) {
        return retrying(() -> remove(parent, child, key), retries);
    }

    @Override
    public CompletableFuture<ULong> remove(Subject parent, Subject child) {
        return remove(parent, child, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> remove(Subject parent, Subject child, IdempotencyKey key) {
        return write(time -> removeCall(parent, child, time), key);
    }

    public CompletableFuture<ULong> remove(Subject parent, Subject child, int retries) {
        return remove(parent, child, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> remove(Subject parent, Subject child, int retries, IdempotencyKey key) {
        return retrying(() -> remove(parent, child, key), retries);
    }

    private CompletableFuture<Asserted> add(Assertion assertion, ULong timestamp, IdempotencyKey key) {
        try {
            return mutator.execute(addCall(assertion, timestamp), addCall(assertion, NO_TIME), note(timestamp), timeout,
                                   key)
                          .thenApply(r -> new Asserted(noted(r, timestamp), (Boolean) r.outValues.getFirst()));
        } catch (InvalidTransaction e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private CompletableFuture<ULong> delete(Assertion assertion, ULong timestamp, IdempotencyKey key) {
        try {
            return mutator.execute(deleteCall(assertion, timestamp), deleteCall(assertion, NO_TIME), note(timestamp),
                                   timeout, key)
                          .thenApply(r -> noted(r, timestamp));
        } catch (InvalidTransaction e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    // One logical write, under one key however often it is submitted
    private CompletableFuture<ULong> write(Call call, IdempotencyKey key) {
        try {
            return mutator.execute(call, timeout, key).thenApply(this::appliedAt);
        } catch (InvalidTransaction e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    // As write, for a write that records when it is done. The time is that of the submission, and is not part of which
    // write it is, so that a repeat under the key is the same write
    private CompletableFuture<ULong> write(Function<ULong, Call> call, IdempotencyKey key) {
        try {
            return mutator.execute(call.apply(clock.get()), call.apply(NO_TIME), ByteString.EMPTY, timeout, key)
                          .thenApply(this::appliedAt);
        } catch (InvalidTransaction e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    // The height that applied the write. There is no result where the state machine swallowed an H2 error
    private ULong appliedAt(CallResult result) {
        return result == null ? clock.get() : result.height;
    }

    // The time written by the attempt that was applied
    private static ULong noted(CallResult result, ULong mine) {
        return result == null || result.note.isEmpty() ? mine : ULong.valueOf(
        result.note.asReadOnlyByteBuffer().getLong());
    }

    private static ByteString note(ULong timestamp) {
        return ByteString.copyFrom(ByteBuffer.allocate(Long.BYTES).putLong(timestamp.longValue()).array());
    }

    // As Session.retryNesting, but a key that names another write will do so at every attempt
    private static <T> CompletableFuture<T> retrying(Supplier<CompletableFuture<T>> attempt, int retries) {
        return retryNesting(() -> attempt.get().handle((result, failure) -> {
            if (failure == null) {
                return CompletableFuture.completedFuture(result);
            }
            var cause = failure instanceof CompletionException ? failure.getCause() : failure;
            if (cause instanceof IdempotencyKeyConflictException conflict) {
                return CompletableFuture.<T>failedFuture(conflict);
            }
            throw failure instanceof CompletionException completion ? completion : new CompletionException(failure);
        }), retries).thenCompose(Function.identity());
    }

    private Call addCall(Assertion assertion, ULong timestamp) {
        return mutator.call("? = call delphinius.addAssertion(?, ?, ?, ?, ?, ?, ?, ?, ?) ",
                            Collections.singletonList(JDBCType.BOOLEAN), assertion.subject().namespace().name(),
                            assertion.subject().name(), assertion.subject().relation().namespace().name(),
                            assertion.subject().relation().name(), assertion.object().namespace().name(),
                            assertion.object().name(), assertion.object().relation().namespace().name(),
                            assertion.object().relation().name(), timestamp.longValue());
    }

    private Call deleteCall(Assertion assertion, ULong timestamp) {
        return mutator.call("call delphinius.deleteAssertion(?, ?, ?, ?, ?, ?, ?, ?, ?) ",
                            assertion.subject().namespace().name(), assertion.subject().name(),
                            assertion.subject().relation().namespace().name(), assertion.subject().relation().name(),
                            assertion.object().namespace().name(), assertion.object().name(),
                            assertion.object().relation().namespace().name(), assertion.object().relation().name(),
                            timestamp.longValue());
    }

    private Call addCall(Namespace namespace) {
        return mutator.call("call delphinius.addNamespace(?) ", namespace.name());
    }

    private Call addCall(Object object) {
        return mutator.call("call delphinius.addObject(?, ?, ?, ?) ", object.namespace().name(), object.name(),
                            object.relation().namespace().name(), object.relation().name());
    }

    private Call addCall(Relation relation) {
        return mutator.call("call delphinius.addRelation(?, ?) ", relation.namespace().name(), relation.name());
    }

    private Call addCall(Subject subject) {
        return mutator.call("call delphinius.addSubject(?, ?, ?, ?) ", subject.namespace().name(), subject.name(),
                            subject.relation().namespace().name(), subject.relation().name());
    }

    private Call deleteCall(Namespace namespace, ULong time) {
        return mutator.call("call delphinius.deleteNamespace(?, ?) ", namespace.name(), time.longValue());
    }

    private Call deleteCall(Object object, ULong time) {
        return mutator.call("call delphinius.deleteObject(?, ?, ?, ?, ?) ", object.namespace().name(), object.name(),
                            object.relation().namespace().name(), object.relation().name(), time.longValue());
    }

    private Call deleteCall(Relation relation, ULong time) {
        return mutator.call("call delphinius.deleteRelation(?, ?, ?) ", relation.namespace().name(), relation.name(),
                            time.longValue());
    }

    private Call deleteCall(Subject subject, ULong time) {
        return mutator.call("call delphinius.deleteSubject(?, ?, ?, ?, ?) ", subject.namespace().name(),
                            subject.name(), subject.relation().namespace().name(), subject.relation().name(),
                            time.longValue());
    }

    private Call mapCall(Object parent, Object child, ULong time) {
        return mutator.call("call delphinius.mapObject(?, ?, ?, ?, ?, ?, ?, ?, ?) ", parent.namespace().name(),
                            parent.name(), parent.relation().namespace().name(), parent.relation().name(),
                            child.namespace().name(), child.name(), child.relation().namespace().name(),
                            child.relation().name(), time.longValue());
    }

    private Call mapCall(Relation parent, Relation child, ULong time) {
        return mutator.call("call delphinius.mapRelation(?, ?, ?, ?, ?)", parent.namespace().name(), parent.name(),
                            child.namespace().name(), child.name(), time.longValue());
    }

    private Call mapCall(Subject parent, Subject child, ULong time) {
        return mutator.call("call delphinius.mapSubject(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9) ",
                            parent.namespace().name(), parent.name(), parent.relation().namespace().name(),
                            parent.relation().name(), child.namespace().name(), child.name(),
                            child.relation().namespace().name(), child.relation().name(), time.longValue());
    }

    private Call removeCall(Object parent, Object child, ULong time) {
        return mutator.call("call delphinius.removeObject(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9) ",
                            parent.namespace().name(), parent.name(), parent.relation().namespace().name(),
                            parent.relation().name(), child.namespace().name(), child.name(),
                            child.relation().namespace().name(), child.relation().name(), time.longValue());
    }

    private Call removeCall(Relation parent, Relation child, ULong time) {
        return mutator.call("call delphinius.removeRelation(?, ?, ?, ?, ?) ", parent.namespace().name(), parent.name(),
                            child.namespace().name(), child.name(), time.longValue());
    }

    private Call removeCall(Subject parent, Subject child, ULong time) {
        return mutator.call("call delphinius.removeSubject(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9) ",
                            parent.namespace().name(), parent.name(), parent.relation().namespace().name(),
                            parent.relation().name(), child.namespace().name(), child.name(),
                            child.relation().namespace().name(), child.relation().name(), time.longValue());
    }
}
