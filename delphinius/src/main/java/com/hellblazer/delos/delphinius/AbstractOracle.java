/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.delphinius;

import com.hellblazer.delos.delphinius.schema.tables.Edge;
import org.jooq.*;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static com.hellblazer.delos.delphinius.schema.tables.Assertion.ASSERTION;
import static com.hellblazer.delos.delphinius.schema.tables.Edge.EDGE;
import static com.hellblazer.delos.delphinius.schema.tables.HistoryChange.HISTORY_CHANGE;
import static com.hellblazer.delos.delphinius.schema.tables.Namespace.NAMESPACE;
import static com.hellblazer.delos.delphinius.schema.tables.Object.OBJECT;
import static com.hellblazer.delos.delphinius.schema.tables.Relation.RELATION;
import static com.hellblazer.delos.delphinius.schema.tables.Subject.SUBJECT;

/**
 * An Access Control Oracle
 *
 * @author hal.hildebrand
 */
abstract public class AbstractOracle implements Oracle {

    protected static final Edge                   A          = EDGE.as("A");
    protected static final Edge                   B          = EDGE.as("B");
    protected static final Field<Long>            cChild     = DSL.field(DSL.name("CANDIDATES", "CHILD"), Long.class);
    protected static final Field<Long>            cParent    = DSL.field(DSL.name("CANDIDATES", "PARENT"), Long.class);
    protected static final Edge                   E          = EDGE.as("E");
    protected static final Logger                 log        = LoggerFactory.getLogger(AbstractOracle.class);
    protected static final Field<Long>            sChild     = DSL.field(DSL.name("SUSPECT", "CHILD"), Long.class);
    protected static final Field<Long>            sParent    = DSL.field(DSL.name("SUSPECT", "PARENT"), Long.class);
    protected static final Name                   suspect    = DSL.name("SUSPECT");
    private final          DSLContext             dslCtx;

    public AbstractOracle(Connection connection) {
        this(DSL.using(connection, SQLDialect.H2));
    }

    /**
     * Thread-safe constructor using connection pool. JOOQ manages connection lifecycle per operation.
     */
    public AbstractOracle(DataSource dataSource) {
        this(DSL.using(dataSource, SQLDialect.H2));
    }

    public AbstractOracle(DSLContext dslCtx) {
        this.dslCtx = dslCtx;
    }

    public static boolean addAssertion(Connection connection, String subjectNamespace, String subjectName,
                                       String subjectRelationNamespace, String subjectRelationName,
                                       String objectNamespace, String objectName, String objectRelationNamespace,
                                       String objectRelationName, long timestamp) throws SQLException {
        var subject = new Subject(new Namespace(subjectNamespace), subjectName,
                                  new Relation(new Namespace(subjectRelationNamespace), subjectRelationName));
        var object = new Object(new Namespace(objectNamespace), objectName,
                                new Relation(new Namespace(objectRelationNamespace), objectRelationName));
        var assertion = subject.assertion(object);

        return whole(connection, context -> add(context, assertion, timestamp));
    }

    public static void addNamespace(Connection connection, String name) throws SQLException {
        var namespace = new Namespace(name);

        whole(connection, context -> {
            add(context, namespace);
            return null;
        });
    }

    public static void addObject(Connection connection, String objectNamespace, String objectName,
                                 String objectRelationNamespace, String objectRelationName) throws SQLException {
        var object = new Object(new Namespace(objectNamespace), objectName,
                                new Relation(new Namespace(objectRelationNamespace), objectRelationName));

        whole(connection, context -> {
            add(context, object);
            return null;
        });
    }

    public static void addRelation(Connection connection, String relationNamespace, String relationName)
    throws SQLException {
        var relation = new Relation(new Namespace(relationNamespace), relationName);

        whole(connection, context -> {
            add(context, relation);
            return null;
        });
    }

    public static void addSubject(Connection connection, String subjectNamespace, String subjectName,
                                  String subjectRelationNamespace, String subjectRelationName) throws SQLException {
        var subject = new Subject(new Namespace(subjectNamespace), subjectName,
                                  new Relation(new Namespace(subjectRelationNamespace), subjectRelationName));

        whole(connection, context -> {
            add(context, subject);
            return null;
        });
    }

    public static void deleteAssertion(Connection connection, String subjectNamespace, String subjectName,
                                       String subjectRelationNamespace, String subjectRelationName,
                                       String objectNamespace, String objectName, String objectRelationNamespace,
                                       String objectRelationName, long timestamp) throws SQLException {
        var subject = new Subject(new Namespace(subjectNamespace), subjectName,
                                  new Relation(new Namespace(subjectRelationNamespace), subjectRelationName));
        var object = new Object(new Namespace(objectNamespace), objectName,
                                new Relation(new Namespace(objectRelationNamespace), objectRelationName));
        var assertion = subject.assertion(object);

        delete(DSL.using(connection, SQLDialect.H2), assertion, timestamp);
    }

    public static void deleteNamespace(Connection connection, String name, long timestamp) throws SQLException {
        var namespace = new Namespace(name);

        whole(connection, context -> {
            delete(context, namespace, timestamp);
            return null;
        });
    }

    public static void deleteObject(Connection connection, String objectNamespace, String objectName,
                                    String objectRelationNamespace, String objectRelationName,
                                    long timestamp) throws SQLException {
        var object = new Object(new Namespace(objectNamespace), objectName,
                                new Relation(new Namespace(objectRelationNamespace), objectRelationName));

        whole(connection, context -> {
            delete(context, object, timestamp);
            return null;
        });
    }

    public static void deleteRelation(Connection connection, String relationNamespace, String relationName,
                                      long timestamp) throws SQLException {
        var relation = new Relation(new Namespace(relationNamespace), relationName);

        whole(connection, context -> {
            delete(context, relation, timestamp);
            return null;
        });
    }

    public static void deleteSubject(Connection connection, String subjectNamespace, String subjectName,
                                     String subjectRelationNamespace, String subjectRelationName,
                                     long timestamp) throws SQLException {
        var subject = new Subject(new Namespace(subjectNamespace), subjectName,
                                  new Relation(new Namespace(subjectRelationNamespace), subjectRelationName));

        whole(connection, context -> {
            delete(context, subject, timestamp);
            return null;
        });
    }

    public static void mapObject(Connection connection, String parentNamespace, String parentName,
                                 String parentRelationNamespace, String parentRelationName, String childNamespace,
                                 String childName, String childRelationNamespace, String childRelationName,
                                 long timestamp) throws SQLException {
        var parent = new Object(new Namespace(parentNamespace), parentName,
                                new Relation(new Namespace(parentRelationNamespace), parentRelationName));
        var child = new Object(new Namespace(childNamespace), childName,
                               new Relation(new Namespace(childRelationNamespace), childRelationName));

        whole(connection, context -> {
            map(parent, context, child, timestamp);
            return null;
        });
    }

    public static void mapRelation(Connection connection, String parentNamespace, String parentName,
                                   String childNamespace, String childName, long timestamp) throws SQLException {
        var parent = new Relation(new Namespace(parentNamespace), parentName);
        var child = new Relation(new Namespace(childNamespace), childName);

        whole(connection, context -> {
            map(parent, context, child, timestamp);
            return null;
        });
    }

    public static void mapSubject(Connection connection, String parentNamespace, String parentName,
                                  String parentRelationNamespace, String parentRelationName, String childNamespace,
                                  String childName, String childRelationNamespace, String childRelationName,
                                  long timestamp) throws SQLException {
        var parent = new Subject(new Namespace(parentNamespace), parentName,
                                 new Relation(new Namespace(parentRelationNamespace), parentRelationName));
        var child = new Subject(new Namespace(childNamespace), childName,
                                new Relation(new Namespace(childRelationNamespace), childRelationName));

        whole(connection, context -> {
            map(parent, context, child, timestamp);
            return null;
        });
    }

    public static void removeObject(Connection connection, String parentNamespace, String parentName,
                                    String parentRelationNamespace, String parentRelationName, String childNamespace,
                                    String childName, String childRelationNamespace, String childRelationName,
                                    long timestamp) throws SQLException {
        var parent = new Object(new Namespace(parentNamespace), parentName,
                                new Relation(new Namespace(parentRelationNamespace), parentRelationName));
        var child = new Object(new Namespace(childNamespace), childName,
                               new Relation(new Namespace(childRelationNamespace), childRelationName));

        whole(connection, context -> {
            remove(parent, context, child, timestamp);
            return null;
        });
    }

    public static void removeRelation(Connection connection, String parentNamespace, String parentName,
                                      String childNamespace, String childName, long timestamp) throws SQLException {
        var parent = new Relation(new Namespace(parentNamespace), parentName);
        var child = new Relation(new Namespace(childNamespace), childName);

        whole(connection, context -> {
            remove(parent, context, child, timestamp);
            return null;
        });
    }

    public static void removeSubject(Connection connection, String parentNamespace, String parentName,
                                     String parentRelationNamespace, String parentRelationName, String childNamespace,
                                     String childName, String childRelationNamespace, String childRelationName,
                                     long timestamp) throws SQLException {
        var parent = new Subject(new Namespace(parentNamespace), parentName,
                                 new Relation(new Namespace(parentRelationNamespace), parentRelationName));
        var child = new Subject(new Namespace(childNamespace), childName,
                                new Relation(new Namespace(childRelationNamespace), childRelationName));

        whole(connection, context -> {
            remove(parent, context, child, timestamp);
            return null;
        });
    }

    public static boolean add(DSLContext context, Assertion assertion, long timestamp) throws SQLException {
        var s = resolveAdd(context, assertion.subject());
        var o = resolveAdd(context, assertion.object());
        return addAssert(context, s.id(), o.id(), timestamp);
    }

    public static boolean addAssert(DSLContext context, long s, long o, long timestamp) {
        // Each grant is a row of its own, closed by its revocation, so that a later grant leaves the past as it was
        if (context.fetchExists(context.selectOne()
                                       .from(ASSERTION)
                                       .where(ASSERTION.SUBJECT.eq(s))
                                       .and(ASSERTION.OBJECT.eq(o))
                                       .and(ASSERTION.DELETED_AT.isNull()))) {
            return false;
        }
        return context.insertInto(ASSERTION)
                      .columns(ASSERTION.SUBJECT, ASSERTION.OBJECT, ASSERTION.CREATED_AT)
                      .values(s, o, timestamp)
                      .execute() != 0;
    }

    public static void add(DSLContext context, Namespace namespace) {
        context.mergeInto(NAMESPACE)
               .using(context.selectOne())
               .on(NAMESPACE.NAME.eq(namespace.name()))
               .whenNotMatchedThenInsert(NAMESPACE.NAME)
               .values(namespace.name())
               .execute();
    }

    public static void add(DSLContext context, Object object) throws SQLException {
        var relation = resolveAdd(context, object.relation());
        var namespace = resolveAdd(context, object.namespace());
        var name = object.name();
        addObj(context, namespace, name, relation);
    }

    public static void addObj(DSLContext context, Long namespace, String name, NamespacedId relation) {
        context.mergeInto(OBJECT)
               .using(context.selectOne())
               .on(OBJECT.NAMESPACE.eq(namespace))
               .and(OBJECT.NAME.eq(name))
               .and(OBJECT.RELATION.eq(relation.id()))
               .whenNotMatchedThenInsert(OBJECT.NAMESPACE, OBJECT.NAME, OBJECT.RELATION)
               .values(namespace, name, relation.id())
               .execute();
    }

    public static void add(DSLContext context, Relation relation) throws SQLException {
        var namespace = resolveAdd(context, relation.namespace());
        var name = relation.name();
        addRel(context, namespace, name);
    }

    public static void addRel(DSLContext context, Long namespace, String name) {
        context.mergeInto(RELATION)
               .using(context.selectOne())
               .on(RELATION.NAMESPACE.eq(namespace))
               .and(RELATION.NAME.eq(name))
               .whenNotMatchedThenInsert(RELATION.NAMESPACE, RELATION.NAME)
               .values(namespace, name)
               .execute();
    }

    public static void add(DSLContext context, Subject subject) throws SQLException {
        var namespace = resolveAdd(context, subject.namespace());
        var relation = resolveAdd(context, subject.relation());
        var name = subject.name();
        addSubj(context, namespace, name, relation);
    }

    public static void addSubj(DSLContext context, Long namespace, String name, NamespacedId relation) {
        context.mergeInto(SUBJECT)
               .using(context.selectOne())
               .on(SUBJECT.NAMESPACE.eq(namespace))
               .and(SUBJECT.NAME.eq(name))
               .and(SUBJECT.RELATION.eq(relation.id()))
               .whenNotMatchedThenInsert(SUBJECT.NAMESPACE, SUBJECT.NAME, SUBJECT.RELATION)
               .values(namespace, name, relation.id())
               .execute();
    }

    public static void addEdge(DSLContext context, Long parent, String type, Long child, long timestamp)
    throws SQLException {
        oneAtATime(context);
        if (context.fetchExists(context.select(EDGE.ID)
                                       .from(EDGE)
                                       .where(EDGE.TYPE.eq(type))
                                       .and(EDGE.PARENT.eq(parent))
                                       .and(EDGE.CHILD.eq(child))
                                       .and(EDGE.TRANSITIVE.isFalse()))) {
            return;
        }
        // EDGE holds the transitive closure, so an edge from the child to the parent is any path between them
        if (parent.equals(child) || context.fetchExists(context.select(EDGE.ID)
                                                               .from(EDGE)
                                                               .where(EDGE.TYPE.eq(type))
                                                               .and(EDGE.PARENT.eq(child))
                                                               .and(EDGE.CHILD.eq(parent)))) {
            throw new SQLException(String.format("Cycle inserting: %s to: %s", parent, child));
        }

        // The pairs the new mapping joins by way of others. A query, not a work table: DDL would commit the caller's
        // transaction, and a name in the schema is the application's to use
        var candidates = context.select(EDGE.PARENT, DSL.val(child).as(EDGE.CHILD))
                                .from(EDGE)
                                .where(EDGE.CHILD.eq(parent))
                                .and(EDGE.TYPE.eq(type))
                                .union(context.select(DSL.val(parent).as(EDGE.PARENT), EDGE.CHILD)
                                              .from(EDGE)
                                              .where(EDGE.TYPE.eq(DSL.value(type)))
                                              .and(EDGE.PARENT.eq(DSL.value(child))))
                                .union(context.select(A.PARENT, B.CHILD)
                                              .from(A.crossJoin(B))
                                              .where(A.CHILD.eq(parent))
                                              .and(B.PARENT.eq(child))
                                              .and(A.TYPE.eq(type))
                                              .and(B.TYPE.eq(type)))
                                .asTable("CANDIDATES");

        // Transitive edges, in an order that does not depend on how the query is executed, as it gives them their ids
        context.insertInto(EDGE)
               .columns(EDGE.TYPE, EDGE.PARENT, EDGE.CHILD, EDGE.TRANSITIVE)
               .select(context.select(DSL.val(type), cParent, cChild, DSL.val(true))
                              .from(candidates)
                              .whereNotExists(context.select(E.TRANSITIVE)
                                                     .from(E)
                                                     .where(E.TYPE.eq(type))
                                                     .and(E.PARENT.eq(cParent))
                                                     .and(E.CHILD.eq(cChild))
                                                     .and(E.TRANSITIVE.isTrue()))
                              .orderBy(cParent, cChild))
               .execute();
        // Direct edge
        context.insertInto(EDGE)
               .columns(EDGE.TYPE, EDGE.PARENT, EDGE.CHILD, EDGE.TRANSITIVE)
               .values(DSL.value(type), DSL.value(parent), DSL.value(child), DSL.value(false))
               .execute();
        changed(context, timestamp);
    }

    // A stored procedure call applies whole or not at all, and never commits its caller's transaction. H2 does not undo
    // what a failed CALL statement wrote, and reports autocommit off inside it whatever the caller has, so a call through
    // SQL rolls back to a savepoint of its own. A direct Java call under autocommit takes a transaction
    private static <T> T whole(Connection connection, ProcedureCall<T> call) throws SQLException {
        var context = DSL.using(connection, SQLDialect.H2);
        if (connection.getAutoCommit()) {
            try {
                return context.transactionResult(c -> call.apply(DSL.using(c)));
            } catch (DataAccessException e) {
                if (e.getCause() instanceof SQLException cause) {
                    throw cause;
                }
                throw e;
            }
        }
        var savepoint = connection.setSavepoint();
        try {
            return call.apply(context);
        } catch (Throwable e) {
            connection.rollback(savepoint);
            throw e;
        }
    }

    private interface ProcedureCall<T> {
        T apply(DSLContext context) throws SQLException;
    }

    static void delete(DSLContext context, Assertion assertion, long timestamp) throws SQLException {
        var s = resolve(context, assertion.subject());
        var o = resolve(context, assertion.object());
        if (s == null || o == null) {
            return;
        }
        // Soft delete: set deleted_at timestamp instead of removing
        context.update(ASSERTION)
               .set(ASSERTION.DELETED_AT, timestamp)
               .where(ASSERTION.SUBJECT.eq(s.id()))
               .and(ASSERTION.OBJECT.eq(o.id()))
               .and(ASSERTION.DELETED_AT.isNull())
               .execute();
    }

    static void delete(DSLContext context, Namespace namespace, long timestamp) throws SQLException {
        oneAtATime(context);
        var resolved = resolve(context, namespace);
        if (resolved == null) {
            return;
        }
        context.deleteFrom(NAMESPACE).where(NAMESPACE.ID.eq(resolved)).execute();
        stamp(context, timestamp);
    }

    static void delete(DSLContext context, Object object, long timestamp) throws SQLException {
        oneAtATime(context);
        var resolved = resolve(context, object);
        if (resolved == null) {
            return;
        }
        context.deleteFrom(OBJECT).where(OBJECT.ID.eq(resolved.id())).execute();
        stamp(context, timestamp);
    }

    static void delete(DSLContext context, Relation relation, long timestamp) throws SQLException {
        oneAtATime(context);
        var resolved = resolve(context, relation);
        if (resolved == null) {
            return;
        }
        context.deleteFrom(RELATION).where(RELATION.ID.eq(resolved.id())).execute();
        stamp(context, timestamp);
    }

    static void delete(DSLContext context, Subject subject, long timestamp) throws SQLException {
        oneAtATime(context);
        var resolved = resolve(context, subject);
        if (resolved == null) {
            return;
        }
        context.deleteFrom(SUBJECT).where(SUBJECT.ID.eq(resolved.id())).execute();
        stamp(context, timestamp);
    }

    static void deleteEdge(DSLContext context, Long parent, String type, Long child, long timestamp)
    throws SQLException {
        if (context.deleteFrom(EDGE)
                   .where(EDGE.TRANSITIVE.isFalse())
                   .and(EDGE.TYPE.eq(type).and(EDGE.PARENT.eq(parent)))
                   .and(EDGE.CHILD.eq(child))
                   .execute() == 0) {
            return; // Does not exist
        }
        changed(context, timestamp);

        // The pairs that may have been joined by way of the removed mapping
        var suspects = context.select(EDGE.PARENT, DSL.val(child).as(EDGE.CHILD))
                              .from(EDGE)
                              .where(EDGE.CHILD.eq(parent))
                              .and(EDGE.TYPE.eq(type))
                              .union(context.select(DSL.val(parent), EDGE.CHILD.as(EDGE.CHILD))
                                            .from(EDGE)
                                            .where(EDGE.PARENT.eq(child))
                                            .and(EDGE.TYPE.eq(type)))
                              .union(context.select(A.PARENT, B.CHILD)
                                            .from(A)
                                            .crossJoin(B)
                                            .where(A.CHILD.eq(parent))
                                            .and(B.PARENT.eq(child))
                                            .and(A.TYPE.eq(type))
                                            .and(B.TYPE.eq(type)))
                              .asTable(suspect);
        if (mark(context, type, suspects) > 0) {
            rederive(context, type);
        }
    }

    /**
     * Remove every mapping of a node, and what was derived through it
     */
    static void deleteNode(DSLContext context, String type, Long node) {
        oneAtATime(context);
        // There are no cycles, so only the pairs with one end above the node and the other below can go through it
        var through = context.select(A.PARENT, B.CHILD)
                             .from(A)
                             .crossJoin(B)
                             .where(A.CHILD.eq(node))
                             .and(B.PARENT.eq(node))
                             .and(A.TYPE.eq(type))
                             .and(B.TYPE.eq(type))
                             .asTable(suspect);
        var marked = mark(context, type, through);
        var removed = context.deleteFrom(EDGE)
                             .where(EDGE.TYPE.eq(type))
                             .and(EDGE.PARENT.eq(node).or(EDGE.CHILD.eq(node)))
                             .execute();
        if (removed > 0) {
            unstamped(context);
        }
        if (marked > 0) {
            rederive(context, type);
        }
    }

    // One write that changes mappings at a time, until its transaction ends. Each works out what is derived from what it
    // reads, and two at once leave pairs that no mapping gives, or delete ones that some mapping does. The lock is the
    // history row's, and is taken before the write reads or locks anything else
    private static void oneAtATime(DSLContext context) {
        context.select(HISTORY_CHANGE.CHANGED_AT).from(HISTORY_CHANGE).forUpdate().fetch();
    }

    // How things were was overwritten at this time. Only the latest is kept, so the time never goes back
    private static void changed(DSLContext context, long timestamp) {
        context.update(HISTORY_CHANGE)
               .set(HISTORY_CHANGE.CHANGED_AT, DSL.greatest(HISTORY_CHANGE.CHANGED_AT, DSL.val(timestamp)))
               .set(HISTORY_CHANGE.UNSTAMPED, false)
               .execute();
    }

    // A deletion took mappings or grants with it, and a trigger, which is given no time, saw it. Until a write gives
    // one, every past check that needs history is refused
    static void unstamped(DSLContext context) {
        context.update(HISTORY_CHANGE).set(HISTORY_CHANGE.UNSTAMPED, true).execute();
    }

    // Give the deletion just made its time, if it took anything
    private static void stamp(DSLContext context, long timestamp) {
        context.update(HISTORY_CHANGE)
               .set(HISTORY_CHANGE.CHANGED_AT, DSL.greatest(HISTORY_CHANGE.CHANGED_AT, DSL.val(timestamp)))
               .set(HISTORY_CHANGE.UNSTAMPED, false)
               .where(HISTORY_CHANGE.UNSTAMPED.isTrue())
               .execute();
    }

    // Mark the derived edges that join the pairs of the suspects. The ids of subjects, relations and objects overlap, so
    // this and rederive are limited to the edges of the type
    private static int mark(DSLContext context, String type, Table<?> suspects) {
        return context.update(EDGE)
                      .set(EDGE.MARK, true)
                      .where(EDGE.ID.in(context.select(EDGE.ID)
                                               .from(EDGE)
                                               .join(suspects)
                                               .on(sParent.eq(EDGE.PARENT))
                                               .and(sChild.eq(EDGE.CHILD)))
                                    .and(EDGE.TYPE.eq(type))
                                    .and(EDGE.TRANSITIVE.isTrue()))
                      .execute();
    }

    // Keep the marked edges that the unmarked ones still give, and delete the rest. An unmarked edge is one the removal
    // cannot have parted, and a direct mapping is never marked. A path that is left between the ends of a marked edge has
    // one mapping that leads from above what was removed to outside of that, so what is before it and what is after it
    // are unmarked. A path of two mappings is then a direct mapping and an unmarked edge, and a longer one has a direct
    // mapping with an unmarked edge on each side: that one, or the second or last but one where it is the first or last.
    // Either way the path has two mappings or more, so a direct mapping does not keep the edge that other paths gave.
    // Both selects start from the marked edges and follow the ends of edges, whatever the size of the rest
    private static void rederive(DSLContext context, String type) {
        var marked = EDGE.as("MARKED");
        var before = EDGE.as("BEFORE");
        var step = EDGE.as("STEP");
        var after = EDGE.as("AFTER");
        var remains = marked.TYPE.eq(type).and(marked.MARK.isTrue());

        var stepFirst = context.select(marked.ID)
                               .from(marked)
                               .join(step)
                               .on(step.PARENT.eq(marked.PARENT), step.TYPE.eq(type), step.TRANSITIVE.isFalse())
                               .join(after)
                               .on(after.PARENT.eq(step.CHILD), after.CHILD.eq(marked.CHILD), after.TYPE.eq(type),
                                   after.MARK.isFalse())
                               .where(remains);
        var stepBetween = context.select(marked.ID)
                                 .from(marked)
                                 .join(before)
                                 .on(before.PARENT.eq(marked.PARENT), before.TYPE.eq(type), before.MARK.isFalse())
                                 .join(step)
                                 .on(step.PARENT.eq(before.CHILD), step.TYPE.eq(type), step.TRANSITIVE.isFalse())
                                 .join(after)
                                 .on(after.PARENT.eq(step.CHILD), after.CHILD.eq(marked.CHILD), after.TYPE.eq(type),
                                     after.MARK.isFalse())
                                 .where(remains);

        context.update(EDGE)
               .set(EDGE.MARK, DSL.val(false))
               .where(EDGE.ID.in(stepFirst.union(stepBetween)))
               .execute();

        context.deleteFrom(EDGE).where(EDGE.MARK.isTrue()).execute();
    }

    // The grant row was made by then, and not yet revoked
    private static Condition openAt(long timestamp) {
        return ASSERTION.CREATED_AT.le(timestamp)
                                   .and(ASSERTION.DELETED_AT.isNull().or(ASSERTION.DELETED_AT.gt(timestamp)));
    }

    static SelectJoinStep<Record2<Long, Long>> grants(Long s, DSLContext ctx, Long o) throws SQLException {
        return grants(s, ctx, o, null);
    }

    static SelectJoinStep<Record2<Long, Long>> grants(Long s, DSLContext ctx, Long o, Long atTimestamp) throws SQLException {
        var subject = ctx.select(EDGE.CHILD.as("SUBJECT_ID"))
                         .from(EDGE)
                         .where(EDGE.TYPE.eq(SUBJECT_TYPE))
                         .and(EDGE.PARENT.eq(s))
                         .union(ctx.select(DSL.val(s).as("SUBJECT_ID")))
                         .asTable();
        var subjectId = subject.field("SUBJECT_ID", Long.class);

        var object = ctx.select(EDGE.CHILD.as("OBJECT_ID"))
                        .from(EDGE)
                        .where(EDGE.TYPE.eq(OBJECT_TYPE))
                        .and(EDGE.PARENT.eq(o))
                        .union(DSL.select(DSL.val(o).as("OBJECT_ID")))
                        .asTable();

        var objectId = object.field("OBJECT_ID", Long.class);

        // Build temporal condition: assertion was created <= timestamp and (not deleted or deleted > timestamp)
        var assertionCondition = subjectId.eq(ASSERTION.SUBJECT).and(objectId.eq(ASSERTION.OBJECT));
        if (atTimestamp != null) {
            assertionCondition = assertionCondition.and(openAt(atTimestamp));
        } else {
            // Current state: only non-deleted assertions
            assertionCondition = assertionCondition.and(ASSERTION.DELETED_AT.isNull());
        }

        return ctx.select(subjectId, objectId)
                  .from(subject.crossJoin(object)
                               .innerJoin(ASSERTION)
                               .on(assertionCondition));
    }

    static void map(Object parent, DSLContext context, Object child, long timestamp) throws SQLException {
        oneAtATime(context);
        addEdge(context, resolveAdd(context, parent).id(), OBJECT_TYPE, resolveAdd(context, child).id(), timestamp);
    }

    static void map(Relation parent, DSLContext context, Relation child, long timestamp) throws SQLException {
        oneAtATime(context);
        addEdge(context, resolveAdd(context, parent).id(), RELATION_TYPE, resolveAdd(context, child).id(), timestamp);
    }

    static void map(Subject parent, DSLContext context, Subject child, long timestamp) throws SQLException {
        oneAtATime(context);
        addEdge(context, resolveAdd(context, parent).id(), SUBJECT_TYPE, resolveAdd(context, child).id(), timestamp);
    }

    static void remove(Object parent, DSLContext context, Object child, long timestamp) throws SQLException {
        oneAtATime(context);
        var a = resolve(context, parent);
        if (a == null) {
            return;
        }
        var b = resolve(context, child);
        if (b == null) {
            return;
        }
        deleteEdge(context, a.id(), OBJECT_TYPE, b.id(), timestamp);
    }

    static void remove(Relation parent, DSLContext context, Relation child, long timestamp) throws SQLException {
        oneAtATime(context);
        var a = resolve(context, parent);
        if (a == null) {
            return;
        }
        var b = resolve(context, child);
        if (b == null) {
            return;
        }
        deleteEdge(context, a.id(), RELATION_TYPE, b.id(), timestamp);
    }

    static void remove(Subject parent, DSLContext context, Subject child, long timestamp) throws SQLException {
        oneAtATime(context);
        var a = resolve(context, parent);
        if (a == null) {
            return;
        }
        var b = resolve(context, child);
        if (b == null) {
            return;
        }
        deleteEdge(context, a.id(), SUBJECT_TYPE, b.id(), timestamp);
    }

    public static Long resolve(DSLContext context, Namespace namespace) throws SQLException {
        var resolved = context.select(NAMESPACE.ID)
                              .from(NAMESPACE)
                              .where(NAMESPACE.NAME.eq(namespace.name()))
                              .fetchOne();
        if (resolved == null) {
            return null;
        }
        return resolved.value1();
    }

    public static NamespacedId resolve(DSLContext context, Object object) throws SQLException {
        var namespace = resolve(context, object.namespace());
        if (namespace == null) {
            return null;
        }
        var relation = resolve(context, object.relation());
        if (relation == null) {
            return null;
        }

        var rel = relation.id();
        var name = object.name();
        var resolved = resolveObj(context, namespace, name, rel);
        if (resolved == null) {
            return null;
        }
        return new NamespacedId(namespace, resolved.value1(), rel);
    }

    public static Record1<Long> resolveObj(DSLContext context, Long namespace, String name, Long rel) {
        return context.select(OBJECT.ID)
                      .from(OBJECT)
                      .where(OBJECT.NAMESPACE.eq(namespace).and(OBJECT.NAME.eq(name)).and(OBJECT.RELATION.eq(rel)))
                      .fetchOne();
    }

    public static NamespacedId resolve(DSLContext context, Relation relation) throws SQLException {
        var namespace = resolve(context, relation.namespace());
        if (namespace == null) {
            return null;
        }
        var name = relation.name();
        var resolved = resolveRel(context, namespace, name);
        if (resolved == null) {
            return null;
        }
        return new NamespacedId(namespace, resolved.value1(), 0L);
    }

    public static Record1<Long> resolveRel(DSLContext context, Long namespace, String name) {
        return context.select(RELATION.ID)
                      .from(RELATION)
                      .where(RELATION.NAMESPACE.eq(namespace).and(RELATION.NAME.eq(name)))
                      .fetchOne();
    }

    public static NamespacedId resolve(DSLContext context, Subject subject) throws SQLException {
        var namespace = resolve(context, subject.namespace());
        if (namespace == null) {
            return null;
        }
        var relation = resolve(context, subject.relation());
        if (relation == null) {
            return null;
        }
        var name = subject.name();
        var rel = relation.id();
        var resolved = resolveSubj(context, namespace, name, rel);
        if (resolved == null) {
            return null;
        }
        return new NamespacedId(namespace, resolved.value1(), rel);
    }

    public static Record1<Long> resolveSubj(DSLContext context, Long namespace, String name, Long rel) {
        return context.select(SUBJECT.ID)
                      .from(SUBJECT)
                      .where(SUBJECT.NAMESPACE.eq(namespace))
                      .and(SUBJECT.NAME.eq(name))
                      .and(SUBJECT.RELATION.eq(rel))
                      .fetchOne();
    }

    public static Long resolveAdd(DSLContext context, Namespace namespace) throws SQLException {
        add(context, namespace);
        var resolved = context.select(NAMESPACE.ID)
                              .from(NAMESPACE)
                              .where(NAMESPACE.NAME.eq(namespace.name()))
                              .fetchOne();
        if (resolved == null) {
            return null;
        }
        return resolved.value1();
    }

    public static NamespacedId resolveAdd(DSLContext context, Object object) throws SQLException {
        add(context, object);
        var namespace = resolveAdd(context, object.namespace());
        if (namespace == null) {
            return null;
        }
        var relation = resolveAdd(context, object.relation());
        if (relation == null) {
            return null;
        }

        var resolved = context.select(OBJECT.ID)
                              .from(OBJECT)
                              .where(OBJECT.NAMESPACE.eq(namespace)
                                                     .and(OBJECT.NAME.eq(object.name()))
                                                     .and(OBJECT.RELATION.eq(relation.id())))
                              .fetchOne();
        if (resolved == null) {
            return null;
        }
        return new NamespacedId(namespace, resolved.value1(), relation.id());
    }

    public static NamespacedId resolveAdd(DSLContext context, Relation relation) throws SQLException {
        add(context, relation);
        var namespace = resolveAdd(context, relation.namespace());
        if (namespace == null) {
            return null;
        }
        var resolved = context.select(RELATION.ID)
                              .from(RELATION)
                              .where(RELATION.NAMESPACE.eq(namespace).and(RELATION.NAME.eq(relation.name())))
                              .fetchOne();
        if (resolved == null) {
            return null;
        }
        return new NamespacedId(namespace, resolved.value1(), 0L);
    }

    public static NamespacedId resolveAdd(DSLContext context, Subject subject) throws SQLException {
        add(context, subject);
        var namespace = resolveAdd(context, subject.namespace());
        if (namespace == null) {
            return null;
        }
        var relation = resolveAdd(context, subject.relation());
        if (relation == null) {
            return null;
        }
        var resolved = context.select(SUBJECT.ID)
                              .from(SUBJECT)
                              .where(SUBJECT.NAMESPACE.eq(namespace))
                              .and(SUBJECT.NAME.eq(subject.name()))
                              .and(SUBJECT.RELATION.eq(relation.id()))
                              .fetchOne();
        if (resolved == null) {
            return null;
        }
        return new NamespacedId(namespace, resolved.value1(), relation.id());
    }

    /**
     * Check the assertion at current time (only non-deleted assertions).
     *
     * @return true if the assertion is made, false if not
     */
    public boolean check(Assertion assertion) throws SQLException {
        var s = resolve(dslCtx, assertion.subject());
        var o = resolve(dslCtx, assertion.object());
        if (s == null || o == null) {
            return false;
        }
        return dslCtx.fetchExists(dslCtx.selectOne().from(grants(s.id(), dslCtx, o.id())));
    }

    /**
     * Check the assertion as of a time. A grant made to exactly this subject on exactly this object, open at the time,
     * answers yes. Any other answer rests on how things were, of which only today's mappings and the grants of subjects
     * and objects that still exist are kept: it is given only if none of that was overwritten after the time.
     *
     * @param assertion the assertion to check
     * @param atTimestamp the timestamp to check at
     * @return true if the assertion was active at that timestamp, false if not
     * @throws PastCheckRefusedException if a mapping was made or removed, or a subject or object was deleted with its
     *                                   grants, after the timestamp
     */
    protected boolean checkAt(Assertion assertion, long atTimestamp) throws SQLException {
        var s = resolve(dslCtx, assertion.subject());
        var o = resolve(dslCtx, assertion.object());
        var known = s != null && o != null;
        if (known && dslCtx.fetchExists(dslCtx.selectOne()
                                              .from(ASSERTION)
                                              .where(ASSERTION.SUBJECT.eq(s.id()))
                                              .and(ASSERTION.OBJECT.eq(o.id()))
                                              .and(openAt(atTimestamp)))) {
            return true;
        }
        var granted = known && dslCtx.fetchExists(dslCtx.selectOne().from(grants(s.id(), dslCtx, o.id(), atTimestamp)));
        // Read after the grants: a change and its time commit together, so a change the query above saw is seen here
        if (dslCtx.fetchExists(dslCtx.selectOne()
                                     .from(HISTORY_CHANGE)
                                     .where(HISTORY_CHANGE.UNSTAMPED.isTrue()
                                                                    .or(HISTORY_CHANGE.CHANGED_AT.gt(atTimestamp))))) {
            throw new PastCheckRefusedException(atTimestamp);
        }
        return granted;
    }

    /**
     * Answer the list of direct and transitive Subjects that map to the supplied object. The query only considers
     * subjects with assertions that match the object completely - i.e. {namespace, name, relation}
     *
     * @throws SQLException
     */
    public List<Subject> expand(Object object) throws SQLException {
        return subjects(null, object).toList();
    }

    /**
     * Answer the list of direct and transitive Subjects that map to the object from subjects that have the supplied
     * predicate as their relation. The query only considers assertions that match the object completely - i.e.
     * {namespace, name, relation}
     *
     * @throws SQLException
     */
    public List<Subject> expand(Relation predicate, Object object) throws SQLException {
        return subjects(predicate, object).toList();
    }

    /**
     * Answer the list of direct and transitive Objects that map to the subject from objects that have the supplied
     * predicate as their relation. The query only considers assertions that match the subject completely - i.e.
     * {namespace, name, relation}
     *
     * @throws SQLException
     */
    @Override
    public List<Object> expand(Relation predicate, Subject subject) throws SQLException {
        return objects(predicate, subject).toList();
    }

    /**
     * Answer the list of direct and transitive Objects that map to the supplied subject. The query only considers
     * objects with assertions that match the subject completely - i.e. {namespace, name, relation}
     *
     * @throws SQLException
     */
    @Override
    public List<Object> expand(Subject subject) throws SQLException {
        return objects(null, subject).toList();
    }

    /**
     * Answer the list of direct Subjects that map to the supplied objects. The query only considers subjects with
     * assertions that match the objects completely - i.e. {namespace, name, relation}
     *
     * @throws SQLException
     */
    public List<Subject> read(Object... objects) throws SQLException {
        return Arrays.asList(objects).stream().flatMap(object -> {
            try {
                return directSubjects(null, object);
            } catch (SQLException e) {
                log.error("error getting direct subjects of: {}", object, e);
                return null;
            }
        }).filter(o -> o != null).toList();
    }

    /**
     * Answer the list of direct Subjects that map to the supplied objects. The query only considers subjects with
     * assertions that match the objects completely - i.e. {namespace, name, relation} and only the subjects that have
     * the matching predicate
     *
     * @throws SQLException
     */
    public List<Subject> read(Relation predicate, Object... objects) throws SQLException {
        return Arrays.asList(objects).stream().flatMap(object -> {
            try {
                return directSubjects(predicate, object);
            } catch (SQLException e) {
                log.error("error getting direct subjects (#{}) of: {}", predicate, object, e);
                return null;
            }
        }).filter(s -> s != null).toList();
    }

    /**
     * Answer the list of direct Objects that map to the supplied subjects. The query only considers objects with
     * assertions that match the subjects completely - i.e. {namespace, name, relation} and only the objects that have
     * the matching predicate
     *
     * @throws SQLException
     */
    @Override
    public List<Object> read(Relation predicate, Subject... subjects) throws SQLException {
        return Arrays.asList(subjects).stream().flatMap(subject -> {
            try {
                return directObjects(predicate, subject);
            } catch (SQLException e) {
                log.error("error getting direct objects (#{}) of: {}", predicate, subject, e);
                return null;
            }
        }).filter(o -> o != null).toList();
    }

    /**
     * Answer the list of direct Objects that map to the supplied subjects. The query only considers objects with
     * assertions that match the subjects completely - i.e. {namespace, name, relation}
     *
     * @throws SQLException
     */
    @Override
    public List<Object> read(Subject... subjects) throws SQLException {
        return Arrays.asList(subjects).stream().flatMap(subject -> {
            try {
                return directObjects(null, subject);
            } catch (SQLException e) {
                log.error("error getting direct objects of: {}", subject, e);
                return null;
            }
        }).filter(s -> s != null).toList();
    }

    /**
     * Answer the list of direct and transitive subjects that map to the object. These subjects may be further filtered
     * by the predicate Relation, if not null. The query only considers assertions that match the object completely -
     * i.e. {namespace, name, relation}
     *
     * @throws SQLException
     */
    @Override
    public Stream<Subject> subjects(Relation predicate, Object object) throws SQLException {
        var resolved = resolve(dslCtx, object);
        if (resolved == null) {
            return Stream.empty();
        }

        NamespacedId relation = null;
        if (predicate != null) {
            relation = resolve(dslCtx, predicate);
            if (relation == null) {
                return Stream.empty();
            }
        }

        // The holders are those check() accepts: the subjects asserted on the object, or on an object it is mapped to,
        // and the subjects mapped to one of those. EDGE holds the transitive closure: PARENT is mapped to CHILD
        var objects = dslCtx.select(EDGE.CHILD)
                            .from(EDGE)
                            .where(EDGE.TYPE.eq(OBJECT_TYPE))
                            .and(EDGE.PARENT.eq(resolved.id()))
                            .union(DSL.select(DSL.val(resolved.id())));
        var asserted = dslCtx.select(ASSERTION.SUBJECT)
                             .from(ASSERTION)
                             .where(ASSERTION.OBJECT.in(objects))
                             .and(ASSERTION.DELETED_AT.isNull());
        var holders = dslCtx.select(EDGE.PARENT)
                            .from(EDGE)
                            .where(EDGE.TYPE.eq(SUBJECT_TYPE))
                            .and(EDGE.CHILD.in(asserted))
                            .union(asserted);

        var relNs = NAMESPACE.as("REL_NS");
        var subNs = NAMESPACE.as("SUB_NS");

        var base = dslCtx.selectDistinct(subNs.NAME, SUBJECT.NAME, relNs.NAME, RELATION.NAME)
                         .from(SUBJECT)
                         .join(subNs)
                         .on(subNs.ID.eq(SUBJECT.NAMESPACE))
                         .join(RELATION)
                         .on(RELATION.ID.eq(SUBJECT.RELATION))
                         .join(relNs)
                         .on(relNs.ID.eq(RELATION.NAMESPACE))
                         .where(SUBJECT.ID.in(holders));
        var query = relation == null ? base : base.and(SUBJECT.RELATION.eq(relation.id()));
        return query.stream()
                    .map(r -> new Subject(new Namespace(r.value1()), r.value2(),
                                          new Relation(new Namespace(r.value3()), r.value4())));
    }

    private Stream<Object> directObjects(Relation predicate, Subject subject) throws SQLException {
        var resolved = resolve(dslCtx, subject);
        if (resolved == null) {
            return Stream.empty();
        }

        NamespacedId relation = null;
        if (predicate != null) {
            relation = resolve(dslCtx, predicate);
            if (relation == null) {
                return Stream.empty();
            }
        }
        var relNs = NAMESPACE.as("REL_NS");
        var objNs = NAMESPACE.as("OBJ_NS");
        var query = dslCtx.selectDistinct(objNs.NAME, OBJECT.NAME, relNs.NAME, RELATION.NAME)
                          .from(OBJECT)
                          .join(objNs)
                          .on(objNs.ID.eq(OBJECT.NAMESPACE))
                          .join(RELATION)
                          .on(RELATION.ID.eq(OBJECT.RELATION))
                          .join(relNs)
                          .on(relNs.ID.eq(RELATION.NAMESPACE))
                          .join(ASSERTION)
                          .on(OBJECT.ID.eq(ASSERTION.OBJECT))
                          .and(ASSERTION.SUBJECT.eq(resolved.id()))
                          .and(ASSERTION.DELETED_AT.isNull());
        if (relation != null) {
            query = query.and(OBJECT.RELATION.eq(relation.id()));
        }
        return query.stream()
                    .map(r -> new Object(new Namespace(r.value1()), r.value2(),
                                         new Relation(new Namespace(r.value3()), r.value4())));
    }

    private Stream<Subject> directSubjects(Relation predicate, Object object) throws SQLException {
        var resolved = resolve(dslCtx, object);
        if (resolved == null) {
            return Stream.empty();
        }

        NamespacedId relation = null;
        if (predicate != null) {
            relation = resolve(dslCtx, predicate);
            if (relation == null) {
                return Stream.empty();
            }
        }
        var relNs = NAMESPACE.as("REL_NS");
        var subNs = NAMESPACE.as("SUB_NS");
        var query = dslCtx.selectDistinct(subNs.NAME, SUBJECT.NAME, relNs.NAME, RELATION.NAME)
                          .from(SUBJECT)
                          .join(subNs)
                          .on(subNs.ID.eq(SUBJECT.NAMESPACE))
                          .join(RELATION)
                          .on(RELATION.ID.eq(SUBJECT.RELATION))
                          .join(relNs)
                          .on(relNs.ID.eq(RELATION.NAMESPACE))
                          .join(ASSERTION)
                          .on(SUBJECT.ID.eq(ASSERTION.SUBJECT))
                          .and(ASSERTION.OBJECT.eq(resolved.id()))
                          .and(ASSERTION.DELETED_AT.isNull());
        if (relation != null) {
            query = query.and(SUBJECT.RELATION.eq(relation.id()));
        }
        return query.stream()
                    .map(r -> new Subject(new Namespace(r.value1()), r.value2(),
                                          new Relation(new Namespace(r.value3()), r.value4())));
    }

    /**
     * Answer the list of direct and transitive objects that map to the subject. These object may further filtered by
     * the predicate Relation, if not null. The query only considers assertions that match the subject completely - i.e.
     * {namespace, name, relation}
     *
     * @throws SQLException
     */
    private Stream<Object> objects(Relation predicate, Subject subject) throws SQLException {
        var resolved = resolve(dslCtx, subject);
        if (resolved == null) {
            return Stream.empty();
        }

        NamespacedId relation = null;
        if (predicate != null) {
            relation = resolve(dslCtx, predicate);
            if (relation == null) {
                return Stream.empty();
            }
        }

        // Build subject expansion: find groups the subject belongs to.
        // In EDGE table: PARENT is the member, CHILD is the group (inverted naming).
        // So to find groups a subject belongs to, query where PARENT=subject and get CHILD.
        var subjectExpansion = dslCtx.select(EDGE.CHILD)
                                     .from(EDGE)
                                     .where(EDGE.TYPE.eq(SUBJECT_TYPE))
                                     .and(EDGE.PARENT.eq(resolved.id()))
                                     .union(DSL.select(DSL.val(resolved.id())));

        // Find all objects that any of these subjects have assertions for
        var assertedObjects = dslCtx.selectDistinct(ASSERTION.OBJECT.as("OBJECT_ID"))
                                    .from(ASSERTION)
                                    .where(ASSERTION.SUBJECT.in(subjectExpansion))
                                    .and(ASSERTION.DELETED_AT.isNull())
                                    .asTable();
        var assertedObjectId = assertedObjects.field("OBJECT_ID", Long.class);

        // An assertion on an object also covers the objects mapped to it
        var expandedObjects = dslCtx.select(assertedObjectId.as("OBJECT_ID"))
                                    .from(assertedObjects)
                                    .union(dslCtx.select(EDGE.PARENT.as("OBJECT_ID"))
                                                 .from(EDGE)
                                                 .where(EDGE.TYPE.eq(OBJECT_TYPE))
                                                 .and(EDGE.CHILD.in(
                                                 dslCtx.select(assertedObjectId).from(assertedObjects))))
                                    .asTable();
        var objectId = expandedObjects.field("OBJECT_ID", Long.class);

        var relNs = NAMESPACE.as("REL_NS");
        var objNs = NAMESPACE.as("OBJ_NS");

        var base = dslCtx.selectDistinct(objNs.NAME, OBJECT.NAME, relNs.NAME, RELATION.NAME)
                         .from(OBJECT)
                         .join(objNs)
                         .on(objNs.ID.eq(OBJECT.NAMESPACE))
                         .join(RELATION)
                         .on(RELATION.ID.eq(OBJECT.RELATION))
                         .join(relNs)
                         .on(relNs.ID.eq(RELATION.NAMESPACE))
                         .join(expandedObjects)
                         .on(OBJECT.ID.eq(objectId));

        var query = relation == null ? base : base.where(OBJECT.RELATION.eq(relation.id()));
        return query.stream()
                    .map(r -> new Object(new Namespace(r.value1()), r.value2(),
                                         new Relation(new Namespace(r.value3()), r.value4())));
    }
}
