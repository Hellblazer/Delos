/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package org.h2.engine;

import org.h2.expression.ArrayConstructorByQuery;
import org.h2.expression.Expression;
import org.h2.expression.ExpressionVisitor;
import org.h2.expression.Subquery;
import org.h2.expression.condition.ConditionInQuery;
import org.h2.expression.condition.ExistsPredicate;
import org.h2.expression.condition.UniquePredicate;
import org.h2.message.DbException;
import org.h2.table.Table;

import java.util.HashSet;

/**
 * The defaults, generated values and checks that a database keeps. As in the SQL standard, a default has no query, and as
 * in most databases neither has a check. H2 takes them, but keeps the plan of the query, writes that plan to a script, and
 * does not follow the tables and views that it reads: once one of them has another name, or is replaced, the database may
 * not open again, and a checkpoint may not be restored.
 */
public final class StoredExpressions {

    private StoredExpressions() {
    }

    /**
     * @param own the table the expression is part of, or null
     */
    public static void refuseQuery(Expression expression, Table own) {
        var dependencies = new HashSet<DbObject>();
        if (!hasQuery(expression)) {
            expression.isEverything(ExpressionVisitor.getDependenciesVisitor(dependencies));
        }
        if (hasQuery(expression) || dependencies.stream().anyMatch(d -> d instanceof Table && d != own)) {
            throw DbException.getUnsupportedException("A query in a default, generated value or check");
        }
    }

    private static boolean hasQuery(Expression expression) {
        if (expression instanceof Subquery || expression instanceof ArrayConstructorByQuery
            || expression instanceof ConditionInQuery || expression instanceof ExistsPredicate
            || expression instanceof UniquePredicate) {
            return true;
        }
        for (int i = 0; i < expression.getSubexpressionCount(); i++) {
            if (hasQuery(expression.getSubexpression(i))) {
                return true;
            }
        }
        return false;
    }
}
