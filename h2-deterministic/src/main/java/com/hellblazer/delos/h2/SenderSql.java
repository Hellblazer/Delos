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
import org.h2.mode.PgCatalogTable;
import org.h2.result.SearchRow;
import org.h2.schema.Schema;
import org.h2.schema.Sequence;
import org.h2.table.Column;
import org.h2.table.MetaTable;
import org.h2.table.Table;

import java.util.Set;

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
 * @param work        what the transaction has cost, and how much it may
 * @author hal.hildebrand
 */
public record SenderSql(String reserved, boolean codeAllowed, Work work) {

    public static final ThreadLocal<SenderSql> CURRENT = new ThreadLocal<>();

    private static final ThreadLocal<Boolean> OWN_STATEMENT = ThreadLocal.withInitial(() -> false);

    private static final Set<String> OF_ONE_MEMBER = Set.of("COLLATIONS", "IN_DOUBT", "LOCKS", "QUERY_STATISTICS",
                                                            "SESSIONS", "SESSION_STATE", "SETTINGS");

    private static final Set<String> OWN_COLUMNS = Set.of("CATALOG_NAME", "LAST_MODIFICATION", "STORAGE_TYPE");

    /** What says how a statement is read and what it means. The other settings are of the process, its memory and its time */
    private static final Set<String> SETTINGS = Set.of("@", "BUILTIN_ALIAS_OVERRIDE", "COLLATION",
                                                       "DEFAULT_NULL_ORDERING", "IGNORECASE", "IGNORE_CATALOGS",
                                                       "MAX_LENGTH_INPLACE_LOB", "MODE", "NON_KEYWORDS",
                                                       "REFERENTIAL_INTEGRITY", "SCHEMA", "SCHEMA_SEARCH_PATH",
                                                       "TIME ZONE", "TRUNCATE_LARGE_LENGTH", "VARIABLE_BINARY");

    /**
     * Refuse a setting that is of the process: one makes each statement wait, another ends it by the clock, and with a
     * third the rows of a result are not counted. Migrations of a group that allows code may use them
     */
    public static void sets(String setting) {
        if (!SETTINGS.contains(setting)) {
            bringsCode("SET " + setting);
        }
    }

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
     * Whether a statement of a transaction is told that there is no such sequence. One that was made for a column goes with
     * the column, and has another name on a member that has restored a checkpoint
     */
    public static boolean hides(Sequence sequence) {
        return sequence.getBelongsToTable() && CURRENT.get() != null && !OWN_STATEMENT.get();
    }

    /**
     * Begin or end a statement that the database writes to carry out one of a transaction
     *
     * @return what it was before
     */
    public static boolean ownStatement(boolean own) {
        boolean was = OWN_STATEMENT.get();
        OWN_STATEMENT.set(own);
        return was;
    }

    /** Refuse a clause that only the database writes, for itself. A checkpoint does not keep what it says of an object */
    public static void writesInternal(String clause) {
        ends(clause);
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

    /** Refuse the tables that say how this member is set up and what it is doing now, unless Java code is allowed */
    public static void readsCatalogue(MetaTable table) {
        if (CURRENT.get() != null && (OF_ONE_MEMBER.contains(table.getName()) || table instanceof PgCatalogTable)) {
            bringsCode(table.getSchema().getName() + "." + table.getName());
        }
    }

    /**
     * Refuse a function that tells of the process, the files or the session of this member, of the name of its database, or
     * of the numbers it has given to what is in it, unless Java code is allowed: migrations use some of them
     */
    public static void readsMember(String function) {
        bringsCode(function);
    }

    /**
     * Refuse the columns with the name of the database, which each member gives its own, with its count of changes, and with
     * whether it is on disk, unless Java code is allowed: migrations read them
     */
    public static void readsCatalogue(Column column) {
        if (CURRENT.get() != null && column.getTable() instanceof MetaTable) {
            var name = column.getName();
            if (name.endsWith("_CATALOG") || OWN_COLUMNS.contains(name)) {
                bringsCode("The column " + name + " of INFORMATION_SCHEMA");
            }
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
