/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Members stop and start again while their group rests. The slowest pace is a minute, much more than a write may take
 * here, so a write that is executed was not carried by it.
 *
 * @author hal.hildebrand
 */
public class RestingRestartTest {
    private static final long IDLE_MILLIS  = 4_000;
    private static final long SLOWEST_SECS = 20;

    @TempDir
    private File directory;
    private int  row;

    /** One after the other, as many as the group could not do without at once */
    @ParameterizedTest(name = "members: {0}")
    @ValueSource(ints = { 4, 7 })
    public void aMemberRestarts(int members) throws Exception {
        try (var committee = committee("one", true, members)) {
            begin(committee);
            for (int member = 1; member <= members / 2; member++) {
                rest(committee);
                assertEquals("started", committee.ask("restart " + member));
                var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
                do { // the first of these while it is not back yet, and it gets its seat with the next view
                    write(committee, 0);
                    Thread.sleep(200);
                    assertTrue(System.nanoTime() < deadline, "member: " + member + " is not active");
                } while (!committee.ask("active").equals("true"));
                rest(committee);
                write(committee, member);
                same(committee);
            }
            rest(committee);
            var heights = committee.ask("heights");
            Thread.sleep(3 * IDLE_MILLIS);
            assertEquals(heights, committee.ask("heights"), "it does not stay at rest");
        }
    }

    @ParameterizedTest(name = "members: {0}")
    @ValueSource(ints = { 4, 7 })
    public void allMembersRestart(int members) throws Exception {
        try (var committee = committee("before", true, members)) {
            begin(committee);
            rest(committee);
        } // killed
        try (var committee = committee("after", false, members)) {
            begin(committee);
            rest(committee);
            write(committee, members - 1);
            same(committee);
        }
    }

    private void begin(CommitteeProcess committee) throws InterruptedException {
        assertEquals("started", committee.ask("start"));
        assertTrue(Utils.waitForCondition(60_000, 100, () -> ask(committee, "active").equals("true")), "not active");
        execute(committee, 0, "create table if not exists t (id int primary key)");
        write(committee, 0);
        same(committee);
    }

    private CommitteeProcess committee(String name, boolean found, int members) throws Exception {
        var logs = new File("target/resting-restart");
        logs.mkdirs();
        return new CommitteeProcess(directory, found, new File(logs, directory.getName() + "-" + name + ".log"),
                                    members, true);
    }

    // Members send their keys for the next committee again every few seconds, and one that started again has those ordered
    // that it no longer knows. A group that did not rest would end several views in this time, each with a block
    private void rest(CommitteeProcess committee) throws InterruptedException {
        String before, after = committee.ask("heights");
        var tries = 0;
        do {
            assertTrue(tries++ < 5, "it does not rest: " + after);
            before = after;
            Thread.sleep(IDLE_MILLIS);
            after = committee.ask("heights");
        } while (!before.equals(after));
    }

    private void write(CommitteeProcess committee, int by) throws InterruptedException {
        execute(committee, by, "merge into t values (" + row++ + ")");
    }

    // A member that skips blocks cancels the transactions that wait. These can be sent again, whether they ran or not
    private void execute(CommitteeProcess committee, int by, String idempotent) throws InterruptedException {
        var start = System.nanoTime();
        String answer;
        do {
            answer = committee.ask("execute-by " + by + " " + idempotent);
        } while (!answer.equals("ok") && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(SLOWEST_SECS));
        assertEquals("ok", answer);
        var seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
        assertTrue(seconds < SLOWEST_SECS, idempotent + " by: " + by + " took: " + seconds + " s");
    }

    // each member has all rows, and no two have another block at a height
    private void same(CommitteeProcess committee) throws InterruptedException {
        var count = String.valueOf(row);
        assertTrue(Utils.waitForCondition(30_000, 100, () -> {
            var rows = ask(committee, "query select count(*) from t");
            return Arrays.stream(rows.substring(1, rows.length() - 1).split(", ")).allMatch(count::equals);
        }), () -> "of: " + count + " rows: " + ask(committee, "query select count(*) from t") + " heights: " + ask(
        committee, "heights"));
        assertEquals("ok", committee.ask("chains"));
    }

    private static String ask(CommitteeProcess committee, String command) {
        try {
            return committee.ask(command);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
