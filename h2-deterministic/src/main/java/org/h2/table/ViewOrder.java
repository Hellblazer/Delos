/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package org.h2.table;

import org.h2.command.query.Query;
import org.h2.engine.DbObject;
import org.h2.expression.ExpressionVisitor;
import org.h2.util.HasSQL;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The order in which a script makes tables and views: the tables in the order they were created, then the views by name,
 * but each after those it reads. H2 goes by the ids alone, but altering a table makes another one, with an id after that
 * of the views on it, and a view that is made before its table stays invalid. The views are not taken by their ids, which
 * differ in a database restored from the script.
 * <p>
 * What a table or view reads is taken from the statement that creates it, where H2 writes each table with its schema and
 * in quotes. The visitor H2 has for this does not reach all of a query. But a domain or a sequence can have the name of a
 * table, so what the visitor does find decides where two would have to come before each other.
 */
public final class ViewOrder {

    private final Map<Table, String> statements = new HashMap<>();
    private final Map<Table, String> names      = new HashMap<>();
    private final Map<Table, Set<Table>> read   = new HashMap<>();
    private final List<Table>        ordered    = new ArrayList<>();
    private final Set<Table>         placed     = new LinkedHashSet<>();

    private ViewOrder(List<Table> tables) {
        for (var table : tables) {
            var sql = table.getCreateSQL();
            if (sql != null) { // as it is for the tables of the information schema
                statements.put(table, sql);
                names.put(table, table.getSQL(HasSQL.DEFAULT_SQL_FLAGS));
            }
        }
        ordered.addAll(tables);
        ordered.sort(Comparator.comparing(ViewOrder::isView)
                               .thenComparingInt(table -> isView(table) ? 0 : table.getId())
                               .thenComparing(table -> table.getSchema().getName())
                               .thenComparing(DbObject::getName));
    }

    public static void sort(List<Table> tables) {
        var order = new ViewOrder(tables);
        var started = new HashSet<Table>();
        order.ordered.forEach(table -> order.place(table, started));
        tables.clear();
        tables.addAll(order.placed);
    }

    private static boolean isView(Table table) {
        return table instanceof TableView || table instanceof MaterializedView;
    }

    private void place(Table table, Set<Table> started) {
        if (!started.add(table)) {
            return; // placed, or it reads itself
        }
        var statement = statements.get(table);
        if (statement != null) {
            for (var other : ordered) {
                var name = names.get(other);
                if (name != null && !started.contains(other) && statement.contains(name)
                    && !surelyReads(other, table, new HashSet<>())) {
                    place(other, started);
                }
            }
        }
        placed.add(table);
    }

    private boolean surelyReads(Table reader, Table table, Set<Table> seen) {
        if (!seen.add(reader)) {
            return false;
        }
        var found = read.computeIfAbsent(reader, this::found);
        return found.contains(table) || found.stream().anyMatch(other -> surelyReads(other, table, seen));
    }

    /**
     * What H2's visitor finds, and the statement names: the visitor also adds the tables that a foreign key of a table
     * refers to
     */
    private Set<Table> found(Table reader) {
        var found = new HashSet<DbObject>();
        if (reader instanceof MaterializedView view) {
            collect(view.getSelect(), found);
        } else if (reader instanceof TableView view) {
            collect(view.viewQuery, found);
        } else {
            for (var column : reader.getColumns()) {
                column.isEverything(ExpressionVisitor.getDependenciesVisitor(found));
            }
        }
        var tables = new HashSet<Table>();
        var statement = statements.get(reader);
        for (var object : found) {
            if (object instanceof Table table && table != reader && names.containsKey(table)
                && statement.contains(names.get(table))) {
                tables.add(table);
            }
        }
        return tables;
    }

    private static void collect(Query query, Set<DbObject> found) {
        if (query == null) {
            return; // the view is invalid
        }
        var here = new HashSet<DbObject>(query.getTables());
        query.isEverything(ExpressionVisitor.getDependenciesVisitor(here));
        for (var object : here) {
            if (found.add(object) && object instanceof QueryExpressionTable derived && !(object instanceof TableView)) {
                collect(derived.viewQuery, found);
            }
        }
    }
}
