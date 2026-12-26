/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package org.h2.engine;

import org.h2.expression.Expression;
import org.h2.message.DbException;
import org.h2.util.HasSQL;

import java.util.regex.Pattern;

/**
 * The defaults, generated values and checks that a database keeps. As in the SQL standard, a default has no query, and as
 * in most databases neither has a check. H2 takes them, but keeps the plan of the query, writes that plan to a script, and
 * does not follow the tables and views that it reads: once one of them has another name, or is replaced, the database may
 * not open again, and a checkpoint may not be restored.
 */
public final class StoredExpressions {

    /* A literal or a quoted name is one token, so what is in it is not read. Every query is written with one of the words */
    private static final Pattern QUERY = Pattern.compile("'(?:[^']++|'')*+'|\"(?:[^\"]++|\"\")*+\"|\\b(SELECT|VALUES)\\b");

    private StoredExpressions() {
    }

    /** By the text, as that is what is kept, and what has to be read again. Not all expressions show what is in them */
    public static void refuseQuery(Expression expression) {
        var token = QUERY.matcher(expression.getSQL(HasSQL.DEFAULT_SQL_FLAGS));
        while (token.find()) {
            if (token.group(1) != null) {
                throw DbException.getUnsupportedException("A query in a default, generated value or check");
            }
        }
    }
}
