/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.delphinius;

import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbc.JdbcConnection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The Oracle example of docs/API_REFERENCE.md. The text between "// example:x" and "// end:x" is the document's block "x";
 * ApiReferenceSyncTest in the model module fails when the two differ
 */
public class ApiReferenceExamplesTest {

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void oracle() throws Exception {
        final var url = "jdbc:h2:mem:api-reference-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=3";
        var database = new H2Database();
        database.setConnection(
        new liquibase.database.jvm.JdbcConnection(new JdbcConnection(url, new Properties(), "", "", false)));
        try (var liquibase = new Liquibase("/delphinius/initialize.xml", new ClassLoaderResourceAccessor(), database)) {
            liquibase.update((String) null);
        }
        var connection = new JdbcConnection(url, new Properties(), "", "", false);

        // example:oracle
        // connection: a database holding the delphinius schema (/delphinius/initialize.xml, Liquibase)
        Oracle oracle = new DirectOracle(connection);

        var documents = Oracle.namespace("Document");
        var users = Oracle.namespace("User");

        // Alice is one of the editors, and editors may edit document doc-1
        var alice = users.subject("alice");
        var editors = users.subject("editors");
        oracle.map(alice, editors).get();
        var doc1 = documents.object("doc-1", documents.relation("edit"));
        oracle.add(editors.assertion(doc1)).get();

        // Check authorization
        if (oracle.check(alice.assertion(doc1))) {
            System.out.println("Alice can edit the document");
        }

        // Everyone who can edit it, directly or through a mapping
        var whoCanEdit = oracle.expand(doc1);
        // end:oracle

        assertEquals(2, whoCanEdit.size());
    }
}
