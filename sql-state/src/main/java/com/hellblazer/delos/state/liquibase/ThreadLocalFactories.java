/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state.liquibase;

import liquibase.changelog.ChangeLogHistoryServiceFactory;
import liquibase.sqlgenerator.SqlGeneratorFactory;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Whether the classes of liquibase-modified are used, and not those of the same names in liquibase-core. Which ones are
 * loaded is up to the order of the class path. The ones of liquibase-core are shared by all threads, and each migration
 * resets them as it ends. A member that is migrating at that moment writes another history of its changes than the other
 * members do, and its checkpoints differ from theirs.
 *
 * @author hal.hildebrand
 */
public final class ThreadLocalFactories {

    private ThreadLocalFactories() {
    }

    /** @throws IllegalStateException if the classes of liquibase-core are used */
    public static void require() {
        require(ChangeLogHistoryServiceFactory.class, ChangeLogHistoryServiceFactory::getInstance);
        require(SqlGeneratorFactory.class, SqlGeneratorFactory::getInstance);
    }

    static void require(Class<?> factory, Supplier<?> instance) {
        var other = CompletableFuture.supplyAsync(instance::get, task -> Thread.ofVirtual().start(task)).join();
        if (other == instance.get()) {
            var source = factory.getProtectionDomain().getCodeSource();
            throw new IllegalStateException(
            "%s is shared by all threads, so members can end up with different states. It was loaded from: %s. Put liquibase-modified before liquibase-core on the class path".formatted(
            factory.getName(), source == null ? "an unknown place" : source.getLocation()));
        }
    }
}
