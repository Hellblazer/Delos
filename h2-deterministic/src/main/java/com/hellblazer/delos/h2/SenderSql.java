/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.h2;

import org.h2.api.ErrorCode;
import org.h2.message.DbException;
import org.h2.result.SearchRow;
import org.h2.schema.Schema;
import org.h2.table.Table;

/**
 * What the SQL of a sender may not do. It is in force on the thread that executes the sender's transaction, for as long
 * as {@link #CURRENT} has a value, and the commands of the database ask it themselves. So it does not matter how a
 * statement gets there: from a batch, a call, a procedure, a trigger, a migration or EXECUTE IMMEDIATE.
 * <p>
 * All members execute the same transactions, so what ends the state of one ends the state of all, and a restart executes
 * it again.
 *
 * @param reserved    the name of the schema that no sender changes. Reading it is allowed
 * @param codeAllowed true if the SQL may bring Java code, which runs in the process of every member, and use files
 * @author hal.hildebrand
 */
public record SenderSql(String reserved, boolean codeAllowed) {

    public static final ThreadLocal<SenderSql> CURRENT = new ThreadLocal<>();

    /** Refuse a change of the schema, or of what is in it, if it is the reserved one */
    public static void changes(Schema schema) {
        var rules = CURRENT.get();
        if (rules != null && schema != null && rules.reserved.equals(schema.getName())) {
            throw DbException.get(ErrorCode.NOT_ENOUGH_RIGHTS_FOR_1, schema.getTraceSQL());
        }
    }

    /** Refuse a statement that ends the database, or keeps the members from going on with it */
    public static void ends(String statement) {
        if (CURRENT.get() != null) {
            throw DbException.getUnsupportedException(statement + " in a transaction");
        }
    }

    /**
     * Refuse what reads or writes files of the members or connects to another database, unless Java code is allowed. The
     * members do not have the same files, and the driver of a connection can run code
     */
    public static void reachesOutside(String statement) {
        bringsCode(statement);
    }

    /**
     * Refuse the row ids of a table that has none of its own. If its primary key is not the row id, the members number the
     * rows, and one that restores a checkpoint numbers them from 1 again
     */
    public static void usesRowId(Table table) {
        if (CURRENT.get() != null && table.getMainIndexColumn() == SearchRow.ROWID_INDEX) {
            throw DbException.getUnsupportedException("_ROWID_ that is not the primary key, in a transaction");
        }
    }

    /** Refuse a statement that brings Java code, unless that is allowed */
    public static void bringsCode(String statement) {
        var rules = CURRENT.get();
        if (rules != null && !rules.codeAllowed) {
            throw DbException.getUnsupportedException(statement + " after the genesis");
        }
    }
}
