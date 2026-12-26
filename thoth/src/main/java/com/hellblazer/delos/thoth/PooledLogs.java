/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.LogsUnavailableException;
import com.hellblazer.delos.stereotomy.caching.CachingKERL;
import com.hellblazer.delos.stereotomy.db.UniKERLDirectPooled;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import com.hellblazer.delos.stereotomy.processing.UnmetSigningThresholdException;
import com.hellblazer.delos.stereotomy.processing.UnmetWitnessThresholdException;
import com.hellblazer.delos.thoth.LoggingOutputStream.LogLevel;
import liquibase.Liquibase;
import liquibase.Scope;
import liquibase.Scope.Attr;
import liquibase.database.core.H2Database;
import liquibase.exception.LiquibaseException;
import liquibase.resource.ClassLoaderResourceAccessor;
import liquibase.ui.ConsoleUIService;
import liquibase.ui.UIService;
import org.h2.jdbcx.JdbcConnectionPool;
import org.slf4j.LoggerFactory;

import java.io.PrintStream;
import java.sql.SQLException;

/**
 * Key event logs in a database that belongs to one node.
 *
 * @author hal.hildebrand
 */
public final class PooledLogs {

    private PooledLogs() {
    }

    /**
     * The logs in the database. The tables are made if it has none.
     *
     * @param pool - to another database than that of a {@link KerlDHT}, if the logs are the copy that a node goes by:
     *             others write to that one
     * @return the logs. They throw a {@link LogsUnavailableException} if the database fails
     */
    public static KERL.AppendKERL open(JdbcConnectionPool pool, DigestAlgorithm digestAlgorithm) {
        initialize(pool, "/stereotomy/initialize.xml");
        var logs = new UniKERLDirectPooled(pool, digestAlgorithm);
        return new CachingKERL(f -> {
            try (var kerl = logs.create()) {
                return f.apply(kerl);
            } catch (InvalidKeyEventException | UnmetSigningThresholdException | UnmetWitnessThresholdException e) {
                throw e;
            } catch (Exception e) {
                throw new LogsUnavailableException("Cannot use the key event logs", e);
            }
        }) {
            @Override
            public DigestAlgorithm getDigestAlgorithm() {
                return digestAlgorithm; // needs no connection
            }
        };
    }

    static void initialize(JdbcConnectionPool pool, String changes) {
        var service = (ConsoleUIService) Scope.getCurrentScope().get(Attr.ui, UIService.class);
        service.setOutputStream(
        new PrintStream(new LoggingOutputStream(LoggerFactory.getLogger("liquibase"), LogLevel.INFO)));
        try (var connection = pool.getConnection()) {
            var database = new H2Database();
            database.setConnection(new liquibase.database.jvm.JdbcConnection(connection));
            try (var liquibase = new Liquibase(changes, new ClassLoaderResourceAccessor(), database)) {
                liquibase.update((String) null);
            }
        } catch (SQLException | LiquibaseException e) {
            throw new IllegalStateException("Unable to initialize the schema: " + changes, e);
        }
    }
}
