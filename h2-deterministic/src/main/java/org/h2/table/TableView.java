/*
 * Copyright 2004-2026 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (https://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package org.h2.table;

import com.hellblazer.delos.h2.Work;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

import org.h2.api.ErrorCode;
import org.h2.command.Parser;
import org.h2.command.Prepared;
import org.h2.command.QueryScope;
import org.h2.command.query.AllColumnsForPlan;
import org.h2.command.query.Query;
import org.h2.engine.Database;
import org.h2.engine.SessionLocal;
import org.h2.index.Index;
import org.h2.index.QueryExpressionIndex;
import org.h2.index.RegularQueryExpressionIndex;
import org.h2.message.DbException;
import org.h2.result.SortOrder;
import org.h2.schema.Schema;
import org.h2.util.StringUtils;
import org.h2.util.Utils;
import org.h2.value.TypeInfo;

/**
 * A view is a virtual table that is defined by a query.
 * @author Thomas Mueller
 * @author Nicolas Fortin, Atelier SIG, IRSTV FR CNRS 24888
 */
public final class TableView extends QueryExpressionTable {

    private String querySQL;
    private Column[] columnTemplates;
    private DbException createException;
    /** Delos: how high the tree of the query is, with the views that it reads */
    private int height;
    /** Delos: how often the views and derived tables that it reads are planned for one plan of its query */
    private int plans;
    private long planning;
    /** Delos: the tables and views that its text names */
    private LinkedHashSet<Table> read = new LinkedHashSet<>();
    /** Delos: the version of the schema that these three are of */
    private long measured = -1;
    /** Delos: its query is being compiled, and was asked for again meanwhile */
    private boolean compiling;
    private boolean leadsBack;

    public TableView(Schema schema, int id, String name, String querySQL, Column[] columnTemplates,
            SessionLocal session) {
        super(schema, id, name);
        init(querySQL, columnTemplates, session);
    }

    @Override
    protected QueryExpressionIndex createIndex(SessionLocal session, int[] masks) {
        return new RegularQueryExpressionIndex(this, querySQL, null, session, masks);
    }

    /**
     * Try to replace the SQL statement of the view and re-compile this and all
     * dependent views.
     *
     * @param querySQL the SQL statement
     * @param newColumnTemplates the columns
     * @param session the session
     * @param force if errors should be ignored
     */
    public void replace(String querySQL,  Column[] newColumnTemplates, SessionLocal session, boolean force) {
        if (leadsBack(querySQL)) {
            throw DbException.getUnsupportedException("the view " + getTraceSQL() + " reading itself");
        }
        String oldQuerySQL = this.querySQL;
        Column[] oldColumnTemplates = this.columnTemplates;
        init(querySQL, newColumnTemplates, session);
        DbException e = recompile(session, force, true);
        if (e != null) {
            init(oldQuerySQL, oldColumnTemplates, session);
            recompile(session, true, false);
            throw e;
        }
    }

    private synchronized void init(String querySQL, Column[] columnTemplates, SessionLocal session) {
        this.querySQL = querySQL;
        this.columnTemplates = columnTemplates;
        initColumnsAndTables(session);
    }

    /**
     * Delos: whether what this query reads, or what that reads, is this view. Compiling such a view does not end, nor does
     * compiling those that read it
     */
    private boolean leadsBack(String sql) {
        leadsBack = false;
        database.forgetMeasures();
        database.aside(session -> {
            try {
                compileViewQuery(session, sql);
            } catch (DbException e) {
                // then the view will be invalid, and those that read it
            }
        });
        database.forgetMeasures();
        return leadsBack;
    }

    /** Delos: count again what the view takes, when that is asked for */
    public void forgetMeasure() {
        measured = -1;
    }

    private Query compileViewQuery(SessionLocal session, String sql) {
        if (compiling) {
            leadsBack = true;
            throw DbException.get(ErrorCode.VIEW_IS_INVALID_2, getTraceSQL(), "it reads itself");
        }
        boolean outer = compiling;
        compiling = true;
        try {
            Query[] compiled = { null };
            long steps = Work.apart(false, () -> compiled[0] = compileQuery(session, sql));
            // what its constants take is taken again for each plan of it
            planning += Math.max(0, steps - Work.stepsOfPlanning(planning)) << 8;
            return compiled[0];
        } finally {
            compiling = outer;
        }
    }

    private Query compileQuery(SessionLocal session, String sql) {
        Prepared p;
        session.setParsingCreateView(true);
        try {
            Parser parser = new Parser(session);
            parser.limitNesting();
            parser.setRightsChecked(false);
            parser.setLiteralsChecked(false);
            p = parser.prepare(sql);
            height = parser.getHeight();
            plans = parser.getPlans();
            planning = parser.getPlanning();
            read = parser.getRead();
            measured = database.getModificationMetaId();
        } finally {
            session.setParsingCreateView(false);
        }
        if (!(p instanceof Query)) {
            throw DbException.getSyntaxError(sql, 0);
        }
        return (Query) p;
    }

    /**
     * Re-compile the view query and all views that depend on this object.
     *
     * @param session the session
     * @param force if exceptions should be ignored
     * @param clearIndexCache if we need to clear view index cache
     * @return the exception if re-compiling this or any dependent view failed
     *         (only when force is disabled)
     */
    public synchronized DbException recompile(SessionLocal session, boolean force, boolean clearIndexCache) {
        try {
            compileViewQuery(session, querySQL);
        } catch (DbException e) {
            if (!force) {
                return e;
            }
        }
        ArrayList<TableView> dependentViews = new ArrayList<>(getDependentViews());
        initColumnsAndTables(session);
        for (TableView v : dependentViews) {
            DbException e = v.recompile(session, force, false);
            if (e != null && !force) {
                return e;
            }
        }
        if (clearIndexCache) {
            clearIndexCaches(database);
        }
        return force ? null : createException;
    }

    private void initColumnsAndTables(SessionLocal session) {
        Column[] cols;
        removeCurrentViewFromOtherTables();
        try {
            Query compiledQuery = compileViewQuery(session, querySQL);
            String plan = compiledQuery.getPlanSQL(DEFAULT_SQL_FLAGS);
            if (!database.isStarting()) {
                // Delos: the plan has the values of constant expressions. While the database is opened a domain may not
                // have its checks yet, and what is invalid would stay valid. See settle
                boolean changed = !plan.equals(this.querySQL);
                this.querySQL = plan;
                if (changed) {
                    // it was invalid before. What reads it takes what the text takes that a checkpoint has
                    forgetMeasure();
                }
            }
            // Delos: H2 takes those of the query alone, and not those of the queries inside of it. When one of these changed,
            // the view kept its old columns until the database was opened again
            read.addAll(compiledQuery.getTables());
            tables = new ArrayList<>(read);
            cols = initColumns(session, columnTemplates, compiledQuery, false, false);
            createException = null;
            viewQuery = compiledQuery;
            if (columnTemplates == null && getId() != 0) {
                // Delos: the names are written with the view, so they are the same when it is compiled again
                columnTemplates = new Column[cols.length];
                for (int i = 0; i < cols.length; i++) {
                    columnTemplates[i] = new Column(cols[i].getName(), TypeInfo.TYPE_UNKNOWN);
                }
            }
        } catch (DbException e) {
            if (e.getErrorCode() == ErrorCode.COLUMN_ALIAS_IS_NOT_SPECIFIED_1) {
                throw e;
            }
            e.addSQL(getCreateSQL());
            createException = e;
            // If it can't be compiled, then it's a 'zero column table'
            // this avoids problems when creating the view when opening the
            // database.
            tables = Utils.newSmallArrayList();
            cols = new Column[0];
        }
        setColumns(cols);
        if (getId() != 0) {
            addDependentViewToTables();
        }
    }

    /** Delos: compile this view, and not those that read it, when all that it can read is there */
    public synchronized void settle(SessionLocal session) {
        initColumnsAndTables(session);
    }

    /**
     * Delos: whether what the view reads is there, which it need not be after a statement that renames or drops it
     */
    public boolean compiles(SessionLocal session) {
        try {
            compileViewQuery(session, querySQL);
            return true;
        } catch (DbException e) {
            return false;
        }
    }

    /**
     * Delos: a member that has restored a checkpoint has compiled the views in another order than one that has seen each
     * change of the schema. So what is counted is of the present schema, not of the one when the view was compiled
     */
    private void measure() {
        if (measured == database.getModificationMetaId()) {
            return;
        }
        boolean[] compiles = { false };
        if (!isInvalid()) {
            database.aside(session -> compiles[0] = compiles(session));
        }
        if (!compiles[0]) {
            height = 0;
            plans = 0;
            planning = 0;
            measured = database.getModificationMetaId();
        }
    }

    /** Delos: how high the tree of the query is, with the views that it reads */
    public int getHeight() {
        measure();
        return height;
    }

    /** Delos: how often the views and derived tables that it reads are planned for one plan of its query */
    public int getPlans() {
        measure();
        return plans;
    }

    /** Delos: the work of planning its query, with the views and derived tables that it reads */
    public long getPlanning() {
        measure();
        return planning;
    }

    /**
     * Check if this view is currently invalid.
     *
     * @return true if it is
     */
    public boolean isInvalid() {
        return createException != null;
    }

    @Override
    public Query getTopQuery() {
        return null;
    }

    @Override
    public String getDropSQL() {
        return getSQL(new StringBuilder("DROP VIEW IF EXISTS "), DEFAULT_SQL_FLAGS).append(" CASCADE").toString();
    }

    @Override
    public String getCreateSQLForCopy(Table table, String quotedName) {
        return getCreateSQL(false, true, quotedName);
    }


    @Override
    public String getCreateSQL() {
        return getCreateSQL(false, true);
    }

    /**
     * Generate "CREATE" SQL statement for the view.
     *
     * @param orReplace if true, then include the OR REPLACE clause
     * @param force if true, then include the FORCE clause
     * @return the SQL statement
     */
    public String getCreateSQL(boolean orReplace, boolean force) {
        return getCreateSQL(orReplace, force, getSQL(DEFAULT_SQL_FLAGS));
    }

    private String getCreateSQL(boolean orReplace, boolean force, String quotedName) {
        StringBuilder builder = new StringBuilder("CREATE ");
        if (orReplace) {
            builder.append("OR REPLACE ");
        }
        if (force) {
            builder.append("FORCE ");
        }
        builder.append("VIEW ");
        builder.append(quotedName);
        if (comment != null) {
            builder.append(" COMMENT ");
            StringUtils.quoteStringSQL(builder, comment);
        }
        if (columns != null && columns.length > 0) {
            builder.append('(');
            Column.writeColumns(builder, columns, DEFAULT_SQL_FLAGS);
            builder.append(')');
        } else if (columnTemplates != null) {
            builder.append('(');
            Column.writeColumns(builder, columnTemplates, DEFAULT_SQL_FLAGS);
            builder.append(')');
        }
        return builder.append(" AS\n").append(querySQL).toString();
    }

    @Override
    public boolean canDrop() {
        return true;
    }

    @Override
    public TableType getTableType() {
        return TableType.VIEW;
    }

    @Override
    public void removeChildrenAndResources(SessionLocal session) {
        removeCurrentViewFromOtherTables();
        super.removeChildrenAndResources(session);
        querySQL = null;
        clearIndexCaches(database);
        invalidate();
    }

    /**
     * Clear the cached indexes for all sessions.
     *
     * @param database the database
     */
    public static void clearIndexCaches(Database database) {
        for (SessionLocal s : database.getSessions(true)) {
            s.clearViewIndexCache();
        }
    }

    public String getQuerySQL() {
        return querySQL;
    }

    @Override
    public QueryScope getQueryScope() {
        return null;
    }

    @Override
    public Index getScanIndex(SessionLocal session, int[] masks,
            TableFilter[] filters, int filter, SortOrder sortOrder,
            AllColumnsForPlan allColumnsSet) {
        if (createException != null) {
            String msg = createException.getMessage();
            throw DbException.get(ErrorCode.VIEW_IS_INVALID_2, createException, getTraceSQL(), msg);
        }
        return super.getScanIndex(session, masks, filters, filter, sortOrder, allColumnsSet);
    }

    @Override
    public long getMaxDataModificationId() {
        if (createException != null || viewQuery == null) {
            return Long.MAX_VALUE;
        }
        return super.getMaxDataModificationId();
    }

    private void removeCurrentViewFromOtherTables() {
        if (tables != null) {
            for (Table t : tables) {
                t.removeDependentView(this);
            }
            tables.clear();
        }
    }

    private void addDependentViewToTables() {
        for (Table t : tables) {
            t.addDependentView(this);
        }
    }

    @Override
    public boolean isDeterministic() {
        if (viewQuery == null) {
            return false;
        }
        return super.isDeterministic();
    }

    public List<Table> getTables() {
        return tables;
    }

}
