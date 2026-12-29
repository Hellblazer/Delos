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
import com.hellblazer.delos.membership.SigningMember;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A member which has published its share of the end of an epoch goes on making units of it, since a member still
 * ordering the epoch may have no quorum of parents without them
 *
 * @author hal.hildebrand
 */
public class CreatorAfterShareTest {

    private static final int SHARE_LEVEL = 13; // where the timing unit of the last level, 10, is first decided
    private static final int TOP         = 16;
    private static final int LAST        = 10;
    private static final int CAP         = SHARE_LEVEL + 64; // the last level a member makes once it has published its share
    private static final int NEVER       = -1;

    private static List<SigningMember> members;

    private final List<Unit>    sent       = new ArrayList<>();
    private final Queue<Unit>   lastTiming = new ArrayDeque<>();
    private final AtomicInteger asked      = new AtomicInteger();

    @BeforeAll
    public static void members() throws Exception {
        members = TestMembers.four();
    }

    private static Unit unit(int creator, Unit[] parents, int level) {
        return PreUnit.newFreeUnit((short) creator, 0, parents.clone(), level, ByteString.EMPTY, DigestAlgorithm.DEFAULT,
                                   members.get(creator));
    }

    /** Member 0, with members 1 and 2 making one unit at each level and member 3 silent */
    private void run() {
        run(TOP, true);
    }

    /** @param ordered whether member 0 is given the timing unit of the last level, and so publishes its share */
    private void run(int top, boolean ordered) {
        run(top, ordered ? SHARE_LEVEL : NEVER, null);
    }

    /**
     * @param share  the level of the unit with the share of member 0
     * @param proofs the proofs of the end of an epoch, null for those with real shares
     */
    private void run(int top, int share, EpochProofBuilder proofs) {
        var creator = creator(proofs);
        creator.start();
        var previous = new Unit[4];
        for (var level = 0; level < top; level++) {
            var mine = sent.getLast();
            assertEquals(share == NEVER ? level : Math.min(level, share + 64), mine.level(), "member 0 stopped");
            var one = unit(1, previous, level);
            var two = unit(2, previous, level);
            if (level == share - 1) {
                // the timing units of the last level and of the round after it
                lastTiming.add(one);
                lastTiming.add(two);
            }
            creator.consume(one);
            creator.consume(two);
            previous = new Unit[] { mine, one, two, null };
        }
    }

    @Test
    public void goesOnMakingUnitsAfterItsShare() {
        run();

        assertEquals(IntStream.rangeClosed(0, TOP).boxed().toList(), sent.stream().map(Unit::level).toList());
        assertTrue(sent.stream().allMatch(u -> u.epoch() == 0));
    }

    /** Were the epoch never to end, its units would go on to the last height a unit id can hold */
    @Test
    public void makesNoUnitMoreThanSoFarPastItsShare() {
        run(CAP + 5, true);

        assertEquals(IntStream.rangeClosed(0, CAP).boxed().toList(), sent.stream().map(Unit::level).toList());
    }

    /**
     * A member that is behind can order the epoch from the units of the others before it makes its own at the last level.
     * No share counts at that level, where a unit is still one that is ordered, so its only one must not go there
     */
    @Test
    public void doesNotPutItsShareWhereItDoesNotCount() {
        run(LAST + 5, LAST, null);

        var shares = sent.stream().filter(u -> u.level() >= LAST && !u.data().isEmpty()).toList();
        assertEquals(List.of(LAST + 1), shares.stream().map(Unit::level).toList());

        // and it knows that it has sent it when it starts again
        var own = List.copyOf(sent);
        creator(null).restore(own);
        assertEquals(own, sent);
    }

    /** The others can need the units after a late share as much as those after an early one */
    @Test
    public void goesOnAsLongAfterALateShare() {
        var late = LAST + 100;
        run(late + 64 + 5, late, null);

        assertEquals(IntStream.rangeClosed(0, late + 64).boxed().toList(), sent.stream().map(Unit::level).toList());
        assertEquals(List.of(late),
                     sent.stream().filter(u -> u.level() > LAST && !u.data().isEmpty()).map(Unit::level).toList());
    }

    /** Also when it stopped in between, and starts again from the units it has written down */
    @Test
    public void goesOnAsLongAfterALateShareWhenRestarted() {
        var late = LAST + 100;
        run(late + 10, late, null);
        var own = List.copyOf(sent);
        var creator = creator(null);
        creator.restore(own);
        assertEquals(own, sent);
        var previous = new Unit[4];
        for (var level = 0; level < late + 64 + 5; level++) {
            var one = unit(1, previous, level);
            var two = unit(2, previous, level);
            creator.consume(one);
            creator.consume(two);
            previous = new Unit[] { sent.get(Math.min(level, sent.size() - 1)), one, two, null };
        }

        assertEquals(IntStream.rangeClosed(0, late + 64).boxed().toList(), sent.stream().map(Unit::level).toList());
    }

    /** A member which has not ordered the epoch needs every level it can get to do so */
    @Test
    public void isNotCappedBeforeItHasPublished() {
        run(CAP + 5, false);

        assertEquals(CAP + 5, sent.getLast().level());
    }

    /**
     * A member writes down each unit it sends, in that order. Stopped after the first unit of the next epoch it goes on
     * from there, so its share must be written by then: with another member silent the others can't do without it
     */
    @Test
    public void sendsItsShareBeforeItLeavesTheEpoch() {
        var share = ByteString.copyFromUtf8("share");
        run(SHARE_LEVEL, SHARE_LEVEL, new EpochProofBuilder() {
            @Override
            public ByteString buildShare(Unit lastTimingUnit) {
                return share;
            }

            @Override
            public ByteString tryBuilding(Unit unit) {
                return unit.epoch() == 0 && share.equals(unit.data()) ? ByteString.copyFromUtf8("proof") : null;
            }

            @Override
            public boolean verify(Unit unit) {
                return true;
            }
        });

        var last = sent.subList(sent.size() - 2, sent.size());
        assertEquals(List.of(share, ByteString.copyFromUtf8("proof")), last.stream().map(Unit::data).toList());
        assertEquals(List.of(0, 1), last.stream().map(Unit::epoch).toList());
    }

    private Creator creator(EpochProofBuilder proofs) {
        var config = Config.newBuilder()
                           .setnProc((short) 4)
                           .setPid((short) 0)
                           .setEpochLength(11)
                           .setNumberOfEpochs(-1)
                           .setFastestPace(Duration.ZERO) // the test tells when it is their turn
                           .setSigner(members.get(0))
                           .build();
        return new Creator(config, () -> ByteString.copyFromUtf8("data" + asked.incrementAndGet()), lastTiming,
                           sent::add, e -> proofs != null ? proofs : new EpochProofBuilder.epochProofImpl(config, e,
                                                                                                          new EpochProofBuilder.sharesDB(
                                                                                                          config,
                                                                                                          new ConcurrentHashMap<>())),
                           members.toArray(Verifier[]::new));
    }

    private static Unit ofTheNextEpoch(ByteString data) {
        var dealings = new Unit[4];
        for (var creator = 0; creator < 3; creator++) {
            dealings[creator] = PreUnit.newFreeUnit((short) creator, 1, new Unit[4], 0, ByteString.EMPTY,
                                                    DigestAlgorithm.DEFAULT, members.get(creator));
        }
        return PreUnit.newFreeUnit((short) 1, 1, dealings, 1, data, DigestAlgorithm.DEFAULT, members.get(1));
    }

    /** A member that is behind has ordered the next epoch already: its share of that is due when it gets there */
    @Test
    public void leavesTheTimingUnitOfALaterEpochForThen() {
        var later = ofTheNextEpoch(ByteString.EMPTY);
        lastTiming.add(later);

        run();

        assertEquals(1, sent.stream().filter(u -> u.level() > LAST && !u.data().isEmpty()).count(), "its share of this");
        assertTrue(lastTiming.contains(later));
    }

    /** What a unit of a later epoch says of the end of that is no proof that this one has ended */
    @Test
    public void aShareOfALaterEpochDoesNotEndThisOne() {
        var share = ByteString.copyFromUtf8("share");
        var config = Config.newBuilder().setnProc((short) 4).setPid((short) 0).setEpochLength(11)
                           .setNumberOfEpochs(-1).setFastestPace(Duration.ZERO)
                           .setSigner(members.get(0)).build();
        var creator = new Creator(config, () -> ByteString.EMPTY, lastTiming, sent::add, _ -> new EpochProofBuilder() {
            @Override
            public ByteString buildShare(Unit lastTimingUnit) {
                return share;
            }

            @Override
            public ByteString tryBuilding(Unit unit) {
                return share.equals(unit.data()) ? ByteString.copyFromUtf8("proof") : null;
            }

            @Override
            public boolean verify(Unit unit) {
                return true;
            }
        }, members.toArray(Verifier[]::new));
        creator.start();

        creator.consume(ofTheNextEpoch(share));

        assertEquals(List.of(0), sent.stream().map(Unit::epoch).toList());
    }

    @Test
    public void saysThatItWaitsUntilItMayEnterTheNextEpoch() {
        var may = new AtomicBoolean();
        var config = Config.newBuilder().setnProc((short) 4).setPid((short) 0).setEpochLength(11)
                           .setNumberOfEpochs(-1).setFastestPace(Duration.ZERO)
                           .setSigner(members.get(0)).build();
        var creator = new Creator(config, () -> ByteString.EMPTY, lastTiming, sent::add, _ -> new EpochProofBuilder() {
            @Override
            public ByteString buildShare(Unit lastTimingUnit) {
                return ByteString.EMPTY;
            }

            @Override
            public ByteString tryBuilding(Unit unit) {
                return null;
            }

            @Override
            public boolean verify(Unit unit) {
                return true;
            }
        }, members.toArray(Verifier[]::new), epoch -> epoch == 0 || may.get(), () -> -1, _ -> true,
                                  (_, _) -> false, System::nanoTime);
        creator.start();
        assertFalse(creator.isWaiting());

        creator.consume(PreUnit.newFreeUnit((short) 1, 1, new Unit[4], 0, ByteString.copyFromUtf8("proof"),
                                            DigestAlgorithm.DEFAULT, members.get(1)));
        assertTrue(creator.isWaiting());
        creator.resume();
        assertTrue(creator.isWaiting());

        may.set(true);
        creator.resume();
        assertFalse(creator.isWaiting());
        assertEquals(List.of(0, 1), sent.stream().map(Unit::epoch).toList());
    }

    @Test
    public void publishesOneShareAndNothingElseAfterIt() {
        run();

        var pastTheLast = sent.stream().filter(u -> u.level() > 10 && !u.data().isEmpty()).map(Unit::level).toList();
        assertEquals(List.of(SHARE_LEVEL), pastTheLast);
        assertEquals(1, lastTiming.size(), "the timing unit of the later round was taken for a second share");
        assertEquals(9, asked.get(), "data asked of the source past the last level");
    }
}
