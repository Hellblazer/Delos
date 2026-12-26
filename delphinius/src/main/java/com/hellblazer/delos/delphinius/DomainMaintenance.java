/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.delphinius;

import org.h2.api.Trigger;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Removes the mappings of a deleted subject, relation or object, however its row is deleted, also by a cascade, and
 * notes that a deletion took mappings or grants with it
 *
 * @author hal.hildebrand
 */
public class DomainMaintenance implements Trigger {

    private String type;

    @Override
    public void fire(Connection conn, Object[] oldRow, Object[] newRow) throws SQLException {
        var context = DSL.using(conn, SQLDialect.H2);
        if (type == null) {
            AbstractOracle.unstamped(context); // a grant row
        } else {
            // The row is gone already, but its edges are not: EDGE has no foreign key to it
            AbstractOracle.deleteNode(context, type, (Long) oldRow[0]);
        }
    }

    @Override
    public void init(Connection conn, String schemaName, String triggerName, String tableName, boolean before, int type)
    throws SQLException {
        assert !before && type == DELETE : "this is an after delete trigger";
        this.type = switch (tableName.toLowerCase()) {
            case "object" -> Oracle.OBJECT_TYPE;
            case "relation" -> Oracle.RELATION_TYPE;
            case "subject" -> Oracle.SUBJECT_TYPE;
            case "assertion" -> null;
            default -> throw new IllegalArgumentException("Unexpected value: " + tableName.toLowerCase());
        };
    }

}
