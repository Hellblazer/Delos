/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.Have;
import com.hellblazer.delos.ethereal.proto.LogEntry;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.SigningMember;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

import static com.hellblazer.delos.ethereal.TestMembers.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A member which is done with an epoch goes on taking and voting on its units, and a member which lags produces all of
 * it before anything of the next
 *
 * @author hal.hildebrand
 */
@Timeout(120)
public class EpochKeptLiveTest {

    private static final int MAX_SIZE = 1024 * 1024;

    private static List<SigningMember> members;

    private final List<Member> started = new ArrayList<>();
    private       int          withheld = -1; // the epoch of which the third member keeps its share of the end
    private       int          proving = 4; // the members whose values can be checked, from the first
    private       boolean      asking; // whether those that have lost epochs ask for them

    @BeforeAll
    public static void members() throws Exception {
        members = TestMembers.four();
    }

    private static Object field(Class<?> type, Object target, String name) throws ReflectiveOperationException {
        var f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static Update withoutFirstEpoch(Update u) {
        return Update.newBuilder()
                     .addAllMissings(u.getMissingsList().stream().filter(m -> m.getEpoch() != 0).toList())
                     .build();
    }

    @AfterEach
    public void after() {
        started.forEach(m -> m.ethereal.stop());
    }

    /** A committee member in epoch 1, opened by two others' dealings */
    private Member inEpochOne() throws Exception {
        var member = new Member(0);
        member.ethereal.processor().updateFrom(carrying(member.config, 1, List.copyOf(dealings(members, 1, 2, 3))));
        assertEquals(List.of(0, 1), member.opened);
        return member;
    }

    @Test
    public void tellsItsCallerWhenAnEpochIsDroppedUnfinished() throws Exception {
        var member = new Member(0, 2);
        member.ethereal.processor().updateFrom(carrying(member.config, 1, List.copyOf(dealings(members, 1, 2, 3))));
        var halted = new ArrayList<Integer>();
        member.ethereal.whenHalted(halted::add);
        assertEquals(List.of(), halted);

        member.ethereal.processor().updateFrom(carrying(member.config, 2, List.copyOf(dealings(members, 2, 1, 2, 3))));

        assertEquals(List.of(0, 1, 2), member.opened);
        assertEquals(List.of(0), halted);
    }

    @Test
    public void saysWhatItHoldsOfTheEpochBefore() throws Exception {
        var member = inEpochOne();

        var haves = member.ethereal.processor().gossip(DigestAlgorithm.DEFAULT.getOrigin()).getHavesList();

        assertEquals(List.of(0, 1), haves.stream().map(Have::getEpoch).sorted().toList());
    }

    @Test
    public void answersForTheEpochBeforeAPeerWhichDoesNotNameIt() throws Exception {
        var member = inEpochOne();

        var update = member.ethereal.processor()
                                    .gossip(Gossip.newBuilder().addHaves(have(member.config, 1)).build());

        assertTrue(update.getMissingsList().stream().map(Missing::getEpoch).anyMatch(e -> e == 0));
    }

    @Test
    public void takesAUnitOfTheEpochBeforeFromAReply() throws Exception {
        var member = inEpochOne();
        var unit = dealing(4, 1, 0, ByteString.EMPTY, members.get(1));

        member.ethereal.processor().updateFrom(carrying(member.config, 0, List.of(unit)));

        assertTrue(adder(member.ethereal, 0).getWaiting().containsKey(unit.hash()));
    }

    @Test
    public void takesAUnitOfTheEpochBeforeFromAnUpdate() throws Exception {
        var member = inEpochOne();
        var unit = dealing(4, 1, 0, ByteString.EMPTY, members.get(1));

        member.ethereal.processor().update(carrying(member.config, 0, List.of(unit)));

        assertTrue(adder(member.ethereal, 0).getWaiting().containsKey(unit.hash()));
    }

    /**
     * Members 0 to 2 are a quorum and go on into epoch 1; member 3 takes part for a while, then gets nothing of epoch 0
     * until it has decided rounds of epoch 1
     *
     * @return the four members, the last of which lags
     */
    private List<Member> oneLagging(AtomicInteger publishedAndStillThere) throws Exception {
        var all = new ArrayList<Member>();
        for (var pid = 0; pid < 4; pid++) {
            all.add(new Member(pid));
        }
        var late = all.get(3);
        rounds(all, null, 2, publishedAndStillThere);

        var round = 0;
        for (; round < 100 && !(late.opened.contains(1)
                                && adder(late.ethereal, 1).getDag().maxLevel() >= 7); round++) {
            rounds(all, late, 1, publishedAndStillThere);
        }
        assertTrue(round < 100, "the laggard never got far into epoch 1");
        assertTrue(late.preblocks(1).isEmpty(), "preblocks of epoch 1 before all of epoch 0");
        assertTrue(late.opened.contains(1), "the epoch is open");
        assertFalse(late.out.contains("begins|1"), "told epoch 1 begins with preblocks of epoch 0 still to come");
        assertTrue(late.preblocks(0).size() < all.get(0).preblocks(0).size(), "the laggard does not lag");
        assertTrue(adder(late.ethereal, 1).getDag().maxLevel() >= 7);
        // it left epoch 0 by others' dealings, without a share of its own
        assertFalse((Boolean) ((java.util.concurrent.atomic.AtomicBoolean) field(Creator.class, late.creator(),
                                                                                "epochDone")).get());
        assertTrue(publishedAndStillThere.get() > 0, "no member was seen which had published its share and not left");

        return all;
    }

    @Test
    public void aLaggardProducesAllOfAnEpochBeforeAnyOfTheNext() throws Exception {
        var publishedAndStillThere = new AtomicInteger();
        var all = oneLagging(publishedAndStillThere);
        var late = all.get(3);

        late.ethereal.completeIt(1); // epoch 1 is the last: nothing of epoch 0 may say it is
        // Not a fixed number of rounds: a candidate for a timing unit which too few saw to be chosen at once is only
        // rejected a dozen levels on, and the rounds after it wait for that
        for (var i = 0; i < 60 && late.saidLast.isEmpty(); i++) {
            rounds(all, null, 1, publishedAndStillThere);
        }

        var whole = all.get(0).out;
        var common = Math.min(whole.size(), late.out.size());
        assertEquals(whole.subList(0, common), late.out.subList(0, common));
        assertEquals(all.get(0).preblocks(0), late.preblocks(0));
        assertFalse(late.preblocks(1).isEmpty());
        // Between the two, at the member which lagged as at the others, whose preblocks and these compare above
        assertEquals("begins|0", late.out.getFirst());
        var begins = late.out.indexOf("begins|1");
        assertEquals(late.out.indexOf(late.preblocks(0).getLast()) + 2, begins, late.out.toString());
        assertTrue(late.out.get(begins - 1).startsWith("draw|0|"), late.out.toString());
        assertEquals(late.out.indexOf(late.preblocks(1).getFirst()) - 1, begins, late.out.toString());
        var firstOfTheNext = late.out.indexOf(late.preblocks(1).getFirst());
        assertFalse(late.saidLast.isEmpty(), "no preblock said it was the last");
        assertTrue(late.saidLast.stream().allMatch(i -> i > firstOfTheNext),
                   "a preblock of epoch 0 said it was the last: " + late.saidLast);
    }

    /**
     * The caller decides that an epoch is the last on a thread of its own, and the next may be open by the time it says
     * so: the last preblock of the one it names says it is the last all the same
     */
    @Test
    public void theLastPreblockOfAnEpochSaysSoAlsoWhenTheNextIsOpenByThen() throws Exception {
        var publishedAndStillThere = new AtomicInteger();
        var all = oneLagging(publishedAndStillThere);
        var late = all.get(3);
        assertTrue(late.opened.contains(1), "setup: epoch 1 is not open");

        late.ethereal.completeIt(0);
        for (var i = 0; i < 60 && late.preblocks(1).isEmpty(); i++) {
            rounds(all, null, 1, publishedAndStillThere);
        }

        assertEquals(all.get(0).preblocks(0), late.preblocks(0));
        var lastOfTheEpoch = late.out.indexOf(late.preblocks(0).getLast());
        assertTrue(late.saidLast.contains(lastOfTheEpoch), "the last preblock of epoch 0 does not say so: " + late.saidLast);
    }

    /** The others open an epoch only after so many more that they still hold the first which this member lacks */
    @Test
    public void aMemberCutOffForEpochsGetsAllOfThem() throws Exception {
        var all = cutOffUntil(5, 4);
        var late = all.get(3);
        var halted = new CopyOnWriteArrayList<Integer>();
        late.ethereal.whenHalted(halted::add);
        var has = all.get(0).out.size();

        for (var i = 0; i < 300 && late.out.size() < has; i++) {
            rounds(all, null, 1, new AtomicInteger());
        }

        assertEquals(List.of(), halted);
        assertTrue(late.out.size() >= has, "has: " + late.out.size() + " of: " + has);
        assertEquals(all.get(0).out.subList(0, has), late.out.subList(0, has));
        // and it is one of them again: with another gone the three go on
        var three = List.of(all.get(0), all.get(1), late);
        var before = late.creatorEpoch();
        for (var i = 0; i < 300 && late.creatorEpoch() < before + 2; i++) {
            rounds(three, null, 1, new AtomicInteger());
        }
        assertTrue(late.creatorEpoch() >= before + 2, "they do not go on without the fourth");
        var common = Math.min(all.get(0).out.size(), late.out.size());
        assertEquals(all.get(0).out.subList(0, common), late.out.subList(0, common));
    }

    /**
     * What a member gets of an epoch before it is in it is not lost: with one other gone it goes on with the rest. The
     * first units of two epochs come at once, and all of the second before anything else of the first
     */
    @Test
    public void aMemberGoesOnWithUnitsOfAnEpochItGotBeforeItWasInIt() throws Exception {
        var all = gotTheSecondEpochBeforeTheRestOfTheFirst(null);
        var late = all.get(3);

        var three = List.of(all.get(0), all.get(1), late);
        for (var i = 0; i < 300 && three.stream().anyMatch(m -> !m.out.contains("begins|4")); i++) {
            rounds(three, null, 1, new AtomicInteger());
        }

        assertTrue(three.stream().allMatch(m -> m.out.contains("begins|4")), "they stopped at: " + late.out.getLast());
        var common = Math.min(all.get(0).out.size(), late.out.size());
        assertEquals(all.get(0).out.subList(0, common), late.out.subList(0, common));
    }

    /** Nor is it lost when the member stops there, and starts again from its log */
    @Test
    public void aMemberThatIsBehindGoesOnAfterARestart(@TempDir Path dir) throws Exception {
        var log = dir.resolve("log");
        var all = gotTheSecondEpochBeforeTheRestOfTheFirst(log);
        assertEquals(0, all.get(3).creatorEpoch(), "setup");
        all.get(3).ethereal.stop();
        var again = new Member(3, 5, new FileConsensusLog(log));
        again.quiesce();
        assertEquals(List.of(0, 1, 2), again.opened, "setup");

        var three = List.of(all.get(0), all.get(1), again);
        for (var i = 0; i < 300 && three.stream().anyMatch(m -> !m.out.contains("begins|4")); i++) {
            rounds(three, null, 1, new AtomicInteger());
        }

        assertTrue(three.stream().allMatch(m -> m.out.contains("begins|4")), "they stopped at: " + again.out.getLast());
        var common = Math.min(all.get(0).out.size(), again.out.size());
        assertEquals(all.get(0).out.subList(0, common), again.out.subList(0, common));
    }

    /** What it is given while it makes units of an epoch that the others have ended is not ordered with them */
    @Test
    public void aMemberThatRestartsIsBehindUntilItIsWhereTheOthersAre(@TempDir Path dir) throws Exception {
        var log = dir.resolve("log");
        var all = cutOffUntil(5, 2, log);
        all.forEach(m -> assertFalse(m.ethereal.isBehind(), "it has not restarted"));
        assertEquals(0, all.get(3).creatorEpoch(), "setup");
        all.get(3).ethereal.stop();
        var again = new Member(3, 5, new FileConsensusLog(log));
        again.quiesce();
        assertTrue(again.ethereal.isBehind(), "it has heard from nobody");

        var group = List.of(all.get(0), all.get(1), all.get(2), again);
        for (var i = 0; i < 300 && again.ethereal.isBehind(); i++) {
            rounds(group, null, 1, new AtomicInteger());
        }
        assertFalse(again.ethereal.isBehind());
        assertTrue(again.creatorEpoch() >= 2, "it is in: " + again.creatorEpoch());
    }

    /** Nobody is ahead of anybody then, and it takes no more than to hear so */
    @Test
    public void noMemberIsBehindAfterAllHaveRestarted(@TempDir Path dir) throws Exception {
        var all = new ArrayList<Member>();
        for (var pid = 0; pid < 4; pid++) {
            all.add(new Member(pid, 3, new FileConsensusLog(dir.resolve("log-" + pid))));
        }
        rounds(all, null, 3, new AtomicInteger());
        var again = again(all, dir);
        again.forEach(m -> assertTrue(m.ethereal.isBehind()));

        rounds(again, null, 2, new AtomicInteger());
        again.forEach(m -> assertFalse(m.ethereal.isBehind()));
    }

    /** One that names an epoch nobody is in keeps a member from taking transactions only until a unit of it is ordered */
    @Test
    public void aNameWithoutAnEpochIsForgotten(@TempDir Path dir) throws Exception {
        var all = new ArrayList<Member>();
        for (var pid = 0; pid < 4; pid++) {
            all.add(new Member(pid, 3, new FileConsensusLog(dir.resolve("log-" + pid))));
        }
        rounds(all, null, 3, new AtomicInteger());
        all.get(3).ethereal.stop();
        var again = new Member(3, 3, new FileConsensusLog(dir.resolve("log-3")));
        again.ethereal.processor().gossip(
        Gossip.newBuilder().addHaves(Have.newBuilder().setEpoch(1_000_000)).build());

        var group = List.of(all.get(0), all.get(1), all.get(2), again);
        rounds(group, null, 1, new AtomicInteger());
        assertTrue(again.ethereal.isBehind());
        for (var i = 0; i < 300 && again.ethereal.isBehind(); i++) {
            rounds(group, null, 1, new AtomicInteger());
        }
        assertFalse(again.ethereal.isBehind());
    }

    /** @param log where the member that is behind, the last, writes its log, or null */
    private List<Member> gotTheSecondEpochBeforeTheRestOfTheFirst(Path log) throws Exception {
        var all = cutOffUntil(5, 2, log);
        var late = all.get(3);
        var sender = all.get(2);
        rounds(all.subList(0, 3), null, 1, new AtomicInteger());
        for (var epoch = 1; epoch <= 2; epoch++) {
            var dealings = allOf(sender, epoch).getUnitsList()
                                               .stream()
                                               .filter(u -> PreUnit.decode(u.getId()).height() == 0)
                                               .toList();
            late.ethereal.processor()
                         .updateFrom(Update.newBuilder()
                                           .addMissings(Missing.newBuilder().setEpoch(epoch).addAllUnits(dealings))
                                           .build());
        }
        late.ethereal.processor().updateFrom(Update.newBuilder().addMissings(allOf(sender, 2)).build());
        late.quiesce();
        assertEquals(List.of(0, 1, 2), late.opened, "setup");
        return all;
    }

    /** Honest members only. Now and then what a member that is behind gets of an epoch lacks the votes, for want of room */
    @Test
    public void aMemberCatchesUpWhenVotesComeLate() throws Exception {
        for (var seed = 0; seed < 3; seed++) {
            var all = cutOffUntil(5, 3);
            var late = all.get(3);
            var random = new Random(seed);
            for (var i = 0; i < 40; i++) {
                for (var from : all) {
                    for (var to : all) {
                        if (from == to) {
                            continue;
                        }
                        var reply = to.ethereal.processor()
                                               .gossip(from.ethereal.processor()
                                                                    .gossip(DigestAlgorithm.DEFAULT.getOrigin()));
                        var back = from.ethereal.processor()
                                                .update(from == late ? withoutSomeVotes(reply, random) : reply);
                        to.ethereal.processor().updateFrom(to == late ? withoutSomeVotes(back, random) : back);
                        for (var m : all) {
                            m.quiesce();
                        }
                    }
                }
            }
            var has = all.get(0).out.size();
            for (var i = 0; i < 40 && late.out.size() < has; i++) {
                rounds(all, null, 1, new AtomicInteger());
            }
            assertTrue(late.out.size() >= has, "seed: " + seed + " has: " + late.out.size() + " of: " + has);
            assertEquals(all.get(0).out.subList(0, has), late.out.subList(0, has));
            all.forEach(m -> m.ethereal.stop());
        }
    }

    private static Update withoutSomeVotes(Update update, Random random) {
        var some = Update.newBuilder();
        update.getMissingsList()
              .forEach(m -> some.addMissings(
              random.nextDouble() < 0.7 ? m.toBuilder().clearPrevotes().clearCommits().build() : m));
        return some.build();
    }

    private static Missing allOf(Member member, int epoch) throws ReflectiveOperationException {
        var nothing = Ethereal.class.getDeclaredMethod("nothingOf", int.class);
        nothing.setAccessible(true);
        return adder(member.ethereal, epoch).updateFor((Have) nothing.invoke(null, epoch));
    }

    /** What it lacks is gone, and it is told so */
    @Test
    public void aMemberCutOffForTooManyEpochsIsTold() throws Exception {
        var all = cutOffUntil(3, 4);
        var late = all.get(3);
        var halted = new CopyOnWriteArrayList<Integer>();
        late.ethereal.whenHalted(halted::add);
        var had = List.copyOf(late.out);

        for (var i = 0; i < 100 && halted.isEmpty(); i++) {
            rounds(all, null, 1, new AtomicInteger());
        }

        assertEquals(List.of(0), halted);
        assertEquals(had, late.out);
    }

    /** Those counted need not have dropped what it lacks, but for one. It gets that, and has not halted any more */
    @Test
    public void aMemberToldTooEarlyThatItHaltedGoesOn() throws Exception {
        var all = cutOffUntil(3, 0);
        var late = all.get(3);
        var halted = new CopyOnWriteArrayList<Integer>();
        late.ethereal.whenHalted(halted::add);
        assertFalse(late.ethereal.isHalted());

        late.ethereal.processor().updateFrom(carrying(late.config, 3, List.copyOf(dealings(members, 3, 1, 2))));
        assertEquals(List.of(0), halted);
        assertTrue(late.ethereal.isHalted());

        for (var i = 0; i < 300 && !late.out.contains("begins|1"); i++) {
            rounds(all, null, 1, new AtomicInteger());
        }
        assertTrue(late.out.contains("begins|1"), "stopped at: " + late.out.getLast());
        assertFalse(late.ethereal.isHalted());
        assertEquals(List.of(0), halted);

        // and is told again if it is left behind again
        var lacking = Integer.parseInt(late.out.stream().filter(o -> o.startsWith("begins|")).toList().getLast().substring(7));
        late.ethereal.processor()
                     .updateFrom(carrying(late.config, lacking + 4,
                                          List.copyOf(dealings(members, lacking + 4, 1, 2))));
        assertEquals(2, halted.size(), "told of: " + halted);
        assertTrue(late.ethereal.isHalted());
    }

    /**
     * One of four has halted, and another is away for a while. Did the halted one make units, the two others would go on with
     * it until the one that is away has halted too, and no quorum would be left that outputs anything
     */
    @Test
    public void theOthersWaitForAMemberRatherThanHaltASecond() throws Exception {
        var all = cutOffUntil(3, 3); // they still hold the epochs by which it gets to theirs
        var gone = all.get(3);
        var away = all.get(2);
        var halted = new CopyOnWriteArrayList<Integer>();
        gone.ethereal.whenHalted(halted::add);
        var awayHalted = new CopyOnWriteArrayList<Integer>();
        away.ethereal.whenHalted(awayHalted::add);
        for (var i = 0; i < 100 && (halted.isEmpty() || gone.opened.getLast() < 3); i++) {
            rounds(all, null, 1, new AtomicInteger());
        }
        assertEquals(List.of(0), halted, "setup");
        assertTrue(gone.opened.contains(3), "setup: " + gone.opened);

        var has = all.getFirst().opened.getLast();
        for (var i = 0; i < 200; i++) {
            rounds(List.of(all.get(0), all.get(1), gone), null, 1, new AtomicInteger());
        }
        assertTrue(all.getFirst().opened.getLast() <= has + 1, "from: " + has + " to: " + all.getFirst().opened.getLast());

        var three = all.subList(0, 3);
        var until = "begins|" + (has + 4);
        for (var i = 0; i < 300 && !three.stream().allMatch(m -> m.out.contains(until)); i++) {
            rounds(all, null, 1, new AtomicInteger());
        }
        assertEquals(List.of(), awayHalted);
        for (var m : three) {
            assertTrue(m.out.contains(until), "stopped at: " + m.out.getLast());
            var common = Math.min(all.getFirst().out.size(), m.out.size());
            assertEquals(all.getFirst().out.subList(0, common), m.out.subList(0, common));
        }
        assertTrue(gone.creatorEpoch() <= 1, "it has halted in epoch 0, and makes units of: " + gone.creatorEpoch());
    }

    /**
     * Of four members one was away for so long that it halted, and then another falls silent, which had worked until then:
     * a liar may do that whenever it likes. If the halted one does not get what it lost, the two that are left output
     * nothing more, also after all three have been started again (Delos-lygu)
     *
     * @param until how far the others get while the one is away. At 3 they still hold the epochs by which it gets to
     *              theirs, and it has all later ones open. At 4 it has not, and at 8 it is behind by more than they hold
     */
    @ParameterizedTest
    @ValueSource(ints = { 3, 4, 8 })
    public void withoutTheLostEpochsAGroupStaysStuck(int until, @TempDir Path dir) throws Exception {
        var all = halted(until, dir);
        var left = List.of(all.get(0), all.get(1), all.get(3));

        rounds(left, null, 100, new AtomicInteger());
        var had = left.stream().map(m -> List.copyOf(m.out)).toList();
        rounds(left, null, 200, new AtomicInteger());
        assertEquals(had, left.stream().map(m -> List.copyOf(m.out)).toList(), "they go on");

        var again = again(left, dir);
        rounds(again, null, 300, new AtomicInteger());
        assertEquals(had, again.stream().map(m -> List.copyOf(m.out)).toList(), "they go on after a restart");
    }

    /**
     * The halted member gets the lost epochs from the two that are left. It then goes on in the first epoch that they still
     * hold, and all three go on with the same output, from the very first. So they do after a restart
     */
    @ParameterizedTest
    @ValueSource(ints = { 3, 4, 8 })
    public void aHaltedMemberGetsWhatItLostAndAGroupGoesOn(int until, @TempDir Path dir) throws Exception {
        var all = halted(until, dir);
        var left = List.of(all.get(0), all.get(1), all.get(3));
        rounds(left, null, 100, new AtomicInteger());

        asking = true;
        goOn(left, 4);

        goOn(again(left, dir), 4);
    }

    /** The liar works until the others have ordered an epoch, keeps its share of the end of it, and falls silent then */
    @Test
    public void aLiarKeepsItsShareAndFallsSilent(@TempDir Path dir) throws Exception {
        var all = halted(3, dir);
        var left = List.of(all.get(0), all.get(1), all.get(3));
        rounds(all, null, 1, new AtomicInteger());
        var newest = all.stream().mapToInt(m -> m.opened.getLast()).max().orElseThrow() + 1;
        withheld = newest;
        rounds(all, null, 60, new AtomicInteger());
        assertTrue(all.get(2).creatorEpoch() > newest, "setup: the liar has the shares of the others");
        rounds(left, null, 20, new AtomicInteger());
        assertEquals(newest, all.get(0).creatorEpoch(), "setup");
        assertEquals(newest, all.get(1).creatorEpoch(), "setup");
        assertTrue(all.get(3).ethereal.isHalted(), "setup");

        asking = true;
        goOn(left, 4);
    }

    /** The liar makes no units any more, but answers with what is wrong: first another order, or the right one and other units */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    public void aLiarGivesWhatIsWrong(boolean order, @TempDir Path dir) throws Exception {
        var all = halted(8, dir);
        var left = List.of(all.get(0), all.get(1), all.get(3));
        rounds(left, null, 100, new AtomicInteger());
        var late = all.get(3);
        var liar = all.get(2).ethereal.processor();
        var id = members.get(2).getId();
        var lies = 0;
        asking = true;
        for (var i = 0; i < 1000 && late.ethereal.isHalted(); i++) {
            for (var asked = late.ethereal.processor().asks(id); asked != null; asked = late.ethereal.processor().asks(id)) {
                var answer = liar.ordered(asked).toBuilder();
                if (asked.getUnits()) {
                    lies++;
                    answer.setUnits(0, answer.getUnits(0).toBuilder().setData(ByteString.copyFromUtf8("a lie")));
                } else if (order) {
                    lies++;
                    var rounds = new ArrayList<>(answer.getOrdered().getRoundsList());
                    Collections.reverse(rounds);
                    answer.getOrderedBuilder().clearRounds().addAllRounds(rounds);
                }
                late.ethereal.processor().answered(id, asked, answer.build());
            }
            ask(late, all.get(i % 2));
        }
        assertTrue(lies > 0, "setup");
        goOn(left, 4);
        goOn(again(left, dir), 4);
    }

    /** The member had voted for the other of two first units of a liar in the epoch that it is given, and starts again */
    @Test
    public void aMemberThatVotedForAnotherUnitTakesWhatWasOrdered(@TempDir Path dir) throws Exception {
        var all = new ArrayList<Member>();
        for (var pid = 0; pid < 4; pid++) {
            all.add(new Member(pid, 3, new FileConsensusLog(dir.resolve("log-" + pid))));
        }
        var late = all.get(3);
        var other = dealings(members, 0, 2);
        late.ethereal.processor().updateFrom(carrying(late.config, 0, List.copyOf(other)));
        late.quiesce();
        var others = all.subList(0, 3);
        for (var i = 0; i < 600 && others.stream().anyMatch(m -> !m.out.contains("begins|8")); i++) {
            rounds(others, null, 1, new AtomicInteger());
        }
        for (var i = 0; i < 100 && !late.ethereal.isHalted(); i++) {
            rounds(all, null, 1, new AtomicInteger());
        }
        assertTrue(late.ethereal.isHalted(), "setup");
        var left = List.of(all.get(0), all.get(1), late);

        asking = true;
        goOn(left, 4);
        goOn(again(left, dir), 4);
        var hash = latin(other.getFirst().hash().toDigeste().toByteString());
        var voted = FileConsensusLog.read(Files.copy(dir.resolve("log-3"), dir.resolve("copy")))
                                    .stream()
                                    .anyMatch(e -> latin(e.toByteString()).contains(hash));
        assertTrue(voted, "setup: no vote for the other unit");
    }

    private static String latin(ByteString bytes) {
        return bytes.toString(StandardCharsets.ISO_8859_1);
    }

    /** Without the share of this member of the end of the epoch it withholds, and all that shows it to others */
    private Update from(Member member, Update update) {
        if (withheld < 0 || member.config.pid() != 2) {
            return update;
        }
        var all = Update.newBuilder();
        for (var missing : update.getMissingsList()) {
            if (missing.getEpoch() <= withheld) {
                var some = missing.toBuilder().clearUnits();
                missing.getUnitsList()
                       .stream()
                       .filter(u -> PreUnit.decode(u.getId()).creator() != 2 || missing.getEpoch() < withheld
                       || PreUnit.decode(u.getId()).height() <= member.config.lastLevel() || u.getData().isEmpty())
                       .forEach(some::addUnits);
                all.addMissings(some);
            }
        }
        return all.build();
    }

    /** They stop while it is halted. Of what is open again after the start it has nothing but its log */
    @ParameterizedTest
    @ValueSource(ints = { 3, 4, 8 })
    public void aHaltedMemberGetsWhatItLostAfterAllHaveStoppedOnce(int until, @TempDir Path dir) throws Exception {
        var all = halted(until, dir);
        var left = List.of(all.get(0), all.get(1), all.get(3));
        rounds(left, null, 100, new AtomicInteger());

        asking = true;
        goOn(again(left, dir), 4);
    }

    /** It stops once it has all that was lost, and has not made a unit since */
    @ParameterizedTest
    @ValueSource(ints = { 4, 8 })
    public void aMemberStopsBetweenTheLostEpochsAndItsNextUnit(int until, @TempDir Path dir) throws Exception {
        var all = halted(until, dir);
        var left = new ArrayList<>(List.of(all.get(0), all.get(1), all.get(3)));
        var late = all.get(3);
        rounds(left, null, 100, new AtomicInteger());
        var was = late.creatorEpoch();
        var units = own(dir.resolve("log-3"), late);

        for (var i = 0; i < 1000 && late.ethereal.isHalted(); i++) {
            ask(late, left.get(i % 2));
            Thread.sleep(1);
        }
        assertFalse(late.ethereal.isHalted(), "setup");
        late.quiesce();
        assertEquals(was, late.creatorEpoch(), "setup");
        late.ethereal.stop();
        assertEquals(units, own(dir.resolve("log-3"), null), "setup: it has made units");
        var had = List.copyOf(late.out);

        var again = new Member(3, 3, new FileConsensusLog(dir.resolve("log-3")));
        assertEquals(had, again.out);
        assertFalse(again.ethereal.isHalted());
        left.set(2, again);
        asking = true;
        goOn(left, 4);
    }

    /** Units it had been given, but not the entry which says that this is all of the epoch */
    @Test
    public void aMemberThatStoppedWhileItWasGivenAnEpochAsksAgain(@TempDir Path dir) throws Exception {
        var all = halted(8, dir);
        var left = new ArrayList<>(List.of(all.get(0), all.get(1), all.get(3)));
        rounds(left, null, 100, new AtomicInteger());
        var late = all.get(3);
        late.ethereal.stop();
        all.get(0).ethereal.stop();
        var units = FileConsensusLog.read(dir.resolve("log-0"))
                                    .stream()
                                    .filter(e -> e.hasUnit() && e.getEpoch() == 0)
                                    .limit(5)
                                    .map(e -> LogEntry.newBuilder().setTaken(e.getUnit()).build())
                                    .toList();
        assertEquals(5, units.size(), "setup");
        try (var log = new FileConsensusLog(dir.resolve("log-3"))) {
            units.forEach(log::append);
        }
        left.set(0, new Member(0, 3, new FileConsensusLog(dir.resolve("log-0"))));
        left.set(2, new Member(3, 3, new FileConsensusLog(dir.resolve("log-3"))));
        asking = true;
        goOn(left, 4);
    }

    /** Nobody is silent for good: the member that was away is back before the next committee, and the others do not wait */
    @Test
    public void aMemberThatWasAwayIsBack(@TempDir Path dir) throws Exception {
        var all = halted(8, dir);
        asking = true;
        goOn(all, 6);
    }

    /** All get so many epochs further than any was, with the same output */
    private void goOn(List<Member> members, int epochs) throws Exception {
        var to = "begins|" + (members.stream().mapToInt(m -> m.opened.getLast()).max().orElseThrow() + epochs);
        for (var i = 0; i < 1000 && !members.stream().allMatch(m -> m.out.contains(to)); i++) {
            rounds(members, null, 1, new AtomicInteger());
        }
        for (var m : members) {
            assertTrue(m.out.contains(to), m.config.logLabel() + " is to get to: " + to + " stopped at: " + m.out.getLast()
            + " halted: " + m.ethereal.isHalted() + " its units: " + m.creatorEpoch());
            assertEquals(until(members.getFirst(), to), until(m, to));
            assertFalse(m.ethereal.isHalted());
        }
    }

    private static List<String> until(Member member, String entry) {
        return member.out.subList(0, member.out.indexOf(entry));
    }

    /** Stop them, and start them again from their logs */
    private List<Member> again(List<Member> stopped, Path dir) {
        stopped.forEach(m -> m.ethereal.stop());
        var again = new ArrayList<Member>();
        for (var m : stopped) {
            again.add(new Member(m.config.pid(), 3, new FileConsensusLog(dir.resolve("log-" + m.config.pid()))));
        }
        return again;
    }

    /** The units the member has made, by what it wrote down */
    private static long own(Path log, Member open) throws Exception {
        final List<LogEntry> entries;
        if (open == null) {
            entries = FileConsensusLog.read(log);
        } else {
            var copy = Files.copy(log, log.resolveSibling("copy"));
            entries = FileConsensusLog.read(copy);
        }
        return entries.stream()
                      .filter(LogEntry::hasUnit)
                      .filter(e -> PreUnit.decode(e.getUnit().getId()).creator() == 3)
                      .count();
    }

    private void ask(Member from, Member to) {
        var id = members.get(to.config.pid()).getId();
        var processor = from.ethereal.processor();
        for (var asked = processor.asks(id); asked != null; asked = processor.asks(id)) {
            processor.answered(id, asked, to.ethereal.processor().ordered(asked));
        }
    }

    /** The same, but the other does not fall silent: the three go on without the one that has halted */
    @ParameterizedTest
    @ValueSource(ints = { 3, 4, 8 })
    public void theOthersGoOnWithoutOneThatHasHalted(int until, @TempDir Path dir) throws Exception {
        var all = halted(until, dir);
        var to = "begins|" + (all.getFirst().opened.getLast() + 4);

        for (var i = 0; i < 300 && !all.subList(0, 3).stream().allMatch(m -> m.out.contains(to)); i++) {
            rounds(all, null, 1, new AtomicInteger());
        }

        assertTrue(all.subList(0, 3).stream().allMatch(m -> m.out.contains(to)), "stopped at: " + all.getFirst().out.getLast());
    }

    /** Four members with logs that hold three epochs. The last was away until the others were in the epoch, and has halted */
    private List<Member> halted(int until, Path dir) throws Exception {
        var all = new ArrayList<Member>();
        for (var pid = 0; pid < 4; pid++) {
            all.add(new Member(pid, 3, new FileConsensusLog(dir.resolve("log-" + pid))));
        }
        rounds(all, null, 2, new AtomicInteger());
        var others = all.subList(0, 3);
        for (var i = 0; i < 600 && others.stream().anyMatch(m -> !m.out.contains("begins|" + until)); i++) {
            rounds(others, null, 1, new AtomicInteger());
        }
        var gone = all.get(3);
        assertEquals(List.of(0), gone.opened, "setup");
        for (var i = 0; i < 100 && !(gone.ethereal.isHalted() && (until > 3 || gone.opened.getLast() >= 3)); i++) {
            rounds(all, null, 1, new AtomicInteger());
        }
        assertTrue(gone.ethereal.isHalted(), "setup");
        return all;
    }

    /** Before it would halt a member stops making units, and goes on when it has got what it lacked */
    @Test
    public void aMemberMakesNoUnitsWhereItWouldHaltNext() throws Exception {
        var all = cutOffUntil(3, 2);
        var late = all.get(3);
        for (var i = 0; i < 100 && late.opened.getLast() < 2; i++) {
            rounds(all, late, 1, new AtomicInteger());
        }
        assertEquals(List.of(0, 1, 2), late.opened, "setup");
        rounds(List.of(all.get(0), late), late, 20, new AtomicInteger());
        assertEquals(1, late.creatorEpoch());

        for (var i = 0; i < 300 && !late.out.contains("begins|4"); i++) {
            rounds(all.subList(1, 4), null, 1, new AtomicInteger());
        }
        assertTrue(late.out.contains("begins|4"), "stopped at: " + late.out.getLast());
    }

    /** Stopped while it waits it does not go into the next epoch either, before it has got what it lacks */
    @Test
    public void aMemberThatWaitsGoesOnWaitingAfterARestart(@TempDir Path dir) throws Exception {
        var log = dir.resolve("log");
        var all = cutOffUntil(3, 2, log);
        var late = all.get(3);
        for (var i = 0; i < 100 && late.opened.getLast() < 2; i++) {
            rounds(all, late, 1, new AtomicInteger());
        }
        rounds(List.of(all.get(0), late), late, 20, new AtomicInteger());
        assertEquals(1, late.creatorEpoch(), "setup");
        late.ethereal.stop();

        var again = new Member(3, 3, new FileConsensusLog(log));
        all = new ArrayList<>(List.of(all.get(0), all.get(1), all.get(2), again));
        for (var i = 0; i < 100 && again.opened.getLast() < 2; i++) {
            rounds(all, again, 1, new AtomicInteger());
        }
        rounds(List.of(all.get(0), again), again, 20, new AtomicInteger());
        assertEquals(1, again.creatorEpoch());

        for (var i = 0; i < 300 && !again.out.contains("begins|4"); i++) {
            rounds(all.subList(1, 4), null, 1, new AtomicInteger());
        }
        assertTrue(again.out.contains("begins|4"), "stopped at: " + again.out.getLast());
    }

    @Test
    public void gossipNamesTheNewestAndTheFirstUnfinishedOnly() throws Exception {
        var all = cutOffUntil(5, 4);

        assertEquals(List.of(3, 4), named(all.get(0)));
        assertEquals(Set.of(0, 1, 2, 3, 4), ((Map<?, ?>) field(Ethereal.class, all.get(0).ethereal, "epochs")).keySet());
        assertEquals(List.of(0), named(all.get(3)));

        // it hears nothing of epoch 0, and so opens the others and is done with none
        var late = all.get(3);
        for (var i = 0; i < 20 && late.opened.getLast() < 4; i++) {
            rounds(all, late, 1, new AtomicInteger());
        }
        assertEquals(4, late.opened.getLast(), "setup: " + late.opened);
        assertEquals(List.of(0, 3, 4), named(late));
    }

    private static List<Integer> named(Member member) {
        return member.ethereal.processor()
                              .gossip(DigestAlgorithm.DEFAULT.getOrigin())
                              .getHavesList()
                              .stream()
                              .map(Have::getEpoch)
                              .sorted()
                              .toList();
    }

    /** Four members, of which the last hears nothing after a few rounds until the others all have opened the epoch */
    private List<Member> cutOffUntil(int held, int epoch) throws Exception {
        return cutOffUntil(held, epoch, null);
    }

    private List<Member> cutOffUntil(int held, int epoch, Path log) throws Exception {
        var all = new ArrayList<Member>();
        for (var pid = 0; pid < 4; pid++) {
            all.add(new Member(pid, held, pid == 3 && log != null ? new FileConsensusLog(log) : ConsensusLog.NONE));
        }
        rounds(all, null, 2, new AtomicInteger());
        var others = all.subList(0, 3);
        for (var i = 0; i < 300 && others.stream().anyMatch(m -> !m.out.contains("begins|" + epoch)); i++) {
            rounds(others, null, 1, new AtomicInteger());
        }
        assertTrue(others.stream().allMatch(m -> m.opened.getLast() == epoch), "setup: " + others.getFirst().opened);
        assertEquals(List.of(0), all.get(3).opened);
        return all;
    }

    /** What a member had to say in an epoch is either output, by every member the same, or it is told that it is lost */
    @Test
    public void tellsWhatAnEpochEndedWithout() throws Exception {
        // which units come too late differs from run to run: now and then none does, and nobody has to be told anything
        for (var i = 0; i < 5; i++) {
            if (toldWhatAnEpochEndedWithout()) {
                return;
            }
            after();
            started.clear();
        }
        fail("setup: nothing was lost");
    }

    /** @return if anything was lost */
    private boolean toldWhatAnEpochEndedWithout() throws Exception {
        var all = new ArrayList<Member>();
        for (var pid = 0; pid < 4; pid++) {
            all.add(new Member(pid));
        }
        for (var i = 0; i < 200 && all.stream().anyMatch(m -> !m.out.contains("begins|3")); i++) {
            // every exchange of member 3 is with member 0, now and then, so that much of what it says comes too late
            rounds(i % 4 == 0 ? all : all.subList(0, 3), null, 1, new AtomicInteger());
        }

        for (var m : all) {
            assertTrue(m.out.contains("begins|3"), "setup: too slow: " + m.out);
            var ended = m.handedOut.stream().filter(d -> Integer.parseInt(d.substring(0, 1)) < 2).toList();
            for (var other : all) {
                var said = other.out.toString();
                for (var data : ended) {
                    assertNotEquals(m.lost.contains(data), said.contains(data + ",") || said.contains(data + "]"),
                                    data + " lost: " + m.lost + " at " + other.config.logLabel());
                }
            }
            assertEquals(new HashSet<>(m.lost).size(), m.lost.size(), "told twice");
        }
        return all.stream().anyMatch(m -> !m.lost.isEmpty());
    }

    /** All first units count for the draw that are ordered in the epoch, not only those that the first rounds had */
    @Test
    public void aFirstUnitThatComesLateCountsForTheDraw() throws Exception {
        var all = new ArrayList<Member>();
        for (var pid = 0; pid < 4; pid++) {
            all.add(new Member(pid));
        }
        var first = all.getFirst();
        for (var i = 0; i < 60 && first.preblocks(0).size() < 2; i++) {
            rounds(all.subList(0, 3), null, 1, new AtomicInteger());
        }
        assertTrue(first.preblocks(0).size() >= 2, "setup: nothing ordered without the last member");
        var dealt = new TreeMap<Short, Unit>();
        for (var m : all) {
            adder(m.ethereal, 0).getDag().iterateUnitsOnLevel(0, u -> {
                dealt.put(u.creator(), u);
                return true;
            });
            if (m == all.get(2)) {
                assertEquals(3, dealt.size(), "setup: the last member's is there already");
            }
        }
        assertEquals(4, dealt.size());

        for (var i = 0; i < 60 && !first.out.contains("begins|1"); i++) {
            rounds(all, null, 1, new AtomicInteger());
            for (var m : all) {
                var open = m.creatorEpoch();
                assertTrue(open == 0 || all.stream().filter(o -> !o.draws(0).isEmpty()).count() >= 3,
                           "shows its value before a quorum has ordered the epoch before");
            }
        }

        var values = first.config.levelValues();
        var expected = Ethereal.drawOf(List.copyOf(dealt.values()), values, 1, DigestAlgorithm.DEFAULT);
        assertEquals(List.of("draw|0|" + expected), first.draws(0));
    }

    /** As many values as may be of faulty members make no draw. The epochs go on */
    @Test
    public void nothingIsDrawnFromTheValueOfOneMember() throws Exception {
        proving = 1;
        var all = new ArrayList<Member>();
        for (var pid = 0; pid < 4; pid++) {
            all.add(new Member(pid));
        }
        for (var i = 0; i < 90 && !all.stream().allMatch(m -> m.out.contains("begins|1")); i++) {
            rounds(all, null, 1, new AtomicInteger());
        }
        for (var m : all) {
            assertEquals(List.of("draw|0|null"), m.draws(0), m.out.toString());
        }
    }

    /** Only those of the first so many members have proofs that hold */
    private LevelValues values() {
        var any = LevelValues.unproven(DigestAlgorithm.DEFAULT);
        var valid = proving;
        return new LevelValues() {
            @Override
            public int proofLength() {
                return any.proofLength();
            }

            @Override
            public byte[] prove(int epoch, int level) {
                return any.prove(epoch, level);
            }

            @Override
            public Digest value(Unit unit) {
                return unit.creator() < valid ? any.value(unit) : null;
            }
        };
    }

    /** Full mesh exchanges, the one given getting nothing of epoch 0 */
    private void rounds(List<Member> all, Member late, int count, AtomicInteger publishedAndStillThere) throws Exception {
        for (var i = 0; i < count; i++) {
            for (var from : all) {
                for (var to : all) {
                    if (from == to) {
                        continue;
                    }
                    var reply = to.ethereal.processor()
                                           .gossip(from.ethereal.processor()
                                                                .gossip(DigestAlgorithm.DEFAULT.getOrigin()));
                    reply = from(to, reply);
                    var back = from(from, from.ethereal.processor()
                                                       .update(from == late ? withoutFirstEpoch(reply) : reply));
                    to.ethereal.processor().updateFrom(to == late ? withoutFirstEpoch(back) : back);
                    if (asking) {
                        ask(from, to);
                    }
                    for (var m : all) {
                        m.quiesce();
                        m.checkToldOnlyOfWhatItHasLeft(publishedAndStillThere);
                    }
                }
            }
        }
    }

    private class Member {
        final Config        config;
        final Ethereal      ethereal;
        final List<Integer> opened = new CopyOnWriteArrayList<>();
        final List<String>  out    = new CopyOnWriteArrayList<>();
        final List<String>  handedOut = new CopyOnWriteArrayList<>();
        final List<String>  lost      = new CopyOnWriteArrayList<>();
        final List<Integer> saidLast = new CopyOnWriteArrayList<>(); // indexes of preblocks which said they are the last

        Member(int pid) {
            this(pid, 5);
        }

        Member(int pid, int epochsHeld) {
            this(pid, epochsHeld, ConsensusLog.NONE);
        }

        Member(int pid, int epochsHeld, ConsensusLog log) {
            config = Config.newBuilder()
                           .setnProc((short) 4)
                           .setPid((short) pid)
                           .setEpochLength(11)
                           .setNumberOfEpochs(-1)
                           .setFastestPace(Duration.ZERO) // the test tells when it is their turn
                           .setEpochsHeld(epochsHeld)
                           .setConsumerThreadCount(1)
                           .setSigner(members.get(pid))
                           .setLevelValues(values())
                           .build();
            var made = new AtomicInteger();
            ethereal = new Ethereal(config, MAX_SIZE, () -> {
                try {
                    var data = creatorEpoch() + ":" + pid + ":" + made.incrementAndGet();
                    handedOut.add(data);
                    return ByteString.copyFromUtf8(data);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            }, (preblock, last) -> {
                var data = preblock.stream().map(ByteString::toStringUtf8).toList();
                var epoch = data.stream().filter(d -> d.matches("\\d+:\\d+:\\d+")).findFirst().orElse("?");
                out.add(epoch.substring(0, Math.max(1, epoch.indexOf(':'))) + "|" + data);
                if (last) {
                    saidLast.add(out.size() - 1);
                }
            }, opened::add, "m" + pid, members.toArray(Verifier[]::new), _ -> true, log);
            ethereal.whenEpochBegins(epoch -> out.add("begins|" + epoch));
            ethereal.whenDrawn((epoch, draw) -> out.add("draw|" + epoch + "|" + draw.get()));
            ethereal.whenLost(data -> data.forEach(d -> lost.add(d.toStringUtf8())));
            started.add(this);
            ethereal.start();
        }

        /** A member stops making units of an epoch when it leaves it, not when it publishes its share of its end */
        void checkToldOnlyOfWhatItHasLeft(AtomicInteger publishedAndStillThere) throws Exception {
            var epochs = (Map<?, ?>) field(Ethereal.class, ethereal, "epochs");
            var done = (java.util.concurrent.atomic.AtomicBoolean) field(Creator.class, creator(), "epochDone");
            if (creatorEpoch() == 0 && done.get()) {
                publishedAndStillThere.incrementAndGet();
            }
            for (var e : epochs.values()) {
                var held = (Ethereal.epoch) e;
                // the creator holds its lock from when it is in an epoch until it has told those before
                synchronized (creator()) {
                    assertEquals(creatorEpoch() > held.id(), field(Adder.class, held.adder(), "noMoreOwnUnits"),
                                 "epoch " + held.id() + " of " + config.logLabel());
                }
            }
        }

        Object creator() throws ReflectiveOperationException {
            return field(Ethereal.class, ethereal, "creator");
        }

        int creatorEpoch() throws ReflectiveOperationException {
            return ((AtomicInteger) field(Creator.class, creator(), "epoch")).get();
        }

        List<String> draws(int epoch) {
            return out.stream().filter(p -> p.startsWith("draw|" + epoch + "|")).toList();
        }

        List<String> preblocks(int epoch) {
            return out.stream().filter(p -> p.startsWith(epoch + "|")).toList();
        }

        void quiesce() throws ReflectiveOperationException {
            var consumer = (ThreadPoolExecutor) field(Ethereal.class, ethereal, "consumer");
            while (consumer.getTaskCount() != consumer.getCompletedTaskCount()) {
                Thread.yield();
            }
        }
    }
}
