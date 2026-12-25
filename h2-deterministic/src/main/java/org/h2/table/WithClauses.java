/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package org.h2.table;

import org.h2.engine.DbObject;
import org.h2.util.HasSQL;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Gives the views in a script their WITH clause back. H2 keeps each query of the clause as a hidden view of its own, in the
 * schema and with its name, and has neither the clause nor the hidden views in a script.
 * <p>
 * A hidden view can stay when the view it was made for is dropped or replaced, or if that never read it, and then still
 * takes its name. Those are made again as well, by a view that is dropped at once.
 */
public final class WithClauses {

    /** The hidden views that are not in the script yet, each after those it reads */
    private final Map<TableView, String> left = new LinkedHashMap<>();
    private final List<Table>            tables;

    /**
     * @param tables - all of the database, in the order of {@link ViewOrder}
     */
    public WithClauses(List<Table> tables) {
        this.tables = tables;
        for (var table : tables) {
            if (table instanceof TableView view && view.isHidden() && view.isTableExpression() && !view.isInvalid()) {
                left.put(view, view.getSQL(HasSQL.DEFAULT_SQL_FLAGS));
            }
        }
    }

    /**
     * @return the statement that creates the view and the hidden ones it reads that are not in the script yet
     */
    public String createSQL(TableView view) {
        var sql = view.getCreateSQL();
        if (view.isInvalid()) {
            return sql; // it has the text it was created with
        }
        var read = new HashSet<TableView>();
        collect(view, read);
        if (read.isEmpty()) {
            return sql;
        }
        var query = sql.length() - view.getQuerySQL().length();
        return sql.substring(0, query) + take(read) + sql.substring(query);
    }

    /**
     * @return the statements that create the hidden views no view in the script reads
     */
    public List<String> leftSQL() {
        if (left.isEmpty()) {
            return List.of();
        }
        var schema = left.keySet().iterator().next().getSchema();
        var taken = new HashSet<String>();
        tables.stream().filter(table -> table.getSchema() == schema).map(DbObject::getName).forEach(taken::add);
        var name = "WITH_CLAUSES";
        while (taken.contains(name)) {
            name += "_";
        }
        var view = schema.getSQL(new StringBuilder(), HasSQL.DEFAULT_SQL_FLAGS).append(".\"").append(name).append('"');
        return List.of("CREATE VIEW " + view + " AS\n" + take(Set.copyOf(left.keySet())) + "SELECT 1",
                       "DROP VIEW " + view);
    }

    private void collect(TableView reader, Set<TableView> read) {
        left.forEach((view, name) -> {
            if (view != reader && reader.getQuerySQL().contains(name) && read.add(view)) {
                collect(view, read);
            }
        });
    }

    private String take(Set<TableView> views) {
        var clause = new StringBuilder("WITH RECURSIVE ");
        var first = true;
        for (var view : new ArrayList<>(left.keySet())) {
            if (!views.contains(view)) {
                continue;
            }
            clause.append(first ? "" : ",\n").append(left.remove(view)).append('(');
            Column.writeColumns(clause, view.getColumns(), HasSQL.DEFAULT_SQL_FLAGS);
            clause.append(") AS (\n").append(view.getQuerySQL()).append(')');
            first = false;
        }
        return clause.append('\n').toString();
    }
}
