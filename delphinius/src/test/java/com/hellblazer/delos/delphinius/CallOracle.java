/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.delphinius;

import org.joou.ULong;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Oracle where write ops are JDBC stored procedure calls
 *
 * @author hal.hildebrand
 */
public class CallOracle extends AbstractOracle {

    private final Connection      connection;
    private final Supplier<ULong> clock;

    public CallOracle(Connection connection) {
        this(connection, () -> ULong.valueOf(System.currentTimeMillis()));
    }

    public CallOracle(Connection connection, Supplier<ULong> clock) {
        super(connection);
        this.connection = connection;
        this.clock = clock;
    }

    @Override
    public CompletableFuture<Asserted> add(Assertion assertion) {
        var fs = new CompletableFuture<Asserted>();
        try {
            var timestamp = clock.get();
            var call = connection.prepareCall("call delphinius.addAssertion(?, ?, ?, ?, ?, ?, ?, ?, ?) ");
            call.setString(1, assertion.subject().namespace().name());
            call.setString(2, assertion.subject().name());
            call.setString(3, assertion.subject().relation().namespace().name());
            call.setString(4, assertion.subject().relation().name());
            call.setString(5, assertion.object().namespace().name());
            call.setString(6, assertion.object().name());
            call.setString(7, assertion.object().relation().namespace().name());
            call.setString(8, assertion.object().relation().name());
            call.setLong(9, timestamp.longValue());

            var added = call.executeUpdate() != 0;
            connection.commit();
            fs.complete(new Asserted(timestamp, added));
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
    }

    @Override
    public CompletableFuture<ULong> add(Namespace namespace) {
        var fs = new CompletableFuture<ULong>();
        try {
            var call = connection.prepareCall("call delphinius.addNamespace(?) ");
            call.setString(1, namespace.name());

            call.execute();
            connection.commit();
            fs.complete(clock.get());
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
    }

    @Override
    public CompletableFuture<ULong> add(Object object) {
        var fs = new CompletableFuture<ULong>();
        try {
            var call = connection.prepareCall("call delphinius.addObject(?, ?, ?, ?) ");
            call.setString(1, object.namespace().name());
            call.setString(2, object.name());
            call.setString(3, object.relation().namespace().name());
            call.setString(4, object.relation().name());

            call.execute();
            connection.commit();
            fs.complete(clock.get());
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
    }

    @Override
    public CompletableFuture<ULong> add(Relation relation) {
        var fs = new CompletableFuture<ULong>();
        try {
            var call = connection.prepareCall("call delphinius.addRelation(?, ?) ");
            call.setString(1, relation.namespace().name());
            call.setString(2, relation.name());

            call.execute();
            connection.commit();
            fs.complete(clock.get());
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
    }

    @Override
    public CompletableFuture<ULong> add(Subject subject) {
        var fs = new CompletableFuture<ULong>();
        try {
            var call = connection.prepareCall("call delphinius.addSubject(?, ?, ?, ?) ");
            call.setString(1, subject.namespace().name());
            call.setString(2, subject.name());
            call.setString(3, subject.relation().namespace().name());
            call.setString(4, subject.relation().name());

            call.execute();
            connection.commit();
            fs.complete(clock.get());
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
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
        var fs = new CompletableFuture<ULong>();
        try {
            var timestamp = clock.get();
            var call = connection.prepareCall("call delphinius.deleteAssertion(?, ?, ?, ?, ?, ?, ?, ?, ?) ");
            call.setString(1, assertion.subject().namespace().name());
            call.setString(2, assertion.subject().name());
            call.setString(3, assertion.subject().relation().namespace().name());
            call.setString(4, assertion.subject().relation().name());
            call.setString(5, assertion.object().namespace().name());
            call.setString(6, assertion.object().name());
            call.setString(7, assertion.object().relation().namespace().name());
            call.setString(8, assertion.object().relation().name());
            call.setLong(9, timestamp.longValue());

            call.execute();
            connection.commit();
            fs.complete(timestamp);
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
    }

    @Override
    public CompletableFuture<ULong> delete(Namespace namespace) {
        var fs = new CompletableFuture<ULong>();
        try {
            var call = connection.prepareCall("call delphinius.deleteNamespace(?, ?) ");
            call.setString(1, namespace.name());

            call.setLong(2, clock.get().longValue());

            call.execute();
            connection.commit();
            fs.complete(clock.get());
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
    }

    @Override
    public CompletableFuture<ULong> delete(Object object) {
        var fs = new CompletableFuture<ULong>();
        try {
            var call = connection.prepareCall("call delphinius.deleteObject(?, ?, ?, ?, ?) ");
            call.setString(1, object.namespace().name());
            call.setString(2, object.name());
            call.setString(3, object.relation().namespace().name());
            call.setString(4, object.relation().name());

            call.setLong(5, clock.get().longValue());

            call.execute();
            connection.commit();
            fs.complete(clock.get());
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
    }

    @Override
    public CompletableFuture<ULong> delete(Relation relation) {
        var fs = new CompletableFuture<ULong>();
        try {
            var call = connection.prepareCall("call delphinius.deleteRelation(?, ?, ?) ");
            call.setString(1, relation.namespace().name());
            call.setString(2, relation.name());

            call.setLong(3, clock.get().longValue());

            call.execute();
            connection.commit();
            fs.complete(clock.get());
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
    }

    @Override
    public CompletableFuture<ULong> delete(Subject subject) {
        var fs = new CompletableFuture<ULong>();
        try {
            var call = connection.prepareCall("call delphinius.deleteSubject(?, ?, ?, ?, ?) ");
            call.setString(1, subject.namespace().name());
            call.setString(2, subject.name());
            call.setString(3, subject.relation().namespace().name());
            call.setString(4, subject.relation().name());

            call.setLong(5, clock.get().longValue());

            call.execute();
            connection.commit();
            fs.complete(clock.get());
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
    }

    @Override
    public CompletableFuture<ULong> map(Object parent, Object child) {
        var fs = new CompletableFuture<ULong>();
        try {
            var call = connection.prepareCall("call delphinius.mapObject(?, ?, ?, ?, ?, ?, ?, ?, ?) ");
            call.setString(1, parent.namespace().name());
            call.setString(2, parent.name());
            call.setString(3, parent.relation().namespace().name());
            call.setString(4, parent.relation().name());
            call.setString(5, child.namespace().name());
            call.setString(6, child.name());
            call.setString(7, child.relation().namespace().name());
            call.setString(8, child.relation().name());

            call.setLong(9, clock.get().longValue());

            call.execute();
            connection.commit();
            fs.complete(clock.get());
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
    }

    @Override
    public CompletableFuture<ULong> map(Relation parent, Relation child) {
        var fs = new CompletableFuture<ULong>();
        try {
            var call = connection.prepareStatement("call delphinius.mapRelation(?, ?, ?, ?, ?)");
            call.setString(1, parent.namespace().name());
            call.setString(2, parent.name());
            call.setString(3, child.namespace().name());
            call.setString(4, child.name());

            call.setLong(5, clock.get().longValue());

            call.execute();
            connection.commit();
            fs.complete(clock.get());
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
    }

    @Override
    public CompletableFuture<ULong> map(Subject parent, Subject child) {
        var fs = new CompletableFuture<ULong>();
        try {
            var call = connection.prepareStatement(" call delphinius.mapSubject(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9) ");
            call.setString(1, parent.namespace().name());
            call.setString(2, parent.name());
            call.setString(3, parent.relation().namespace().name());
            call.setString(4, parent.relation().name());
            call.setString(5, child.namespace().name());
            call.setString(6, child.name());
            call.setString(7, child.relation().namespace().name());
            call.setString(8, child.relation().name());

            call.setLong(9, clock.get().longValue());

            call.execute();
            connection.commit();
            fs.complete(clock.get());
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
    }

    @Override
    public CompletableFuture<ULong> remove(Object parent, Object child) {
        var fs = new CompletableFuture<ULong>();
        try {
            var call = connection.prepareCall("call delphinius.removeObject(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9) ");
            call.setString(1, parent.namespace().name());
            call.setString(2, parent.name());
            call.setString(3, parent.relation().namespace().name());
            call.setString(4, parent.relation().name());
            call.setString(5, child.namespace().name());
            call.setString(6, child.name());
            call.setString(7, child.relation().namespace().name());
            call.setString(8, child.relation().name());

            call.setLong(9, clock.get().longValue());

            call.execute();
            connection.commit();
            fs.complete(clock.get());
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
    }

    @Override
    public CompletableFuture<ULong> remove(Relation parent, Relation child) {
        var fs = new CompletableFuture<ULong>();
        try {
            var call = connection.prepareCall("call delphinius.removeRelation(?, ?, ?, ?, ?) ");
            call.setString(1, parent.namespace().name());
            call.setString(2, parent.name());
            call.setString(3, child.namespace().name());
            call.setString(4, child.name());

            call.setLong(5, clock.get().longValue());

            call.execute();
            connection.commit();
            fs.complete(clock.get());
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
    }

    @Override
    public CompletableFuture<ULong> remove(Subject parent, Subject child) {
        var fs = new CompletableFuture<ULong>();
        try {
            var call = connection.prepareCall("call delphinius.removeSubject(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9) ");
            call.setString(1, parent.namespace().name());
            call.setString(2, parent.name());
            call.setString(3, parent.relation().namespace().name());
            call.setString(4, parent.relation().name());
            call.setString(5, child.namespace().name());
            call.setString(6, child.name());
            call.setString(7, child.relation().namespace().name());
            call.setString(8, child.relation().name());

            call.setLong(9, clock.get().longValue());

            call.execute();
            connection.commit();
            fs.complete(clock.get());
        } catch (Exception e) {
            fs.completeExceptionally(e);
        }
        return fs;
    }

}
