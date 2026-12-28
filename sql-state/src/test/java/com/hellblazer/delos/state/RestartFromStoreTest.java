/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * All members of a committee stop, and start again on the stores they had.
 */
public class RestartFromStoreTest {
    private static final int ROWS = 8;

    @TempDir
    private File directory;

    @ParameterizedTest(name = "killed: {0}, may form a genesis: {1}")
    @CsvSource({ "false, true", "false, false", "true, true", "true, false" })
    public void aCommitteeKeepsItsChain(boolean kill, boolean found) throws Exception {
        String genesis;
        List<Long> heights;
        try (var committee = committee(true, "before")) {
            genesis = run(committee);
            heights = heights(committee);
            if (kill) {
                committee.kill();
            } else {
                committee.stop();
            }
        }
        try (var committee = committee(found, "after")) {
            assertEquals("started", committee.ask("start"));
            // the members of the first process needed less time to form a genesis
            assertFalse(Utils.waitForCondition(15_000, 100, () -> !genesis(committee).equals(genesis)),
                        "genesis before: " + genesis + " after: " + genesis(committee));
            var after = heights(committee);
            for (int i = 0; i < heights.size(); i++) {
                // a block is stored before it is executed, and a member may have taken more after it answered
                assertTrue(after.get(i) >= heights.get(i), "before: " + heights + " after: " + after);
            }
            assertEquals(all(ROWS), committee.ask("query select count(*) from t"));
            // the members that were killed executed their chain again, those that stopped went on with their state
            for (int i = 0; i < CommitteeProcess.CARDINALITY; i++) {
                var files = new File(directory, "member-" + i).list();
                assertEquals(kill, Arrays.stream(files).anyMatch(f -> f.startsWith("state.unclean-")),
                             Arrays.toString(files));
            }
        }
    }

    @Test
    public void aRestartedCommitteeGoesOn() throws Exception {
        try (var committee = committee(true, "before")) {
            run(committee);
            committee.stop();
        }
        try (var committee = committee(true, "after")) {
            assertEquals("started", committee.ask("start"));
            awaitActive(committee);
            assertEquals("ok", committee.ask("execute insert into t values (" + ROWS + ")"));
            assertTrue(Utils.waitForCondition(30_000, 100, () -> rows(committee).equals(all(ROWS + 1))),
                       "rows: " + rows(committee));
        }
    }

    @ParameterizedTest(name = "members: {0}")
    @ValueSource(ints = { 4, 5, 7 })
    public void aCommitteeKilledAtWorkGoesOnEachTime(int members) throws Exception {
        assumeTrue(members < 7 || Boolean.getBoolean("large_tests"), "takes minutes");
        try (var committee = committee(true, "before", members)) {
            run(committee, members);
            assertEquals("loading", committee.ask("load 1000"));
            Thread.sleep(2_000);
        }
        for (int round = 1; round <= 5; round++) {
            try (var committee = committee(false, "round-" + round, members)) {
                assertEquals("started", committee.ask("start"));
                goesOn(committee, round);
                assertEquals("loading", committee.ask("load " + 1000 * (round + 1)));
                Thread.sleep(1_000 + 700 * round); // so that it ends at another point of a view each time
            }
        }
    }

    /** Stopped at the end of a view, with some members in the next one and too few on either side to go on alone */
    @ParameterizedTest(name = "members: {0}, ahead: {1}")
    @CsvSource({ "4, 1", "4, 2", "5, 1", "5, 2", "5, 3" })
    public void aCommitteeSplitBetweenTwoViewsGoesOn(int members, int ahead) throws Exception {
        try (var committee = committee(true, "before", members)) {
            run(committee, members);
            assertEquals("loading", committee.ask("load 1000"));
            committee.split(ahead);
        }
        try (var committee = committee(false, "after", members)) {
            assertEquals("started", committee.ask("start"));
            goesOn(committee, 1);
        }
    }

    @Test
    public void aMemberWhichComesBackLateGoesOnToo() throws Exception {
        try (var committee = committee(true, "before")) {
            run(committee);
            assertEquals("loading", committee.ask("load 1000"));
            Thread.sleep(2_000);
        }
        try (var committee = committee(false, "after")) {
            assertEquals("started", committee.ask("start 0,1,2"));
            goesOn(committee, 1);
            assertEquals("loading", committee.ask("load 2000"));
            Thread.sleep(8_000); // several views
            assertEquals("started", committee.ask("start 3"));
            awaitActive(committee);
            assertTrue(Utils.waitForCondition(60_000, 100, () -> {
                try {
                    var heights = heights(committee);
                    return heights.getLast() >= heights.getFirst() - 5;
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }), "heights: " + heights(committee));
            assertEquals("ok", committee.ask("chains"));
        }
    }

    /** It cannot go on, as nobody has the next block any more. It must say so, and must not disturb the others */
    @Test
    public void aMemberWhichComesBackTooLateSaysSo() throws Exception {
        try (var committee = committee(true, "before")) {
            run(committee);
        }
        try (var committee = committee(false, "after")) {
            assertEquals("started", committee.ask("start 0,1,2"));
            goesOn(committee, 1);
            assertEquals("loading", committee.ask("load 2000"));
            // up to three checkpoints, a minute or more apart on a slow host
            assertTrue(Utils.waitForCondition(300_000, 500, () -> answers(committee, "dropped 3", "true")),
                       "heights: " + heights(committee));
            assertEquals("started", committee.ask("start 3"));
            assertTrue(Utils.waitForCondition(60_000, 100, () -> !answers(committee, "behind", "[no, no, no, no]")));
            var behind = committee.ask("behind");
            assertTrue(behind.matches("\\[no, no, no, \\d+]"), behind);
            var kept = Long.parseLong(behind.substring(behind.lastIndexOf(' ') + 1, behind.length() - 1));
            assertTrue(kept > heights(committee).getLast() + 1, behind + " heights: " + heights(committee));
            execute(committee, "merge into t values (-2)");
        }

        // with its keys, and without its stores
        var home = new File(directory, "member-3");
        assertTrue(home.renameTo(new File(directory, "aside")));
        try (var committee = committee(false, "without-its-stores")) {
            assertEquals("started", committee.ask("start 0,1,2"));
            goesOn(committee, 3);
            assertEquals("loading", committee.ask("load 50000"));
            assertEquals("started", committee.ask("start 3"));
            awaitActive(committee);
            execute(committee, "merge into t values (-4)");
            assertTrue(Utils.waitForCondition(30_000, 100, () -> answers(committee, "query select count(*) from t where id = -4", "[1, 1, 1, 1]")));
            assertEquals("ok", committee.ask("chains"));
            assertEquals("[no, no, no, no]", committee.ask("behind"));
            assertTrue(Utils.waitForCondition(60_000, 100, () -> answers(committee, "seated 3", "true")), "no seat");
        }
    }

    /**
     * One of four has been away for longer than the others keep their epochs, and makes no more blocks in this view. While
     * another is away the group waits for that one, and goes on when it is back: it has not fallen too far behind as well.
     */
    @Test
    public void aCommitteeWithAHaltedMemberWaitsForAnotherThatIsAway() throws Exception {
        try (var committee = longViews(true, "before")) {
            run(committee);
            assertEquals("loading", committee.ask("load 1000"));
            // Only just too long. After longer it could get no epoch of the others
            for (int away = 2_000; !answers(committee, "halted", "[false, false, false, true]"); away += 500) {
                assertTrue(away < 20_000, "not halted");
                assertEquals("ok", committee.ask("cut 3"));
                Thread.sleep(away);
                assertEquals("ok", committee.ask("cut"));
                Thread.sleep(5_000);
            }
            assertEquals("ok", committee.ask("cut 2"));
            Thread.sleep(10_000);
            var heights = heights(committee);
            assertEquals("ok", committee.ask("cut"));
            assertTrue(Utils.waitForCondition(60_000, 500, () -> {
                try {
                    return Collections.max(heights(committee)) > Collections.max(heights) + 5;
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }), "from: " + heights + " to: " + heights(committee) + " halted: " + committee.ask("halted"));
            goesOn(committee, 1);
            assertEquals("[false, false, false, true]", committee.ask("halted"));
        }
        try (var committee = longViews(false, "after")) {
            assertEquals("started", committee.ask("start"));
            goesOn(committee, 2);
        }
    }

    /**
     * As above, but the other stays away for good, as a liar would that has worked until then. The two that are left and
     * the halted one make no block, also after a restart, and the view does not end. With the fourth it does, soon (Delos-lygu)
     */
    @Test
    public void aCommitteeStaysStuckWhenAMemberFallsSilentAfterAnotherHasHalted() throws Exception {
        List<Long> stuck;
        String views;
        try (var committee = views(true, "before", 100)) {
            run(committee);
            assertEquals("loading", committee.ask("load 1000"));
            for (int away = 2_000; !answers(committee, "halted", "[false, false, false, true]"); away += 500) {
                assertTrue(away < 20_000, "not halted");
                assertEquals("ok", committee.ask("cut 3"));
                Thread.sleep(away);
                assertEquals("ok", committee.ask("cut"));
                Thread.sleep(3_000);
            }
            views = committee.ask("views");
            assertEquals("ok", committee.ask("cut 2"));
            Thread.sleep(20_000);
            stuck = heights(committee);
            Thread.sleep(60_000);
            System.out.println("stuck at: " + stuck + " views: " + views + " halted: " + committee.ask("halted"));
            assertEquals(stuck, heights(committee));
            assertEquals(views, committee.ask("views"), "setup: another view");
        }
        try (var committee = views(false, "three", 100)) {
            assertEquals("started", committee.ask("start 0,1,3"));
            assertEquals("loading", committee.ask("load 50000"));
            Thread.sleep(90_000);
            System.out.println("after a restart: " + heights(committee) + " halted: " + committee.ask("halted"));
            assertEquals(Collections.max(stuck), Collections.max(heights(committee)));
        }
        try (var committee = views(false, "four", 100)) {
            assertEquals("started", committee.ask("start"));
            assertEquals("loading", committee.ask("load 90000"));
            var before = System.nanoTime();
            assertTrue(Utils.waitForCondition(90_000, 200, () -> viewsOf(committee) > Collections.max(stuck)),
                       "views: " + committee.ask("views") + " heights: " + heights(committee));
            System.out.println("with the fourth the view ended after ms: " + (System.nanoTime() - before) / 1_000_000);
        }
    }

    // the lowest of the views of the members
    private long viewsOf(CommitteeProcess committee) {
        try {
            var views = committee.ask("views");
            return Arrays.stream(views.replaceAll("[\\[\\] ]", "").split(",")).mapToLong(Long::parseLong).min().orElseThrow();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private CommitteeProcess views(boolean found, String name, int epochs) throws Exception {
        var logs = new File("target/restart-from-store");
        logs.mkdirs();
        return new CommitteeProcess(directory, found, new File(logs, directory.getName() + "-" + name + ".log"),
                                    CommitteeProcess.CARDINALITY, epochs);
    }

    // with so many epochs that the view does not end
    private CommitteeProcess longViews(boolean found, String name) throws Exception {
        var logs = new File("target/restart-from-store");
        logs.mkdirs();
        return new CommitteeProcess(directory, found, new File(logs, directory.getName() + "-" + name + ".log"),
                                    CommitteeProcess.CARDINALITY, 1_000);
    }

    private boolean answers(CommitteeProcess committee, String command, String answer) {
        try {
            return committee.ask(command).equals(answer);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private void goesOn(CommitteeProcess committee, int round) throws InterruptedException {
        awaitActive(committee);
        execute(committee, "merge into t values (" + -round + ")");
        assertTrue(Utils.waitForCondition(30_000, 100, () -> {
            try {
                var found = committee.ask("query select count(*) from t where id = " + -round);
                var rows = rows(committee);
                var each = rows.substring(1, rows.length() - 1).split(", ");
                return !found.contains("0") && Arrays.stream(each).distinct().count() == 1;
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }), "round: " + round + " rows: " + rows(committee));
        assertEquals("ok", committee.ask("chains"));
    }

    private String all(int count) {
        return Collections.nCopies(CommitteeProcess.CARDINALITY, String.valueOf(count)).toString();
    }

    private void awaitActive(CommitteeProcess committee) {
        assertTrue(Utils.waitForCondition(60_000, 100, () -> {
            try {
                return committee.ask("active").equals("true");
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }), "not active");
    }

    private CommitteeProcess committee(boolean found, String name) throws Exception {
        return committee(found, name, CommitteeProcess.CARDINALITY);
    }

    private CommitteeProcess committee(boolean found, String name, int members) throws Exception {
        var logs = new File("target/restart-from-store");
        logs.mkdirs();
        return new CommitteeProcess(directory, found,
                                    new File(logs, directory.getName() + "-" + name + ".log"), members);
    }

    // A member that skips blocks cancels the transactions that wait. These can be sent again, whether they ran or not
    private void execute(CommitteeProcess committee, String idempotent) throws InterruptedException {
        var answer = committee.ask("execute " + idempotent);
        for (int i = 0; i < 5 && answer.contains("CancellationException"); i++) {
            answer = committee.ask("execute " + idempotent);
        }
        assertEquals("ok", answer);
    }

    private String genesis(CommitteeProcess committee) {
        try {
            return committee.ask("genesis");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<Long> heights(CommitteeProcess committee) throws InterruptedException {
        var heights = committee.ask("heights");
        return Arrays.stream(heights.substring(1, heights.length() - 1).split(", ")).map(
        h -> h.equals("null") ? -1L : Long.parseLong(h)).toList();
    }

    private String rows(CommitteeProcess committee) {
        try {
            return committee.ask("query select count(*) from t");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    // start a new committee and give it a table with rows, the genesis is the answer
    private String run(CommitteeProcess committee) throws Exception {
        return run(committee, CommitteeProcess.CARDINALITY);
    }

    private String run(CommitteeProcess committee, int members) throws Exception {
        assertEquals("started", committee.ask("start"));
        awaitActive(committee);
        execute(committee, "create table if not exists t (id int primary key)");
        for (int i = 0; i < ROWS; i++) {
            execute(committee, "merge into t values (" + i + ")");
        }
        assertTrue(Utils.waitForCondition(30_000, 100, () -> rows(committee).equals(
                   Collections.nCopies(members, String.valueOf(ROWS)).toString())),
                   "rows: " + rows(committee));
        return genesis(committee);
    }
}
