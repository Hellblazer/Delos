/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.Have;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.SigningMember;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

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
        assertEquals(late.out.indexOf(late.preblocks(0).getLast()) + 1, begins, late.out.toString());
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

    /** What it lacks is gone. It is told so, and takes part from the epoch it can get */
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

    @Test
    public void gossipNamesTheNewestAndTheUnfinishedOnly() throws Exception {
        var all = cutOffUntil(5, 4);

        assertEquals(List.of(3, 4), named(all.get(0)));
        assertEquals(Set.of(0, 1, 2, 3, 4), ((Map<?, ?>) field(Ethereal.class, all.get(0).ethereal, "epochs")).keySet());
        assertEquals(List.of(0), named(all.get(3)));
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
        var all = new ArrayList<Member>();
        for (var pid = 0; pid < 4; pid++) {
            all.add(new Member(pid, held));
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
        assertTrue(all.stream().anyMatch(m -> !m.lost.isEmpty()), "setup: nothing was lost");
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
                    var back = from.ethereal.processor().update(from == late ? withoutFirstEpoch(reply) : reply);
                    to.ethereal.processor().updateFrom(to == late ? withoutFirstEpoch(back) : back);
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
            config = Config.newBuilder()
                           .setnProc((short) 4)
                           .setPid((short) pid)
                           .setEpochLength(11)
                           .setNumberOfEpochs(-1)
                           .setEpochsHeld(epochsHeld)
                           .setConsumerThreadCount(1)
                           .setSigner(members.get(pid))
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
            }, opened::add, "m" + pid, members.toArray(Verifier[]::new));
            ethereal.whenEpochBegins(epoch -> out.add("begins|" + epoch));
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
                assertEquals(creatorEpoch() > held.id(), field(Adder.class, held.adder(), "noMoreOwnUnits"),
                             "epoch " + held.id() + " of " + config.logLabel());
            }
        }

        Object creator() throws ReflectiveOperationException {
            return field(Ethereal.class, ethereal, "creator");
        }

        int creatorEpoch() throws ReflectiveOperationException {
            return ((AtomicInteger) field(Creator.class, creator(), "epoch")).get();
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
