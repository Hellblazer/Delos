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
import com.hellblazer.delos.membership.SigningMember;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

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

    private static List<Unit> round(int epoch, int level) {
        return List.of(PreUnit.newFreeUnit((short) 0, epoch, new Unit[4], level, ByteString.EMPTY,
                                           DigestAlgorithm.DEFAULT, members.get(0)));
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
        }, signalled::add, epoch -> {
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
                              epoch -> {
                              }, epoch -> handedOn.add("begins " + epoch));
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

        assertEquals(List.of("begins 0", "0:0", "0:3", "begins 1", "1:0"), handedOn);
    }

    @Test
    public void saysThatAnEpochBeginsOnceItOpensAfterTheOneBeforeWasOrdered() {
        var order = told();
        order.opened(0);
        order.offer(round(0, LAST));
        assertEquals(List.of("begins 0", "0:3"), handedOn);

        order.opened(1);

        assertEquals(List.of("begins 0", "0:3", "begins 1"), handedOn);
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
