/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model.delphinius;

import com.hellblazer.delos.choam.support.InvalidTransaction;
import com.hellblazer.delos.delphinius.AbstractOracle;
import com.hellblazer.delos.delphinius.FutureCheckRefusedException;
import com.hellblazer.delos.state.IdempotencyKey;
import com.hellblazer.delos.state.IdempotencyKeyConflictException;
import com.hellblazer.delos.state.Mutator;
import com.hellblazer.delos.state.SqlStateMachine.CallResult;
import com.hellblazer.delos.state.proto.Call;
import org.joou.ULong;

import java.util.concurrent.CompletionException;
import java.util.function.Function;
import javax.sql.DataSource;
import java.sql.JDBCType;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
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
 * {@link com.hellblazer.delos.state.IdempotencyKeyConflictException}.
 * <p>
 * The time of a write is the height of the block that applied it, which is what it returns and what it writes, so the
 * clock has to be the height of the last block whose transactions have all been executed here. What was true at a
 * height the clock has come to stays true of it. A write completes while its block is still being executed, so a check for the
 * time that a write of this oracle returned waits for the end of that block, at most for the timeout.
 *
 * @author hal.hildebrand
 */
public class ShardedOracle extends AbstractOracle {

    // The time of a write: the height of the block that applies it, read where it is applied
    private static final String TIME = "(SELECT height FROM delos_internal.current)";

    private final Mutator         mutator;
    private final Duration        timeout;
    private final Supplier<ULong> clock;
    // The highest block that applied a write of this oracle: it has been executed here, or is being executed
    private final AtomicLong      written = new AtomicLong();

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
        return write(addCall(assertion), key, r -> new Asserted(appliedAt(r), (Boolean) r.outValues.getFirst()));
    }

    public CompletableFuture<Asserted> add(Assertion assertion, int retries) {
        return add(assertion, retries, IdempotencyKey.random());
    }

    public CompletableFuture<Asserted> add(Assertion assertion, int retries, IdempotencyKey key) {
        return retrying(() -> add(assertion, key), retries);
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
        var now = valid.longValue() <= written.get() ? await(valid) : clock.get();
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
        return write(deleteCall(assertion), key);
    }

    public CompletableFuture<ULong> delete(Assertion assertion, int retries) {
        return delete(assertion, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> delete(Assertion assertion, int retries, IdempotencyKey key) {
        return retrying(() -> delete(assertion, key), retries);
    }

    @Override
    public CompletableFuture<ULong> delete(Namespace namespace) {
        return delete(namespace, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> delete(Namespace namespace, IdempotencyKey key) {
        return write(deleteCall(namespace), key);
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
        return write(deleteCall(object), key);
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
        return write(deleteCall(relation), key);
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
        return write(deleteCall(subject), key);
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
        return write(mapCall(parent, child), key);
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
        return write(mapCall(parent, child), key);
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
        return write(mapCall(parent, child), key);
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
        return write(removeCall(parent, child), key);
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
        return write(removeCall(parent, child), key);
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
        return write(removeCall(parent, child), key);
    }

    public CompletableFuture<ULong> remove(Subject parent, Subject child, int retries) {
        return remove(parent, child, retries, IdempotencyKey.random());
    }

    public CompletableFuture<ULong> remove(Subject parent, Subject child, int retries, IdempotencyKey key) {
        return retrying(() -> remove(parent, child, key), retries);
    }

    // One logical write, under one key however often it is submitted. A repeat is answered as the first application was
    private CompletableFuture<ULong> write(Call call, IdempotencyKey key) {
        return write(call, key, this::appliedAt);
    }

    private <T> CompletableFuture<T> write(Call call, IdempotencyKey key, Function<CallResult, T> answer) {
        try {
            return mutator.execute(call, timeout, key).thenApply(answer);
        } catch (InvalidTransaction e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private ULong appliedAt(CallResult result) {
        if (result == null) {
            return clock.get(); // the state machine swallowed an H2 error
        }
        written.accumulateAndGet(result.height.longValue(), Math::max);
        return result.height;
    }

    // The time once it has come to the one given, or that after the timeout
    private ULong await(ULong time) {
        var deadline = System.nanoTime() + timeout.toNanos();
        var now = clock.get();
        while (time.compareTo(now) > 0 && System.nanoTime() - deadline < 0) {
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return clock.get();
            }
            now = clock.get();
        }
        return now;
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

    private Call addCall(Assertion assertion) {
        return mutator.call("? = call delphinius.addAssertion(?, ?, ?, ?, ?, ?, ?, ?, " + TIME + ")",
                            Collections.singletonList(JDBCType.BOOLEAN), assertion.subject().namespace().name(),
                            assertion.subject().name(), assertion.subject().relation().namespace().name(),
                            assertion.subject().relation().name(), assertion.object().namespace().name(),
                            assertion.object().name(), assertion.object().relation().namespace().name(),
                            assertion.object().relation().name());
    }

    private Call deleteCall(Assertion assertion) {
        return mutator.call("call delphinius.deleteAssertion(?, ?, ?, ?, ?, ?, ?, ?, " + TIME + ")",
                            assertion.subject().namespace().name(), assertion.subject().name(),
                            assertion.subject().relation().namespace().name(), assertion.subject().relation().name(),
                            assertion.object().namespace().name(), assertion.object().name(),
                            assertion.object().relation().namespace().name(), assertion.object().relation().name());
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

    private Call deleteCall(Namespace namespace) {
        return mutator.call("call delphinius.deleteNamespace(?, " + TIME + ")", namespace.name());
    }

    private Call deleteCall(Object object) {
        return mutator.call("call delphinius.deleteObject(?, ?, ?, ?, " + TIME + ")", object.namespace().name(),
                            object.name(), object.relation().namespace().name(), object.relation().name());
    }

    private Call deleteCall(Relation relation) {
        return mutator.call("call delphinius.deleteRelation(?, ?, " + TIME + ")", relation.namespace().name(),
                            relation.name());
    }

    private Call deleteCall(Subject subject) {
        return mutator.call("call delphinius.deleteSubject(?, ?, ?, ?, " + TIME + ")", subject.namespace().name(),
                            subject.name(), subject.relation().namespace().name(), subject.relation().name());
    }

    private Call mapCall(Object parent, Object child) {
        return mutator.call("call delphinius.mapObject(?, ?, ?, ?, ?, ?, ?, ?, " + TIME + ")",
                            parent.namespace().name(), parent.name(), parent.relation().namespace().name(),
                            parent.relation().name(),
                            child.namespace().name(), child.name(), child.relation().namespace().name(),
                            child.relation().name());
    }

    private Call mapCall(Relation parent, Relation child) {
        return mutator.call("call delphinius.mapRelation(?, ?, ?, ?, " + TIME + ")", parent.namespace().name(),
                            parent.name(),
                            child.namespace().name(), child.name());
    }

    private Call mapCall(Subject parent, Subject child) {
        return mutator.call("call delphinius.mapSubject(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, " + TIME + ")",
                            parent.namespace().name(), parent.name(), parent.relation().namespace().name(),
                            parent.relation().name(), child.namespace().name(), child.name(),
                            child.relation().namespace().name(), child.relation().name());
    }

    private Call removeCall(Object parent, Object child) {
        return mutator.call("call delphinius.removeObject(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, " + TIME + ")",
                            parent.namespace().name(), parent.name(), parent.relation().namespace().name(),
                            parent.relation().name(), child.namespace().name(), child.name(),
                            child.relation().namespace().name(), child.relation().name());
    }

    private Call removeCall(Relation parent, Relation child) {
        return mutator.call("call delphinius.removeRelation(?, ?, ?, ?, " + TIME + ")", parent.namespace().name(),
                            parent.name(),
                            child.namespace().name(), child.name());
    }

    private Call removeCall(Subject parent, Subject child) {
        return mutator.call("call delphinius.removeSubject(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, " + TIME + ")",
                            parent.namespace().name(), parent.name(), parent.relation().namespace().name(),
                            parent.relation().name(), child.namespace().name(), child.name(),
                            child.relation().namespace().name(), child.relation().name());
    }
}
