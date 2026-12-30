/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.h2;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.h2.message.DbException;

/**
 * The failures of a batch. H2 keeps those of all its statements, so how many there are is up to the sender.
 */
public class BatchFailures {

    private static final int MAX_FAILURES = 11;

    private final List<SQLException> kept = new ArrayList<>();

    /**
     * A statement of the batch has failed. If it was the member that failed, nothing more is executed
     */
    public void add(Exception failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof VirtualMachineError) {
                throw DbException.convert(failure);
            }
        }
        Work.steps(100); // it may be written to the log, with where it comes from
        if (kept.size() < MAX_FAILURES) {
            kept.add(DbException.toSQLException(failure));
        }
    }

    /** The first ones, in the order of the batch */
    public List<SQLException> kept() {
        return kept;
    }

    /** The first one with the others after it, or null */
    public SQLException chained() {
        for (int i = 1; i < kept.size(); i++) {
            kept.get(i - 1).setNextException(kept.get(i));
        }
        return kept.isEmpty() ? null : kept.get(0);
    }
}
