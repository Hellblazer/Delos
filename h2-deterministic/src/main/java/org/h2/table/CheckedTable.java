/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package org.h2.table;

import org.h2.engine.SessionLocal;

/**
 * The table that a check is of. All columns in the check are of this table, so they are kept without its name and that of
 * its schema. With these the check could not be read any more once the table or the schema is renamed: neither by a member
 * that is started again, nor from a checkpoint.
 */
public final class CheckedTable extends TableFilter {
    /**
     * @param alias what the check calls the table, or null for its name
     */
    public CheckedTable(SessionLocal session, Table table, String alias) {
        super(session, table, alias, false, null, 0, null);
    }

    @Override
    public String getSchemaName() { // not hidden by the alias
        return getTable().getSchema().getName();
    }
}
