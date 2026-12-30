/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state.liquibase;

import deterministic.org.h2.util.DateTimeUtils;

import liquibase.Scope;
import liquibase.change.ColumnConfig;
import liquibase.changelog.ChangeSet;
import liquibase.changelog.StandardChangeLogHistoryService;
import liquibase.database.Database;
import liquibase.exception.DatabaseException;
import liquibase.executor.Executor;
import liquibase.executor.ExecutorService;
import liquibase.statement.core.SelectFromDatabaseChangeLogStatement;
import liquibase.statement.core.TagDatabaseStatement;

/**
 * @author hal.hildebrand
 *
 */
public class ReplicatedChangeLogHistoryService extends StandardChangeLogHistoryService {

    private String deploymentId;

    @Override
    public String getDeploymentId() {
        return this.deploymentId;
    }

    @Override
    public void resetDeploymentId() {
        this.deploymentId = null;
    }

    @Override
    public void generateDeploymentId() {
        if (this.deploymentId == null) {
            final var now = DateTimeUtils.now();
            // The column has 10 characters: in base 36, the microseconds of all blocks that the clock can count fit into them
            var micros = now.getEpochSecond() * 1_000_000 + now.getNano() / 1_000;
            this.deploymentId = String.format("%10s", Long.toString(micros, 36)).replace(' ', '0');
        }
    }

    @Override
    public void tag(final String tagString) throws DatabaseException {
        Database database = getDatabase();
        Executor executor = Scope.getCurrentScope().getSingleton(ExecutorService.class).getExecutor("jdbc", database);
        int totalRows = Scope.getCurrentScope()
                             .getSingleton(ExecutorService.class)
                             .getExecutor("jdbc", database)
                             .queryForInt(new SelectFromDatabaseChangeLogStatement(new ColumnConfig().setName("COUNT(*)",
                                                                                                              true)));
        if (totalRows == 0) {
            final var now = DateTimeUtils.now();
            String dateString = String.format("%s.%s", now.getEpochSecond(), now.getNano());
            ChangeSet emptyChangeSet = new ChangeSet(dateString, "liquibase", false, false, "liquibase-internal", null,
                                                     null, getDatabase().getObjectQuotingStrategy(), null);
            this.setExecType(emptyChangeSet, ChangeSet.ExecType.EXECUTED);
        }

        executor.execute(new TagDatabaseStatement(tagString));
        getDatabase().commit();

        final var ranChangeSets = this.getRanChangeSets();
        if (ranChangeSets != null && !ranChangeSets.isEmpty()) {
            ranChangeSets.get(ranChangeSets.size() - 1).setTag(tagString);
        }
    }
}
