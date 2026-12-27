/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.state.CommitteeProcess.Ahead;
import com.hellblazer.delos.choam.Parameters.MvStoreBuilder;
import com.hellblazer.delos.choam.StoreReport;
import com.hellblazer.delos.choam.support.MVBlockStore;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A committee that starts again on its stores, where not all of the members are there, or known, at the same time.
 */
public class RestartStallTest {
    @TempDir
    private File directory;

    /**
     * The members stop at a view change, and one of them has the block of the new view. Another may have lost its store,
     * or only the record of what it did in the view, and cannot take its seat again. The others start, and the member
     * that is ahead later. A committee has four seats, also when there are five members, and three of them make a quorum:
     * without a loss the others can end the view on their own, and with one they need the block.
     */
    @ParameterizedTest(name = "members: {0}, lost: {1}, seconds until the member ahead starts: {2}")
    @CsvSource({ "5, STORE, 10", "4, STORE, 10", "4, RECORDS, 10" })
    public void theOthersGetTheBlockOfAMemberThatStartsLater(int members, Loss loss, int delay) throws Exception {
        var stopped = stopWithOneAhead(members, loss);
        var whole = whole(members, loss, stopped);
        try (var committee = committee("after", members)) {
            assertEquals("ok", committee.ask("log com.hellblazer.delos.ring.SliceIterator=DEBUG"));
            assertEquals("started", committee.ask("start " + numbers(others(members, stopped.member()))));
            Thread.sleep(delay * 1_000L);
            var before = views(committee);
            System.out.println("members: " + members + " lost: " + loss + " " + stopped + " views before it starts: "
                               + before);
            assertTrue(whole.stream().allMatch(i -> before.get(i) >= 0 && before.get(i) < stopped.height()),
                       "The others need the block, " + stopped + " views: " + before);
            assertEquals("started", committee.ask("start " + stopped.member()));
            assertAllReach(committee, whole, stopped);
        }
    }

    /** The control: as above, and nothing is lost, or the member that is ahead starts with the others */
    @ParameterizedTest(name = "members: {0}, lost: {1}, seconds until the member ahead starts: {2}")
    @CsvSource({ "5, NOTHING, 10", "5, STORE, 0", "4, RECORDS, 0" })
    public void theOthersGetTheBlockWithAQuorumOrTheMemberThatHasIt(int members, Loss loss, int delay)
    throws Exception {
        var stopped = stopWithOneAhead(members, loss);
        try (var committee = committee("after", members)) {
            if (delay == 0) {
                assertEquals("started", committee.ask("start"));
            } else {
                assertEquals("started", committee.ask("start " + numbers(others(members, stopped.member()))));
                Thread.sleep(delay * 1_000L);
                assertEquals("started", committee.ask("start " + stopped.member()));
            }
            assertAllReach(committee, whole(members, loss, stopped), stopped);
        }
    }

    /**
     * The member that is ahead does not come back, and nobody has asked for its store. The others end the view on their
     * own, with the same block, as they have signed no other one
     */
    @Test
    public void aSideThatIsBehindMakesTheBlockThatTheOtherSideHas() throws Exception {
        var stopped = stopWithOneAhead(5, Loss.NOTHING);
        var side = others(5, stopped.member());
        assertTrue(report(side));
        var made = hash(stopped.member(), stopped.height());
        assertNotNull(made);
        side.forEach(i -> assertNull(hash(i, stopped.height()), "not behind: " + i));
        try (var committee = committee("after", 5)) {
            assertEquals("started", committee.ask("start " + numbers(side)));
            assertTrue(Utils.waitForCondition(60_000, 100, () -> {
                var views = views(committee);
                return side.stream().allMatch(i -> views.get(i) >= stopped.height());
            }), stopped + " views: " + views(committee));
        }
        side.forEach(i -> assertEquals(made, hash(i, stopped.height()), "another block: " + i));
        assertTrue(report(IntStream.range(0, 5).boxed().toList()), "another chain, " + stopped);
    }

    // of the block in the store of the member, or null
    private Digest hash(int member, long height) {
        var store = new MvStoreBuilder().setFileName(new File(directory, "member-" + member + "/blocks"))
                                        .setReadOnly(true)
                                        .build();
        try {
            return new MVBlockStore(DigestAlgorithm.DEFAULT, store).hash(ULong.valueOf(height));
        } finally {
            store.closeImmediately();
        }
    }

    // whether these stores are of one chain, which can go on with them
    private boolean report(List<Integer> members) {
        return StoreReport.report(members.stream().map(i -> new File(directory, "member-" + i + "/blocks")).toList(),
                                  DigestAlgorithm.DEFAULT, System.out);
    }

    private void assertAllReach(CommitteeProcess committee, List<Integer> members, Ahead stopped) throws Exception {
        assertTrue(Utils.waitForCondition(30_000, 100,
                                          () -> views(committee).get(stopped.member()) >= stopped.height()),
                   "The member that is ahead does not have the view, views: " + views(committee));
        assertTrue(Utils.waitForCondition(60_000, 100, () -> {
            var views = views(committee);
            return members.stream().allMatch(i -> views.get(i) >= stopped.height());
        }), stopped + " and the others: " + members + " have not got the view, views: " + views(committee));
        assertEquals("ok", committee.ask("chains"));
    }

    private List<Integer> others(int members, int ahead) {
        return IntStream.range(0, members).filter(i -> i != ahead).boxed().toList();
    }

    // those which are behind and have lost nothing
    private List<Integer> whole(int members, Loss loss, Ahead stopped) {
        return others(members, stopped.member()).stream()
                                                .filter(i -> loss == Loss.NOTHING || i != stopped.seated())
                                                .toList();
    }

    private Ahead stopWithOneAhead(int members, Loss loss) throws Exception {
        Ahead stopped;
        try (var committee = committee("before", members)) {
            begin(committee);
            assertEquals("loading", committee.ask("load 1000"));
            stopped = committee.leaveOneAhead();
        }
        var home = new File(directory, "member-" + stopped.seated());
        switch (loss) {
            case STORE -> delete(home);
            case RECORDS -> delete(new File(home, "blocks.consensus"));
            case NOTHING -> {
            }
        }
        return stopped;
    }

    /**
     * Four members stop when they have agreed on the next view and not yet on the keys of its committee. When they start
     * again, two of them do not have the last member in their membership at first. The view must end all the same.
     */
    @Test
    public void aViewEndsThoughSomeDoNotKnowAMemberAtFirst() throws Exception {
        long assembled;
        try (var committee = committee("before", 4)) {
            begin(committee);
            assertEquals("loading", committee.ask("load 1000"));
            assembled = committee.assembled();
        }
        try (var committee = committee("after", 4)) {
            assertEquals("ok", committee.ask("log com.hellblazer.delos.choam.ViewAssembly=TRACE"));
            assertEquals("ok", committee.ask("log com.hellblazer.delos.choam.Producer=TRACE"));
            assertEquals("ok", committee.ask("forget 3 at 1,2"));
            assertEquals("started", committee.ask("start"));
            // these two wait a while for the member, and then go on without it
            assertTrue(Utils.waitForCondition(60_000, 100, () -> ask(committee, "active").equals("true")), "not active");
            assertEquals("ok", committee.ask("learn 3 at 1,2"));
            assertTrue(Utils.waitForCondition(60_000, 100, () -> views(committee).stream().allMatch(
                       v -> v > assembled)),
                       "The view with the assembly at: " + assembled + " has not ended, views: " + views(committee));
            assertEquals("ok", committee.ask("chains"));
        }
    }

    /**
     * The members stop when a view has just begun, and start with memberships that differ. With three members known there
     * is no committee to choose, and with two and two that know the same there is no majority. Once all know the same, the
     * view ends.
     */
    @ParameterizedTest(name = "members: {0}, one is not known at first at: {1}")
    @CsvSource(delimiter = ';', value = { "4; 0,1,2", "4; 0,1", "5; 0,1" })
    public void aViewEndsOnceTheMembersKnowTheSame(int members, String without) throws Exception {
        var last = members - 1;
        try (var committee = committee("before", members)) {
            begin(committee);
            assertEquals("loading", committee.ask("load 1000"));
            committee.split(members);
        }
        try (var committee = committee("after", members)) {
            assertEquals("ok", committee.ask("forget " + last + " at " + without));
            assertEquals("started", committee.ask("start"));
            assertTrue(Utils.waitForCondition(60_000, 100, () -> ask(committee, "active").equals("true")), "not active");
            var begun = views(committee).stream().max(Comparator.naturalOrder()).orElseThrow();
            Thread.sleep(8_000);
            if (members == 4) { // else the committee may be the same with and without the member
                assertTrue(views(committee).stream().allMatch(v -> v <= begun),
                           "nothing to choose from, began: " + begun + " views: " + views(committee));
            }
            assertEquals("ok", committee.ask("learn " + last + " at " + without));
            assertViewsPass(committee, IntStream.range(0, members).boxed().toList(), begun);
        }
    }

    /**
     * A member has sent the transactions, and is gone for good when the others start again. What they have in their logs
     * is from it, and none of them has it in its membership any more. They go on from view to view.
     */
    @Test
    public void theOthersGoOnWithoutTheMemberThatSentTheTransactions() throws Exception {
        long assembled;
        try (var committee = committee("before", 5)) {
            begin(committee);
            assertEquals("loading", committee.ask("load 1000 by 4"));
            assembled = committee.assembled();
        }
        var rest = List.of(0, 1, 2, 3);
        try (var committee = committee("after", 5)) {
            assertEquals("ok", committee.ask("forget 4 at 0,1,2,3"));
            assertEquals("started", committee.ask("start " + numbers(rest)));
            assertTrue(Utils.waitForCondition(60_000, 100, () -> ask(committee, "active").equals("true")), "not active");
            assertViewsPass(committee, rest, assembled);
            var next = rest.stream().map(views(committee)::get).max(Comparator.naturalOrder()).orElseThrow();
            assertViewsPass(committee, rest, next);
            var inserted = "";
            for (int i = 0; i < 5 && !inserted.equals("ok"); i++) { // a member that has skipped blocks cancels what waits
                inserted = committee.ask("execute merge into t values (1)");
            }
            assertEquals("ok", inserted);
        }
    }

    private void assertViewsPass(CommitteeProcess committee, List<Integer> members, long height) throws Exception {
        assertTrue(Utils.waitForCondition(90_000, 100, () -> {
            var views = views(committee);
            return members.stream().allMatch(i -> views.get(i) > height);
        }), "No view after: " + height + " on: " + members + " views: " + views(committee));
        assertEquals("ok", committee.ask("chains"));
    }

    // start a new committee, and wait until it takes transactions
    private void begin(CommitteeProcess committee) throws InterruptedException {
        assertEquals("started", committee.ask("start"));
        assertTrue(Utils.waitForCondition(60_000, 100, () -> ask(committee, "active").equals("true")), "not active");
        var created = "";
        for (int i = 0; i < 5 && !created.equals("ok"); i++) { // a member that has skipped blocks cancels what waits
            created = committee.ask("execute create table if not exists t (id int primary key)");
        }
        assertEquals("ok", created);
    }

    private String ask(CommitteeProcess committee, String command) {
        try {
            return committee.ask(command);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private CommitteeProcess committee(String name, int members) throws Exception {
        var logs = new File("target/restart-stall");
        logs.mkdirs();
        return new CommitteeProcess(directory, name.equals("before"),
                                    new File(logs, directory.getName() + "-" + name + ".log"), members);
    }

    private void delete(File home) throws Exception {
        try (var files = Files.walk(home.toPath())) {
            for (var file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    private String numbers(List<Integer> members) {
        return members.stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    private enum Loss {
        NOTHING, RECORDS, STORE
    }

    private List<Long> views(CommitteeProcess committee) {
        var views = ask(committee, "views");
        return Arrays.stream(views.substring(1, views.length() - 1).split(", ")).map(Long::valueOf).toList();
    }
}
