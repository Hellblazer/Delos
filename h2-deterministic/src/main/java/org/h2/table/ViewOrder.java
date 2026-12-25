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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The order in which a script makes tables and views: tables first, in the order they were created, then each view after
 * those it selects from. H2 goes by the ids alone, but altering a table makes another one, with an id after that of the
 * views on it, and a view that is made before its table stays invalid. The order of the views depends only on what they
 * select from and on their names, so that it is the same in a database restored from the script.
 */
public final class ViewOrder {

    private final Map<Table, Integer> levels = new HashMap<>();

    private ViewOrder() {
    }

    public static void sort(List<Table> tables) {
        var order = new ViewOrder();
        tables.sort(Comparator.<Table>comparingInt(order::level)
                              .thenComparingInt(table -> isView(table) ? 0 : table.getId())
                              .thenComparing(table -> table.getSchema().getName())
                              .thenComparing(Table::getName));
    }

    private static boolean isView(Table table) {
        return table instanceof TableView || table instanceof MaterializedView;
    }

    /** 0 for a table, and for a view one more than the highest of the views it selects from */
    private int level(Table table) {
        if (!isView(table)) {
            return 0;
        }
        var known = levels.get(table);
        if (known != null) {
            return known;
        }
        levels.put(table, 1); // for one that selects from itself
        var level = 1;
        for (var view : selectedFrom(table)) {
            level = Math.max(level, 1 + level(view));
        }
        levels.put(table, level);
        return level;
    }

    private static Set<Table> selectedFrom(Table table) {
        var views = new HashSet<Table>();
        var seen = new HashSet<DbObject>();
        seen.add(table);
        collect(table instanceof MaterializedView view ? view.getSelect() : ((TableView) table).viewQuery, views, seen);
        return views;
    }

    private static void collect(Query query, Set<Table> views, Set<DbObject> seen) {
        if (query == null) {
            return; // the view is invalid
        }
        var found = new HashSet<DbObject>(query.getTables());
        // those of the queries in its conditions and columns
        query.isEverything(ExpressionVisitor.getDependenciesVisitor(found));
        for (var object : new ArrayList<>(found)) {
            if (!(object instanceof Table table) || !seen.add(table)) {
                continue;
            }
            if (isView(table) && !table.isTableExpression()) {
                views.add(table);
            } else if (table instanceof QueryExpressionTable derived) {
                collect(derived.viewQuery, views, seen);
            }
        }
    }
}
