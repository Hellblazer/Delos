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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A member with nothing to order makes no unit, though it has the parents for one, until it has one of the four reasons
 *
 * @author hal.hildebrand
 */
public class RestingCreatorTest {
    private static final long PACE = 1_000_000_000L;

    private static List<SigningMember> members;

    private final List<Unit> sent = new ArrayList<>();
    private final List<String> asked = new ArrayList<>(); // how the data of each unit was asked for
    private       boolean    data;
    private       boolean    unordered;
    private       long       now;
    private       long       step; // the time that passes with each look at the clock
    private       int        come = -1; // the level that units of the others have come up to
    private       Creator    creator;
    private       Unit[]     first;

    @BeforeAll
    public static void members() throws Exception {
        members = TestMembers.four();
    }

    private static Unit unit(int creator, Unit[] parents, int level) {
        return PreUnit.newFreeUnit((short) creator, 0, parents.clone(), level, ByteString.EMPTY, DigestAlgorithm.DEFAULT,
                                   members.get(creator));
    }

    private List<Integer> levels() {
        return sent.stream().map(Unit::level).toList();
    }

    /** All have made their first unit, and this member has the parents for its second */
    @BeforeEach
    public void begin() {
        begin(Duration.ofSeconds(1));
        assertEquals(List.of(0), levels(), "a unit without a reason");
        assertFalse(creator.isWaiting(), "a member that rests is not behind");
    }

    private void begin(Duration pace) {
        begin(pace, Duration.ZERO);
    }

    private void begin(Duration pace, Duration fastest) {
        start(pace, fastest);
        for (var i = 1; i < 4; i++) {
            creator.consume(first[i]);
        }
    }

    private void start(Duration pace, Duration fastest) {
        sent.clear();
        asked.clear();
        var config = Config.newBuilder().setnProc((short) 4).setPid((short) 0).setEpochLength(11)
                           .setNumberOfEpochs(-1).setSigner(members.get(0)).setSlowestPace(pace)
                           .setFastestPace(fastest).build();
        var source = new DataSource() {
            @Override
            public ByteString getData() {
                asked.add("waits");
                return ByteString.EMPTY;
            }

            @Override
            public ByteString getDataAtOnce() {
                asked.add("at once");
                return ByteString.EMPTY;
            }

            @Override
            public boolean hasData() {
                return data;
            }
        };
        creator = new Creator(config, source, new ArrayDeque<>(), sent::add,
                              e -> new EpochProofBuilder.epochProofImpl(config, e, new EpochProofBuilder.sharesDB(config,
                                                                                                                  new ConcurrentHashMap<>())),
                              members.toArray(Verifier[]::new), _ -> true, () -> -1, _ -> unordered, (_, level) -> level < come, () -> {
            var at = now;
            now += step;
            return at;
        });
        creator.start();
        first = new Unit[] { sent.getFirst(), unit(1, new Unit[4], 0), unit(2, new Unit[4], 0), unit(3, new Unit[4], 0) };
    }

    /** The others are at level 2. On their own level it waits for data as they do */
    @Test
    public void waitsForNoDataWhileItIsBehind() {
        start(Duration.ZERO, Duration.ZERO);
        var second = new Unit[] { unit(0, first, 1), unit(1, first, 1), unit(2, first, 1), unit(3, first, 1) };
        creator.consume(unit(1, second, 2));
        assertEquals(List.of(0), levels());
        creator.consume(unit(2, second, 2));
        assertEquals(List.of(0, 1, 2, 3), levels());
        assertEquals(List.of("at once", "waits", "waits"), asked);
    }

    /** What has come of the others is output after the units that let this one go on */
    @Test
    public void waitsForNoDataWhileUnitsAboveWaitToBeOutput() {
        start(Duration.ZERO, Duration.ZERO);
        come = 2;
        creator.consume(first[1]);
        creator.consume(first[2]);
        assertEquals(List.of(0, 1), levels());
        assertEquals(List.of("at once"), asked);
    }

    /** It has no time to lose, whatever the pace */
    @Test
    public void doesNotRestWhileUnitsAboveWaitToBeOutput() {
        come = 2;
        creator.wake();
        assertEquals(List.of(0, 1), levels());
    }

    /** One that lies could have the others make units without data */
    @Test
    public void waitsForDataIfOnlyOneIsAhead() {
        start(Duration.ZERO, Duration.ZERO);
        var second = new Unit[] { unit(0, first, 1), unit(1, first, 1), unit(2, first, 1), unit(3, first, 1) };
        creator.consume(unit(1, second, 2));
        creator.consume(first[2]);
        assertEquals(List.of(0, 1), levels());
        assertEquals(List.of("waits"), asked);
    }

    @Test
    public void goesOnWithSomethingToSay() {
        data = true;
        creator.wake();
        assertEquals(List.of(0, 1), levels());
    }

    @Test
    public void goesOnWhileAUnitWithDataIsNotOrdered() {
        unordered = true;
        creator.wake();
        assertEquals(List.of(0, 1), levels());
    }

    /** One is enough: those with a reason could otherwise wait for each other */
    @Test
    public void followsOneMemberAheadOfIt() {
        creator.consume(unit(2, first, 1));
        assertEquals(List.of(0, 1), levels());
    }

    @Test
    public void makesAUnitWhenItsLastIsOld() {
        now = PACE - 1;
        assertEquals(1, creator.wake(), "nanoseconds until the next");
        assertEquals(List.of(0), levels());

        now = PACE;
        assertEquals(PACE, creator.wake());
        assertEquals(List.of(0, 1), levels());
    }

    /** With a reason, or it would make units as fast as messages arrive */
    @Test
    public void makesNoUnitsFasterThanTheFastestPace() {
        begin(Duration.ofSeconds(1), Duration.ofMillis(10));
        data = true;
        assertEquals(10_000_000, creator.wake(), "nanoseconds until the next");
        now += 9_999_999;
        assertEquals(1, creator.wake());
        assertEquals(List.of(0), levels());

        now++;
        creator.wake();
        assertEquals(List.of(0, 1), levels());
    }

    /** One may lie, and would have the others go as fast as it does. It is a reason for a unit all the same */
    @Test
    public void followsOneMemberInItsOwnTime() {
        begin(Duration.ofSeconds(1), Duration.ofMillis(10));
        assertTrue(creator.consume(unit(2, first, 1)), "whoever paces this is not told that a unit is due soon");
        assertEquals(List.of(0), levels());

        now += 10_000_000;
        creator.wake();
        assertEquals(List.of(0, 1), levels());
    }

    @Test
    public void followsACorrectMemberAtOnce() {
        begin(Duration.ofSeconds(1), Duration.ofMillis(10));
        creator.consume(unit(2, first, 1));
        assertFalse(creator.consume(unit(3, first, 1)));
        assertEquals(List.of(0, 1), levels());
    }

    /** The clock goes on while it decides: what it decided counts, not what it would a moment later */
    @Test
    public void tellsThatItRestedThoughTheUnitIsDueByNow() {
        begin(Duration.ofSeconds(1), Duration.ofMillis(10));
        now += 9_999_999;
        step = 1;
        assertTrue(creator.consume(unit(2, first, 1)));
        assertEquals(List.of(0), levels());
    }

    @Test
    public void doesNotRestUnlessItIsToldTo() {
        begin(Duration.ZERO);
        assertEquals(List.of(0, 1), levels());
    }

    /** It would be taken for zero, which is for members that do not rest */
    @Test
    public void aPaceOfLessThanAMillisecondIsRefused() {
        var builder = Config.newBuilder();
        assertEquals(Duration.ofSeconds(1), builder.getSlowestPace(), "members rest by default");
        assertThrows(IllegalArgumentException.class, () -> builder.setSlowestPace(Duration.ofNanos(1)));
        assertThrows(IllegalArgumentException.class, () -> builder.setSlowestPace(Duration.ofSeconds(-1)));
        assertEquals(Duration.ZERO, builder.setSlowestPace(Duration.ZERO).getSlowestPace());
        assertEquals(Duration.ofMillis(1), builder.setSlowestPace(Duration.ofMillis(1)).getSlowestPace());
        assertEquals(Duration.ofMillis(10), builder.getFastestPace());
        assertThrows(IllegalArgumentException.class, () -> builder.setFastestPace(Duration.ofNanos(1)));
        assertEquals(Duration.ZERO, builder.setFastestPace(Duration.ZERO).getFastestPace());
    }
}
