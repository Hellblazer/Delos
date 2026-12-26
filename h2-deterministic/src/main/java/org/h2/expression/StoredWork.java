/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package org.h2.expression;

import com.hellblazer.delos.h2.SenderSql;
import com.hellblazer.delos.h2.Work;
import org.h2.engine.SessionLocal;
import org.h2.util.HasSQL;

/**
 * The work of an expression that a table or a domain keeps, as a check, a default or a generated value. It is executed for
 * each row that is written, and the statement that does so does not show how long it is. The length is that of the text in
 * the present schema, as a member that has restored a checkpoint has made the expression from that.
 */
public final class StoredWork {
    private long steps;
    private long measured = -1;

    /** The expression is executed */
    public void count(SessionLocal session, Expression expression) {
        if (expression == null || SenderSql.CURRENT.get() == null) {
            return;
        }
        var present = session.getDatabase().getModificationMetaId();
        if (measured != present) {
            steps = 1 + (expression.getSQL(HasSQL.DEFAULT_SQL_FLAGS).length() >> 10);
            measured = present;
        }
        Work.steps(steps);
    }
}
