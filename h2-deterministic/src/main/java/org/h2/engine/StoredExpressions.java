/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package org.h2.engine;

import org.h2.command.Parser;
import org.h2.constraint.Constraint;
import org.h2.constraint.ConstraintCheck;
import org.h2.constraint.ConstraintDomain;
import org.h2.expression.Expression;
import org.h2.expression.ExpressionVisitor;
import org.h2.message.DbException;
import org.h2.table.ColumnTemplate;
import org.h2.table.Table;
import org.h2.table.TableFilter;
import org.h2.table.TableView;
import org.h2.util.HasSQL;

import java.util.HashSet;

/**
 * The defaults, generated values and checks that a database keeps. One that reads a view was compiled with the view as it
 * was then, and goes on with that when the view is replaced. A database that is opened, or restored from a script,
 * compiles it with the view of now, and finds other values. So these are compiled again when the schema has changed.
 */
public final class StoredExpressions {

    private StoredExpressions() {
    }

    /**
     * The SQL of an expression has the query without the WITH clause of it, so a script that has the expression could not
     * be read
     */
    public static void refuseWith(Expression expression) {
        var dependencies = new HashSet<DbObject>();
        expression.isEverything(ExpressionVisitor.getDependenciesVisitor(dependencies));
        if (dependencies.stream().anyMatch(d -> d instanceof TableView view && view.isTableExpression())) {
            throw DbException.getUnsupportedException("WITH in a default, generated value or check");
        }
    }

    static void compile(SessionLocal session) {
        for (var schema : session.getDatabase().getAllSchemasNoMeta()) {
            for (var domain : schema.getAllDomains()) {
                compile(session, domain);
            }
            for (var table : schema.getAllTablesAndViews(null)) {
                for (var column : table.getColumns()) {
                    if (!column.isGenerated()) {
                        compile(session, column);
                    } else if (readsTables(column.getDefaultExpression(), table)) {
                        attempt(() -> {
                            var expression = parse(session, column.getDefaultExpression());
                            var before = column.getDefaultExpression();
                            column.setGeneratedExpression(expression);
                            try {
                                column.prepareExpressions(session);
                            } catch (DbException e) {
                                column.setGeneratedExpression(before);
                                throw e;
                            }
                        });
                    }
                }
            }
            for (var constraint : schema.getAllConstraints()) {
                compile(session, constraint);
            }
        }
    }

    private static void compile(SessionLocal session, ColumnTemplate column) {
        if (readsTables(column.getDefaultExpression(), null)) {
            attempt(() -> column.setDefaultExpression(session, parse(session, column.getDefaultExpression())));
        }
        if (readsTables(column.getOnUpdateExpression(), null)) {
            attempt(() -> column.setOnUpdateExpression(session, parse(session, column.getOnUpdateExpression())));
        }
    }

    private static void compile(SessionLocal session, Constraint constraint) {
        if (constraint instanceof ConstraintCheck check && readsTables(check.getExpression(), check.getTable())) {
            attempt(() -> {
                var filter = new TableFilter(session, check.getTable(), null, false, null, 0, null);
                var expression = parse(session, check.getExpression());
                expression.mapColumns(filter, 0, Expression.MAP_INITIAL);
                expression = expression.optimize(session);
                check.setExpression(expression);
                check.setTableFilter(filter);
            });
        } else if (constraint instanceof ConstraintDomain check && readsTables(check.getExpression(), null)) {
            attempt(() -> check.setExpression(session, new Parser(session).parseDomainConstraintExpression(
            check.getExpression().getSQL(HasSQL.DEFAULT_SQL_FLAGS))));
        }
    }

    private static Expression parse(SessionLocal session, Expression expression) {
        return new Parser(session).parseExpression(expression.getSQL(HasSQL.DEFAULT_SQL_FLAGS));
    }

    // One that cannot be compiled, as its view is invalid now, stays as it is
    private static void attempt(Runnable compilation) {
        try {
            compilation.run();
        } catch (DbException e) {
            // it fails, or not, as it did
        }
    }

    private static boolean readsTables(Expression expression, Table own) {
        if (expression == null || expression.isConstant()) {
            return false;
        }
        var dependencies = new HashSet<DbObject>();
        expression.isEverything(ExpressionVisitor.getDependenciesVisitor(dependencies));
        return dependencies.stream().anyMatch(d -> d instanceof Table && d != own);
    }
}
