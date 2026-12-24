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
import com.hellblazer.delos.state.IdempotencyKey;
import com.hellblazer.delos.state.Mutator;
import com.hellblazer.delos.state.proto.Call;
import org.joou.ULong;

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
 *
 * @author hal.hildebrand
 */
public class ShardedOracle extends AbstractOracle {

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
        return add(assertion, clock.get(), IdempotencyKey.random());
    }

    @Override
    public CompletableFuture<ULong> add(Namespace namespace) {
        return write(addCall(namespace), IdempotencyKey.random());
    }

    @Override
    public CompletableFuture<ULong> add(Object object) {
        return write(addCall(object), IdempotencyKey.random());
    }

    @Override
    public CompletableFuture<ULong> add(Relation relation) {
        return write(addCall(relation), IdempotencyKey.random());
    }

    @Override
    public CompletableFuture<ULong> add(Subject subject) {
        return write(addCall(subject), IdempotencyKey.random());
    }

    public CompletableFuture<Asserted> add(Assertion assertion, int retries) {
        var timestamp = clock.get();
        var key = IdempotencyKey.random();
        return retryNesting(() -> add(assertion, timestamp, key), retries);
    }

    public CompletableFuture<ULong> add(Namespace namespace, int retries) {
        return write(addCall(namespace), retries);
    }

    public CompletableFuture<ULong> add(Object object, int retries) {
        return write(addCall(object), retries);
    }

    public CompletableFuture<ULong> add(Relation relation, int retries) {
        return write(addCall(relation), retries);
    }

    public CompletableFuture<ULong> add(Subject subject, int retries) {
        return write(addCall(subject), retries);
    }

    @Override
    public boolean check(Assertion assertion, ULong valid) throws SQLException {
        // Cannot query the future
        if (valid.compareTo(clock.get()) > 0) {
            return false;
        }
        // Use temporal check at the specified timestamp
        return checkAt(assertion, valid.longValue());
    }

    @Override
    public CompletableFuture<ULong> delete(Assertion assertion) {
        return delete(assertion, clock.get(), IdempotencyKey.random());
    }

    @Override
    public CompletableFuture<ULong> delete(Namespace namespace) {
        return write(deleteCall(namespace), IdempotencyKey.random());
    }

    @Override
    public CompletableFuture<ULong> delete(Object object) {
        return write(deleteCall(object), IdempotencyKey.random());
    }

    @Override
    public CompletableFuture<ULong> delete(Relation relation) {
        return write(deleteCall(relation), IdempotencyKey.random());
    }

    @Override
    public CompletableFuture<ULong> delete(Subject subject) {
        return write(deleteCall(subject), IdempotencyKey.random());
    }

    public CompletableFuture<ULong> delete(Assertion assertion, int retries) {
        var timestamp = clock.get();
        var key = IdempotencyKey.random();
        return retryNesting(() -> delete(assertion, timestamp, key), retries);
    }

    public CompletableFuture<ULong> delete(Namespace namespace, int retries) {
        return write(deleteCall(namespace), retries);
    }

    public CompletableFuture<ULong> delete(Object object, int retries) {
        return write(deleteCall(object), retries);
    }

    public CompletableFuture<ULong> delete(Relation relation, int retries) {
        return write(deleteCall(relation), retries);
    }

    public CompletableFuture<ULong> delete(Subject subject, int retries) {
        return write(deleteCall(subject), retries);
    }

    @Override
    public CompletableFuture<ULong> map(Object parent, Object child) {
        return write(mapCall(parent, child), IdempotencyKey.random());
    }

    @Override
    public CompletableFuture<ULong> map(Relation parent, Relation child) {
        return write(mapCall(parent, child), IdempotencyKey.random());
    }

    @Override
    public CompletableFuture<ULong> map(Subject parent, Subject child) {
        return write(mapCall(parent, child), IdempotencyKey.random());
    }

    public CompletableFuture<ULong> map(Object parent, Object child, int retries) {
        return write(mapCall(parent, child), retries);
    }

    public CompletableFuture<ULong> map(Relation parent, Relation child, int retries) {
        return write(mapCall(parent, child), retries);
    }

    public CompletableFuture<ULong> map(Subject parent, Subject child, int retries) {
        return write(mapCall(parent, child), retries);
    }

    @Override
    public CompletableFuture<ULong> remove(Object parent, Object child) {
        return write(removeCall(parent, child), IdempotencyKey.random());
    }

    @Override
    public CompletableFuture<ULong> remove(Relation parent, Relation child) {
        return write(removeCall(parent, child), IdempotencyKey.random());
    }

    @Override
    public CompletableFuture<ULong> remove(Subject parent, Subject child) {
        return write(removeCall(parent, child), IdempotencyKey.random());
    }

    public CompletableFuture<ULong> remove(Object parent, Object child, int retries) {
        return write(removeCall(parent, child), retries);
    }

    public CompletableFuture<ULong> remove(Relation parent, Relation child, int retries) {
        return write(removeCall(parent, child), retries);
    }

    public CompletableFuture<ULong> remove(Subject parent, Subject child, int retries) {
        return write(removeCall(parent, child), retries);
    }

    private CompletableFuture<Asserted> add(Assertion assertion, ULong timestamp, IdempotencyKey key) {
        var call = mutator.call("? = call delphinius.addAssertion(?, ?, ?, ?, ?, ?, ?, ?, ?) ",
                                Collections.singletonList(JDBCType.BOOLEAN), assertion.subject().namespace().name(),
                                assertion.subject().name(), assertion.subject().relation().namespace().name(),
                                assertion.subject().relation().name(), assertion.object().namespace().name(),
                                assertion.object().name(), assertion.object().relation().namespace().name(),
                                assertion.object().relation().name(), timestamp.longValue());
        try {
            return mutator.execute(call, timeout, key)
                          .thenApply(r -> new Asserted(timestamp, (Boolean) r.outValues.getFirst()));
        } catch (InvalidTransaction e) {
            return CompletableFuture.failedFuture(e);
        }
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
        return mutator.call("call delphinius.deleteNamespace(?) ", namespace.name());
    }

    private Call deleteCall(Object object) {
        return mutator.call("call delphinius.deleteObject(?, ?, ?, ?) ", object.namespace().name(), object.name(),
                            object.relation().namespace().name(), object.relation().name());
    }

    private Call deleteCall(Relation relation) {
        return mutator.call("call delphinius.deleteRelation(?, ?) ", relation.namespace().name(), relation.name());
    }

    private Call deleteCall(Subject subject) {
        return mutator.call("call delphinius.deleteSubject(?, ?, ?, ?) ", subject.namespace().name(),
                            subject.name(), subject.relation().namespace().name(), subject.relation().name());
    }

    private Call mapCall(Object parent, Object child) {
        return mutator.call("call delphinius.mapObject(?, ?, ?, ?, ?, ?, ?, ?) ", parent.namespace().name(),
                            parent.name(), parent.relation().namespace().name(), parent.relation().name(),
                            child.namespace().name(), child.name(), child.relation().namespace().name(),
                            child.relation().name());
    }

    private Call mapCall(Relation parent, Relation child) {
        return mutator.call("call delphinius.mapRelation(?, ?, ?, ?)", parent.namespace().name(), parent.name(),
                            child.namespace().name(), child.name());
    }

    private Call mapCall(Subject parent, Subject child) {
        return mutator.call("call delphinius.mapSubject(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8) ",
                            parent.namespace().name(), parent.name(), parent.relation().namespace().name(),
                            parent.relation().name(), child.namespace().name(), child.name(),
                            child.relation().namespace().name(), child.relation().name());
    }

    private Call removeCall(Object parent, Object child) {
        return mutator.call("call delphinius.removeObject(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8) ",
                            parent.namespace().name(), parent.name(), parent.relation().namespace().name(),
                            parent.relation().name(), child.namespace().name(), child.name(),
                            child.relation().namespace().name(), child.relation().name());
    }

    private Call removeCall(Relation parent, Relation child) {
        return mutator.call("call delphinius.removeRelation(?, ?, ?, ?) ", parent.namespace().name(), parent.name(),
                            child.namespace().name(), child.name());
    }

    private Call removeCall(Subject parent, Subject child) {
        return mutator.call("call delphinius.removeSubject(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8) ",
                            parent.namespace().name(), parent.name(), parent.relation().namespace().name(),
                            parent.relation().name(), child.namespace().name(), child.name(),
                            child.relation().namespace().name(), child.relation().name());
    }

    private CompletableFuture<ULong> delete(Assertion assertion, ULong timestamp, IdempotencyKey key) {
        var call = mutator.call("call delphinius.deleteAssertion(?, ?, ?, ?, ?, ?, ?, ?, ?) ",
                                assertion.subject().namespace().name(), assertion.subject().name(),
                                assertion.subject().relation().namespace().name(),
                                assertion.subject().relation().name(), assertion.object().namespace().name(),
                                assertion.object().name(), assertion.object().relation().namespace().name(),
                                assertion.object().relation().name(), timestamp.longValue());
        try {
            return mutator.execute(call, timeout, key).thenApply(r -> timestamp);
        } catch (InvalidTransaction e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    // One logical write, under one key however often it is submitted
    private CompletableFuture<ULong> write(Call call, IdempotencyKey key) {
        try {
            return mutator.execute(call, timeout, key).thenApply(r -> clock.get());
        } catch (InvalidTransaction e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private CompletableFuture<ULong> write(Call call, int retries) {
        var key = IdempotencyKey.random();
        return retryNesting(() -> write(call, key), retries);
    }

}
