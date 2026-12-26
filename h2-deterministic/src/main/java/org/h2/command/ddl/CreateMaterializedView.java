/*
 * Copyright 2004-2023 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (https://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package org.h2.command.ddl;

import org.h2.command.CommandInterface;
import org.h2.command.query.Query;
import org.h2.engine.SessionLocal;
import org.h2.message.DbException;
import org.h2.schema.Schema;

/**
 * This class represents the statement CREATE MATERIALIZED VIEW
 */
public class CreateMaterializedView extends SchemaOwnerCommand {

    /** Re-use the CREATE TABLE functionality to avoid duplicating a bunch of logic */
    private final CreateTable createTable;
    private boolean orReplace;
    private boolean ifNotExists;
    private String viewName;
    private String comment;
    private Query select;
    private String selectSQL;

    public CreateMaterializedView(SessionLocal session, Schema schema) {
        super(session, schema);
        createTable = new CreateTable(session, schema);
    }

    public void setViewName(String name) {
        this.viewName = name;
        this.createTable.setTableName(name + "$1");
    }

    public void setComment(String comment) {
        this.comment = comment;
    }

    public void setSelectSQL(String selectSQL) {
        this.selectSQL = selectSQL;
    }

    public void setIfNotExists(boolean ifNotExists) {
        this.ifNotExists = ifNotExists;
        this.createTable.setIfNotExists(ifNotExists);
    }

    public void setSelect(Query query) {
        this.select = query;
        this.createTable.setQuery(query);
    }

    public void setOrReplace(boolean orReplace) {
        this.orReplace = orReplace;
    }

    @Override
    long update(Schema schema) {
        // Delos: H2 can't restore one from a script, so there could be no checkpoint from then on
        throw DbException.getUnsupportedException("MATERIALIZED VIEW");
    }

    @Override
    public int getType() {
        return CommandInterface.CREATE_MATERIALIZED_VIEW;
    }

}
