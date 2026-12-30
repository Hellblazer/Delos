/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * All members of a committee stop, and start again on the stores they had.
 */
public class RestartFromStoreTest {
    private static final int ROWS = 8;

    @TempDir
    private File directory;

    /** Whoever executes the same blocks has the same database, and writes the same state of it */
    @AfterEach
    public void allHadTheStatesOfTheCheckpoints() {
        var logs = new File("target/restart-from-store").listFiles((_, n) -> n.startsWith(directory.getName()));
        for (var log : logs == null ? new File[0] : logs) {
            assertFalse(contains(log.toPath(), "The state here is not that of checkpoint"), "see: " + log);
        }
    }

    /** One of the five has no seat in each view, and gets the checkpoint block from the others */
    @Test
    public void aMemberWithoutASeatStoresTheStateOfACheckpoint() throws Exception {
        try (var committee = committee(true, "seats", 5)) {
            run(committee, 5);
            assertEquals("ok", committee.ask("log com.hellblazer.delos.choam.CHOAM=INFO"));
            assertEquals("ok", committee.ask("log com.hellblazer.delos.choam.support.CheckpointManagerImpl=INFO"));
            assertEquals("loading", committee.ask("load 5000"));
            var log = new File("target/restart-from-store", directory.getName() + "-seats.log").toPath();
            assertTrue(Utils.waitForCondition(120_000, 200, () -> storedWithoutASeat(log)),
                       "heights: " + heights(committee));
        }
    }

    // the same member, at the same height
    private static boolean storedWithoutASeat(Path log) {
        var without = Pattern.compile("Begin block: CHECKPOINT .* height: (\\d+) committee: Client on: (\\S+)");
        var stored = Pattern.compile("a checkpoint that others made: .* height: (\\d+) on: (\\S+)");
        try {
            var lines = Files.readAllLines(log);
            var those = found(without, lines);
            those.retainAll(found(stored, lines));
            return !those.isEmpty();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Set<String> found(Pattern pattern, List<String> lines) {
        return lines.stream()
                    .map(pattern::matcher)
                    .filter(Matcher::find)
                    .map(m -> m.group(1) + " on " + m.group(2))
                    .collect(Collectors.toSet());
    }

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
     * One of four has been away for longer than the others keep their epochs, and gets what it lost from them. It is a full
     * member again in the same view, so that the group goes on when another is away then, and after a restart
     */
    @Test
    public void aMemberThatWasAwayForLongIsBackInTheSameView() throws Exception {
        try (var committee = longViews(true, "before")) {
            run(committee);
            assertEquals("loading", committee.ask("load 1000"));
            awayForLong(committee, "", "before");
            assertTrue(Utils.waitForCondition(60_000, 200, () -> answers(committee, "halted", "[false, false, false, false]")),
                       "still halted");
            assertEquals("ok", committee.ask("cut 2"));
            getsFurther(committee, List.of(0, 1, 3));
            assertEquals("ok", committee.ask("cut"));
            goesOn(committee, 1);
            assertEquals("[false, false, false, false]", committee.ask("halted"));
        }
        try (var committee = longViews(false, "after")) {
            assertEquals("started", committee.ask("start"));
            goesOn(committee, 2);
        }
    }

    /**
     * When one comes back that was away for long, another falls silent for good, as a liar would that has worked until then.
     * The two that are left and the one that comes back make blocks, also after a restart, and end the view (Delos-lygu)
     */
    @Test
    public void aCommitteeGoesOnWhenAMemberFallsSilentWhileAnotherIsFarBehind() throws Exception {
        try (var committee = views(true, "before", 200)) {
            run(committee);
            assertEquals("loading", committee.ask("load 1000"));
            awayForLong(committee, "2", "before");
            getsFurther(committee, List.of(0, 1, 3));
            assertEquals("ok", committee.ask("chains"));
        }
        try (var committee = views(false, "three", 200)) {
            assertEquals("started", committee.ask("start 0,1,3"));
            assertEquals("loading", committee.ask("load 50000"));
            var view = viewsOf(committee, List.of(0, 1, 3));
            getsFurther(committee, List.of(0, 1, 3));
            assertTrue(Utils.waitForCondition(120_000, 200, () -> viewsOf(committee, List.of(0, 1, 3)) > view),
                       "the view does not end: " + committee.ask("views") + " heights: " + heights(committee));
            assertEquals("ok", committee.ask("chains"));
        }
    }

    /**
     * The last member is away until it has lost epochs when it comes back. It gets them from the others
     *
     * @param then - who is away from when it is back
     */
    private void awayForLong(CommitteeProcess committee, String then, String name) throws Exception {
        assertEquals("ok", committee.ask("log com.hellblazer.delos.ethereal.Ethereal=INFO"));
        var log = new File("target/restart-from-store", directory.getName() + "-" + name + ".log").toPath();
        for (int away = 2_000; ; away += 1_000) {
            assertTrue(away < 15_000, "not halted");
            assertEquals("ok", committee.ask("cut 3"));
            Thread.sleep(away);
            assertEquals("ok", committee.ask(("cut " + then).trim()));
            if (Utils.waitForCondition(5_000, 100, () -> contains(log, "Consensus halted at epoch"))) {
                assertTrue(Utils.waitForCondition(60_000, 200, () -> isGiven(log) || !isHalted(committee, 3)),
                           "was given nothing");
                if (Utils.waitForCondition(1_000, 100, () -> isGiven(log))) {
                    return;
                }
                // It got the rest of the epoch by gossip after all, before it had asked for it: not away for long enough
            }
            assertEquals("ok", committee.ask("cut"));
        }
    }

    private static boolean isGiven(Path log) {
        return contains(log, "taken from others");
    }

    private static boolean isHalted(CommitteeProcess committee, int member) {
        try {
            return Boolean.parseBoolean(committee.ask("halted").replaceAll("[\\[\\] ]", "").split(",")[member]);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean contains(Path log, String text) {
        try {
            return Files.readString(log).contains(text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // Each of the members makes or gets some blocks more than any of them has
    private void getsFurther(CommitteeProcess committee, List<Integer> members) throws InterruptedException {
        var highest = Collections.max(heights(committee));
        assertTrue(Utils.waitForCondition(90_000, 200, () -> {
            try {
                var now = heights(committee);
                return members.stream().allMatch(m -> now.get(m) > highest + 5);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }), "from: " + highest + " to: " + heights(committee) + " halted: " + committee.ask("halted"));
    }

    // the lowest of the views of the members
    private long viewsOf(CommitteeProcess committee, List<Integer> members) {
        try {
            var views = committee.ask("views").replaceAll("[\\[\\] ]", "").split(",");
            return members.stream().mapToLong(m -> Long.parseLong(views[m])).min().orElseThrow();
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
