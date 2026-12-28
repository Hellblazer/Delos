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
import com.hellblazer.delos.ethereal.proto.OrderedEpoch;
import com.hellblazer.delos.membership.SigningMember;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The preblocks of all epochs are one sequence: all of an epoch, then the next
 *
 * @author hal.hildebrand
 */
public class EpochOrderTest {

    private static final int LAST = 3;

    private static List<SigningMember> members;

    private final List<String> handedOn = new ArrayList<>();
    private final EpochOrder   order    = new EpochOrder(LAST, "test", r -> handedOn.add(
    r.getLast().epoch() + ":" + r.getLast().level()));

    @BeforeAll
    public static void members() throws Exception {
        members = TestMembers.four();
    }

    private static final Map<Integer, List<Unit>> made = new HashMap<>(); // each unit has a salt of its own

    private static List<Unit> round(int epoch, int level) {
        return made.computeIfAbsent(100 * epoch + level, _ -> List.of(
        PreUnit.newFreeUnit((short) 0, epoch, new Unit[4], level, ByteString.EMPTY, DigestAlgorithm.DEFAULT,
                            members.get(0))));
    }

    @Test
    public void roundsOfTheNextEpochAreHeldUntilTheLastOfThisOne() {
        order.offer(round(0, 0));
        order.offer(round(1, 0));
        order.offer(round(1, 1));
        order.offer(round(0, 1));
        order.offer(round(0, 2));
        assertEquals(List.of("0:0", "0:1", "0:2"), handedOn);

        order.offer(round(0, LAST));
        order.offer(round(1, 2));

        assertEquals(List.of("0:0", "0:1", "0:2", "0:3", "1:0", "1:1", "1:2"), handedOn);
    }

    @Test
    public void heldRoundsOfSeveralEpochsFollowOneAnother() {
        order.offer(round(2, 0));
        order.offer(round(1, 0));
        order.offer(round(1, LAST));
        order.offer(round(0, LAST));

        assertEquals(List.of("0:3", "1:0", "1:3", "2:0"), handedOn);
    }

    @Test
    public void roundsPastTheLastLevelAreNotHandedOn() {
        order.offer(round(0, LAST));
        order.offer(round(0, LAST + 1));
        order.offer(round(1, LAST + 1));
        order.offer(round(1, 0));

        assertEquals(List.of("0:3", "1:0"), handedOn);
    }

    @Test
    public void anEpochClosedUnfinishedStopsAllThatFollows() {
        order.offer(round(0, 0));
        order.offer(round(1, 0));

        order.closed(0);
        order.offer(round(0, LAST));
        order.offer(round(1, 1));

        assertEquals(List.of("0:0"), handedOn);
    }

    @Test
    public void closingAFinishedEpochStopsNothing() {
        order.offer(round(0, LAST));
        order.closed(0);
        order.offer(round(1, 0));

        assertEquals(List.of("0:3", "1:0"), handedOn);
    }

    @Test
    public void signalsTheEpochWhichHaltedItAndNoOther() {
        var signalled = new ArrayList<Integer>();
        var order = new EpochOrder(LAST, "test", r -> {
        }, signalled::add, _ -> {
        }, (_, _) -> {
        });
        order.offer(round(0, LAST));
        order.closed(0);
        assertEquals(List.of(), signalled);

        order.closed(1);
        order.closed(2);

        assertEquals(List.of(1), signalled);
    }

    private EpochOrder told() {
        return new EpochOrder(LAST, "test", r -> handedOn.add(r.getLast().epoch() + ":" + r.getLast().level()),
                              _ -> {
                              }, epoch -> handedOn.add("begins " + epoch), (epoch, all) -> {
            handedOn.add("record " + epoch + " of " + all.getRoundsCount());
            records.put(epoch, all);
        });
    }

    private final Map<Integer, OrderedEpoch> records = new HashMap<>();

    /** What another member that was not away has written down of an epoch with these levels */
    private OrderedEpoch elsewhere(int epoch, int... levels) {
        var all = OrderedEpoch.newBuilder();
        for (var level : levels) {
            all.addRounds(ByteString.copyFrom(round(epoch, level).getFirst().hash().getBytes()));
        }
        return all.build();
    }

    private static List<List<Unit>> rounds(int epoch, int... levels) {
        return Arrays.stream(levels).mapToObj(l -> round(epoch, l)).toList();
    }

    @Test
    public void goesOnWithWhatItIsGivenAndWithWhatItHolds() {
        var order = told();
        order.opened(0);
        order.offer(round(0, 0));
        order.opened(1);
        order.offer(round(1, 0));
        order.closed(0);
        assertTrue(order.isHalted());
        assertEquals(0, order.lacking());
        assertEquals(-1, order.reachable());
        order.offer(round(1, 1));

        assertTrue(order.agrees(0, elsewhere(0, 0, 1, LAST)));
        assertTrue(order.give(0, rounds(0, 0, 1, LAST)));

        assertEquals(List.of("begins 0", "0:0", "0:1", "0:3", "begins 1", "1:0", "1:1"), handedOn);
        assertFalse(order.isHalted());
        assertEquals(1, order.epoch());
        assertEquals(1, order.reachable());
        assertFalse(order.give(0, rounds(0, 0, 1, LAST)), "a second time");

        order.offer(round(1, LAST));
        assertEquals(List.of("record 1 of 3", "1:3"), handedOn.subList(7, 9));
    }

    @Test
    public void staysHaltedWhileTheNextIsLostToo() {
        var order = told();
        order.opened(0);
        order.lost(2);
        assertTrue(order.give(0, rounds(0, LAST)));
        assertTrue(order.isHalted());
        assertEquals(1, order.lacking());
        order.opened(1);
        assertTrue(order.give(1, rounds(1, LAST)));
        order.opened(2);
        assertTrue(order.give(2, rounds(2, LAST)));
        assertFalse(order.isHalted());
        assertEquals(3, order.reachable());
        assertEquals(List.of("begins 0", "0:3", "begins 1", "1:3", "begins 2", "2:3"), handedOn);
    }

    @Test
    public void doesNotAgreeToAnotherOrderThanItsOwn() {
        order.offer(round(0, 0));
        order.offer(round(0, 1));

        assertTrue(order.agrees(0, elsewhere(0, 0, 1, 2)));
        assertFalse(order.agrees(0, elsewhere(0, 1, 0, 2)));
        assertFalse(order.agrees(0, elsewhere(0, 0)));
        assertTrue(order.agrees(1, elsewhere(1, 1)), "it knows nothing of this one");
    }

    /** A round can still be on its way when the epoch is closed. A record without those before it would be wrong */
    @Test
    public void recordsNothingOfAnEpochThatWasClosed() {
        var order = told();
        order.opened(0);
        order.offer(round(1, 0));
        order.closed(1);
        order.offer(round(1, LAST));
        order.closed(0);
        order.offer(round(0, LAST));
        assertEquals(Map.of(), records);
    }

    @Test
    public void anEpochThatCannotBeWrittenDownIsNotOrdered() {
        var order = new EpochOrder(LAST, "test", r -> handedOn.add("round"), _ -> {
        }, _ -> {
        }, (_, _) -> {
            throw new IllegalStateException("full");
        });
        assertThrows(IllegalStateException.class, () -> order.offer(round(0, LAST)));
        assertEquals(0, order.epoch());
        assertEquals(List.of(), handedOn);
    }

    @Test
    public void saysThatAnEpochBeginsBetweenTheOneBeforeAndItsOwnRounds() {
        var order = told();
        order.opened(0);
        order.offer(round(0, 0));
        order.opened(1); // a member which lags: epoch 1 is open, epoch 0 not all ordered
        order.offer(round(1, 0));
        assertEquals(List.of("begins 0", "0:0"), handedOn);

        order.offer(round(0, LAST));
        order.opened(1);

        assertEquals(List.of("begins 0", "0:0", "record 0 of 2", "0:3", "begins 1", "1:0"), handedOn);
    }

    @Test
    public void saysThatAnEpochBeginsOnceItOpensAfterTheOneBeforeWasOrdered() {
        var order = told();
        order.opened(0);
        order.offer(round(0, LAST));
        assertEquals(List.of("begins 0", "record 0 of 1", "0:3"), handedOn);

        order.opened(1);

        assertEquals(List.of("begins 0", "record 0 of 1", "0:3", "begins 1"), handedOn);
    }

    @Test
    public void saysNothingBeginsAfterItHasHalted() {
        var order = told();
        order.opened(0);
        order.opened(1);
        order.closed(0);
        order.opened(2);
        order.offer(round(0, LAST));

        assertEquals(List.of("begins 0"), handedOn);
    }
}
