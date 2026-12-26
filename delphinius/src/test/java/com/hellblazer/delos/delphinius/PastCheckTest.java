/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.delphinius;

import com.hellblazer.delos.delphinius.Oracle.Assertion;
import com.hellblazer.delos.delphinius.Oracle.Namespace;
import com.hellblazer.delos.delphinius.Oracle.Object;
import com.hellblazer.delos.delphinius.Oracle.Relation;
import com.hellblazer.delos.delphinius.Oracle.Subject;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbc.JdbcConnection;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A check for a past time answers only what does not depend on how things were then
 *
 * @author hal.hildebrand
 */
public class PastCheckTest {

    private final AtomicLong     now = new AtomicLong(1);
    private       JdbcConnection connection;
    private       DirectOracle   oracle;
    private       Namespace      ns;
    private       Relation       member;
    private       Relation       viewer;
    private       Subject        alice;
    private       Subject        team;
    private       Object         doc;

    @BeforeEach
    public void before() throws Exception {
        var url = String.format("jdbc:h2:mem:past-check-test-%s;DB_CLOSE_DELAY=3", UUID.randomUUID());
        var setup = new JdbcConnection(url, new Properties(), "", "", false);
        var database = new H2Database();
        database.setConnection(new liquibase.database.jvm.JdbcConnection(setup));
        try (var liquibase = new Liquibase("/delphinius/initialize.xml", new ClassLoaderResourceAccessor(), database)) {
            liquibase.update((String) null);
        }
        connection = new JdbcConnection(url, new Properties(), "", "", false);
        oracle = new DirectOracle(connection, () -> ULong.valueOf(now.get()));
        ns = Oracle.namespace("past");
        member = ns.relation("member");
        viewer = ns.relation("viewer");
        alice = ns.subject("alice", member);
        team = ns.subject("team", member);
        doc = ns.object("doc", viewer);
    }

    @Test
    public void joiningAGroupDoesNotGiveItsPast() throws Exception {
        at(1);
        oracle.add(team.assertion(doc)).get();
        at(5);
        oracle.map(alice, team).get();
        at(9);

        refused(alice.assertion(doc), 3);
        assertTrue(check(alice.assertion(doc), 5));
        assertTrue(check(alice.assertion(doc), 8));
    }

    @Test
    public void leavingAGroupDoesNotEraseThePast() throws Exception {
        at(1);
        oracle.add(team.assertion(doc)).get();
        oracle.map(alice, team).get();
        at(5);
        oracle.remove(alice, team).get();
        at(9);

        refused(alice.assertion(doc), 3);
        assertFalse(check(alice.assertion(doc), 5));
        assertFalse(check(alice.assertion(doc), 9));
    }

    @Test
    public void aGrantOfItsOwnAnswersWhateverTheMappingsWere() throws Exception {
        at(1);
        oracle.add(alice.assertion(doc)).get();
        at(5);
        oracle.map(alice, team).get();
        at(9);

        assertTrue(check(alice.assertion(doc), 3));
        // before the grant there is none of its own, and the mappings have changed since
        refused(alice.assertion(doc), 0);
    }

    @Test
    public void aNameNotKnownIsRefusedLikeAnyOther() throws Exception {
        at(1);
        oracle.add(team.assertion(doc)).get();
        at(5);
        oracle.map(alice, team).get();
        at(9);

        refused(ns.subject("nobody", member).assertion(doc), 3);
        assertFalse(check(ns.subject("nobody", member).assertion(doc), 5));
    }

    @Test
    public void aMapOrRemoveThatChangesNothingRecordsNothing() throws Exception {
        at(1);
        oracle.add(team.assertion(doc)).get();
        at(2);
        oracle.map(alice, team).get();
        at(8);
        oracle.map(alice, team).get();
        oracle.remove(team, alice).get();
        oracle.remove(ns.subject("nobody", member), team).get();
        assertThrows(Exception.class, () -> oracle.map(team, alice), "a cycle");

        assertTrue(check(alice.assertion(doc), 3));
    }

    @Test
    public void deletingAMappedSubjectObjectOrRelationIsAChange() throws Exception {
        var other = ns.relation("other");
        var bob = ns.subject("bob", other);
        var folder = ns.object("folder", viewer);
        var watched = ns.subject("carol", member).assertion(ns.object("other", viewer));
        at(1);
        oracle.map(alice, team).get();
        oracle.map(doc, folder).get();
        oracle.map(bob, team).get();
        at(5);
        oracle.delete(alice).get();
        at(9);
        refused(watched, 3);
        assertFalse(check(watched, 5));

        at(12);
        oracle.delete(folder).get();
        refused(watched, 11);
        assertFalse(check(watched, 12));

        at(15);
        oracle.delete(other).get();
        refused(watched, 14);
        assertFalse(check(watched, 15));
    }

    @Test
    public void deletingWhatHadAGrantTakesTheGrantsPastWithIt() throws Exception {
        at(1);
        oracle.add(alice.assertion(doc)).get();
        at(5);
        oracle.delete(alice).get();
        at(9);

        refused(alice.assertion(doc), 3);
        assertFalse(check(alice.assertion(doc), 5));
    }

    @Test
    public void deletingWhatHasNoMappingsAndNoGrantsIsNoChange() throws Exception {
        at(1);
        oracle.add(team.assertion(doc)).get();
        oracle.add(alice).get();
        at(5);
        oracle.delete(alice).get();
        oracle.delete(Oracle.namespace("nothing")).get();
        at(9);

        assertFalse(check(alice.assertion(doc), 3));
        assertTrue(check(team.assertion(doc), 3));
    }

    @Test
    public void deletingANamespaceIsAChange() throws Exception {
        var groups = Oracle.namespace("groups");
        var admins = groups.subject("admins", groups.relation("member"));
        at(1);
        oracle.add(team.assertion(doc)).get();
        oracle.map(alice, admins).get();
        at(5);
        // takes the mapping by way of the cascade
        oracle.delete(groups).get();
        at(9);

        refused(alice.assertion(doc), 3);
        assertFalse(check(alice.assertion(doc), 5));
    }

    @Test
    public void aDeletionThatGivesNoTimeRefusesUntilAWriteGivesOne() throws Exception {
        at(1);
        oracle.add(team.assertion(doc)).get();
        oracle.map(alice, ns.subject("admins", member)).get();
        at(5);
        try (var statement = connection.createStatement()) {
            statement.execute("delete from delphinius.subject where name = 'admins'");
        }
        at(9);
        refused(alice.assertion(doc), 8);
        refused(alice.assertion(doc), 9);
        assertTrue(check(team.assertion(doc), 8), "a grant of its own needs no history");

        oracle.map(alice, ns.subject("others", member)).get();
        refused(alice.assertion(doc), 8);
        assertFalse(check(alice.assertion(doc), 9));
    }

    @Test
    public void theRecordedTimeNeverGoesBack() throws Exception {
        at(1);
        oracle.add(team.assertion(doc)).get();
        at(8);
        oracle.map(alice, team).get();
        at(4);
        oracle.map(ns.subject("bob", member), team).get();
        at(9);

        refused(alice.assertion(doc), 7);
    }

    @Test
    public void theStoredProceduresRecordTheTimeTheyAreGiven() throws Exception {
        at(1);
        oracle.add(team.assertion(doc)).get();
        var names = List.of("past", "alice", "past", "member", "past", "team", "past", "member");

        call("call delphinius.mapSubject(?, ?, ?, ?, ?, ?, ?, ?, ?)", names, 5);
        at(9);
        refused(alice.assertion(doc), 4);
        assertTrue(check(alice.assertion(doc), 5));

        call("call delphinius.removeSubject(?, ?, ?, ?, ?, ?, ?, ?, ?)", names, 6);
        refused(alice.assertion(doc), 5);
        assertFalse(check(alice.assertion(doc), 6));

        call("call delphinius.mapSubject(?, ?, ?, ?, ?, ?, ?, ?, ?)", names, 7);
        call("call delphinius.deleteSubject(?, ?, ?, ?, ?)", names.subList(4, 8), 8);
        refused(alice.assertion(doc), 7);
        assertFalse(check(alice.assertion(doc), 8));
    }

    @Test
    public void aBatchWithAnAnswerThatNeedsHistoryIsRefusedWhole() throws Exception {
        at(1);
        oracle.add(team.assertion(doc)).get();
        at(5);
        oracle.map(alice, team).get();
        at(9);

        assertEquals(List.of(true, true),
                     oracle.batchCheck(List.of(team.assertion(doc), alice.assertion(doc)), ULong.valueOf(5)));
        assertEquals(List.of(true), oracle.batchCheck(List.of(team.assertion(doc)), ULong.valueOf(3)));
        assertThrows(PastCheckRefusedException.class,
                     () -> oracle.batchCheck(List.of(team.assertion(doc), alice.assertion(doc)), ULong.valueOf(3)));
    }

    @Test
    public void aContentChangeCheckWithAnOldTokenIsRefused() throws Exception {
        at(1);
        oracle.add(team.assertion(doc)).get();
        oracle.map(alice, team).get();
        at(5);
        oracle.map(ns.subject("bob", member), team).get();
        at(9);

        var refusal = assertThrows(PastCheckRefusedException.class,
                                   () -> oracle.checkContentChange(alice.assertion(doc), ULong.valueOf(3)));
        assertEquals(3, refusal.time());
        assertTrue(oracle.checkContentChange(alice.assertion(doc), ULong.valueOf(5)).authorized());
        assertTrue(oracle.checkContentChange(team.assertion(doc), ULong.valueOf(3)).authorized());
    }

    /** "No" would be taken for the answer, though the grant may be in what this member has not applied yet */
    @Test
    public void aTimeStillToComeIsRefusedUntilItHasCome() throws Exception {
        at(4);
        var grant = team.assertion(doc);
        var refusal = assertThrows(FutureCheckRefusedException.class, () -> check(grant, 5));
        assertEquals(ULong.valueOf(5), refusal.time());
        assertEquals(ULong.valueOf(4), refusal.now());
        assertThrows(FutureCheckRefusedException.class, () -> oracle.batchCheck(List.of(grant), ULong.valueOf(5)));
        assertFalse(check(grant, 4));

        at(5);
        oracle.add(grant).get();
        assertTrue(check(grant, 5));
        assertEquals(List.of(true), oracle.batchCheck(List.of(grant), ULong.valueOf(5)));
    }

    private void at(long time) {
        now.set(time);
    }

    private void call(String sql, List<String> names, long time) throws SQLException {
        try (var call = connection.prepareCall(sql)) {
            var i = 1;
            for (var name : names) {
                call.setString(i++, name);
            }
            call.setLong(i, time);
            call.execute();
        }
    }

    private boolean check(Assertion assertion, long time) throws Exception {
        return oracle.check(assertion, ULong.valueOf(time));
    }

    private void refused(Assertion assertion, long time) {
        assertThrows(PastCheckRefusedException.class, () -> check(assertion, time), assertion + " at " + time);
    }
}
