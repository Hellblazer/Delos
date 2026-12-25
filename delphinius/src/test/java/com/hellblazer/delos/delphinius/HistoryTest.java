/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.delphinius;

import com.hellblazer.delos.delphinius.Oracle.Assertion;
import com.hellblazer.delos.delphinius.Oracle.ContentChangeDenialReason;
import com.hellblazer.delos.delphinius.Oracle.Namespace;
import com.hellblazer.delos.delphinius.Oracle.Relation;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbc.JdbcConnection;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Granting again does not change what the past was
 *
 * @author hal.hildebrand
 */
public class HistoryTest {

    private final AtomicLong   now = new AtomicLong(1);
    private       DirectOracle oracle;
    private       Namespace    ns;
    private       Relation     viewer;
    private       Assertion    view;

    @BeforeEach
    public void before() throws Exception {
        var url = String.format("jdbc:h2:mem:history-test-%s;DB_CLOSE_DELAY=3", UUID.randomUUID());
        var setup = new JdbcConnection(url, new Properties(), "", "", false);
        var database = new H2Database();
        database.setConnection(new liquibase.database.jvm.JdbcConnection(setup));
        try (var liquibase = new Liquibase("/delphinius/initialize.xml", new ClassLoaderResourceAccessor(), database)) {
            liquibase.update((String) null);
        }
        oracle = new DirectOracle(new JdbcConnection(url, new Properties(), "", "", false),
                                  () -> ULong.valueOf(now.get()));
        ns = Oracle.namespace("history");
        viewer = ns.relation("viewer");
        view = ns.subject("alice", viewer).assertion(ns.object("doc", viewer));
    }

    @Test
    public void theTimeBetweenARevocationAndTheNextGrantStaysWithoutAccess() throws Exception {
        assertTrue(grantAt(1));
        revokeAt(5);
        assertTrue(grantAt(9));
        assertFalse(grantAt(10), "already granted");
        now.set(11);

        assertTrue(checkAt(1));
        assertTrue(checkAt(4));
        assertFalse(checkAt(5));
        assertFalse(checkAt(7));
        assertTrue(checkAt(9));
        assertTrue(oracle.check(view));

        revokeAt(12);
        now.set(20);
        assertTrue(checkAt(4));
        assertFalse(checkAt(7));
        assertTrue(checkAt(10));
        assertFalse(checkAt(12));
        assertFalse(oracle.check(view));
        assertEquals(List.of(), oracle.read(view.object()));
    }

    @Test
    public void severalGrantsOfOneThingAreReadAsOne() throws Exception {
        for (int time = 1; time < 7; time += 2) {
            grantAt(time);
            revokeAt(time + 1);
        }
        grantAt(7);

        assertEquals(List.of(view.subject()), oracle.read(view.object()));
        assertEquals(List.of(view.object()), oracle.read(view.subject()));
        assertEquals(List.of(view.subject()), oracle.expand(view.object()));
        assertEquals(List.of(view.object()), oracle.expand(view.subject()));
    }

    @Test
    public void aGrantAtTheTimeOfARevocationIsTheLastWord() throws Exception {
        grantAt(3);
        revokeAt(3);
        now.set(4);
        assertFalse(checkAt(3));
        assertFalse(oracle.check(view));

        assertTrue(grantAt(5));
        revokeAt(8);
        assertTrue(grantAt(8));
        assertTrue(checkAt(7));
        assertTrue(checkAt(8));
        assertTrue(oracle.check(view));

        revokeAt(8);
        assertTrue(checkAt(7));
        assertFalse(checkAt(8));
        assertFalse(oracle.check(view));
    }

    @Test
    public void aTokenFromTheTimeWithoutAccessIsRefused() throws Exception {
        var edit = view.subject().assertion(ns.object("doc", ns.relation("editor")));
        grantAt(1);
        revokeAt(5);
        now.set(7);
        var zookie = ULong.valueOf(7);
        now.set(9);
        grantAt(9);
        oracle.add(edit).get();

        var result = oracle.checkContentChange(view, edit, zookie);

        assertFalse(result.authorized());
        assertEquals(ContentChangeDenialReason.READ_ACCESS_REVOKED, result.reason());
    }

    @Test
    public void deletingTakesTheWholeHistory() throws Exception {
        grantAt(1);
        revokeAt(2);
        grantAt(3);
        revokeAt(4);
        grantAt(5);

        oracle.delete(view.subject()).get();
        // the grants went with the subject, so what they were can no longer be told
        assertThrows(PastCheckRefusedException.class, () -> checkAt(3));
        assertTrue(grantAt(6));
        assertTrue(oracle.check(view));
        oracle.delete(ns).get();
        assertFalse(oracle.check(view));
    }

    private boolean checkAt(long time) throws Exception {
        return oracle.check(view, ULong.valueOf(time));
    }

    private boolean grantAt(long time) throws Exception {
        now.set(time);
        return oracle.add(view).get().added();
    }

    private void revokeAt(long time) throws Exception {
        now.set(time);
        oracle.delete(view).get();
    }
}
