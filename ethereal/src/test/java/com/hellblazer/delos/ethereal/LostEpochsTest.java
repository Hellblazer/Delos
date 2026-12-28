/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.proto.EpochAnswer;
import com.hellblazer.delos.ethereal.proto.EpochAsked;
import com.hellblazer.delos.ethereal.proto.OrderedEpoch;
import com.hellblazer.delos.ethereal.proto.PreUnit_s;
import com.hellblazer.delos.membership.SigningMember;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * One of four has lost epochs and asks the three others, of which one may lie
 *
 * @author hal.hildebrand
 */
public class LostEpochsTest {
    private static final int MAX = 10_000;

    private static List<SigningMember> members;

    private final Map<Integer, List<PreUnit_s>> epochs  = new HashMap<>();
    private final List<Integer>                 lost    = new ArrayList<>();
    private final Set<Integer>                  own     = new HashSet<>();
    private final List<List<PreUnit_s>>         taken   = new ArrayList<>();
    private       boolean                       agrees  = true;
    private       boolean                       fails   = false; // once
    private       int                           lacking = 0;
    private       int                           newest  = 0; // that is lost
    private       long                          now     = 42;

    private final LostEpochs asker = new LostEpochs(2, 48, MAX, DigestAlgorithm.DEFAULT,
                                                    () -> lacking <= newest ? lacking : -1, epoch -> {
        if (own.contains(epoch)) {
            lacking++;
            return true;
        }
        return false;
    }, (epoch, ordered, units) -> {
        assertEquals(lacking, epoch);
        if (!agrees) {
            return false;
        }
        if (fails) {
            fails = false;
            throw new IllegalStateException("full");
        }
        assertEquals(ordered(epoch), ordered);
        taken.add(units);
        lacking++;
        return true;
    }, lost::add, () -> now, "test");

    @BeforeAll
    public static void members() throws Exception {
        members = TestMembers.four();
    }

    private static Digest id(int member) {
        return members.get(member).getId();
    }

    private static PreUnit_s unit(int epoch, int creator, String data) {
        return PreUnit.newFreeUnit((short) creator, epoch, new Unit[4], 0, ByteString.copyFromUtf8(data),
                                   DigestAlgorithm.DEFAULT, members.get(creator))
                      .toPreUnit_s()
                      .toBuilder()
                      .clearSignature() // it is kept without
                      .build();
    }

    private List<PreUnit_s> units(int epoch) {
        return epochs.computeIfAbsent(epoch, e -> List.of(unit(e, 0, "a"), unit(e, 1, "b"), unit(e, 2, "c")));
    }

    private OrderedEpoch ordered(int epoch) {
        return ordered(units(epoch));
    }

    /** The first unit is a round, the others are another */
    private static OrderedEpoch ordered(List<PreUnit_s> units) {
        var hashes = units.stream()
                          .map(u -> ByteString.copyFrom(PreUnit.hashOf(u, DigestAlgorithm.DEFAULT).getBytes()))
                          .toList();
        return OrderedEpoch.newBuilder()
                           .addRounds(hashes.getFirst())
                           .addRounds(ByteString.copyFrom(hashes.subList(1, hashes.size())))
                           .build();
    }

    private static EpochAnswer answer(OrderedEpoch ordered) {
        return EpochAnswer.newBuilder().setOrdered(ordered).build();
    }

    private static EpochAnswer answer(List<PreUnit_s> units) {
        return EpochAnswer.newBuilder().addAllUnits(units).build();
    }

    private void say(int member, OrderedEpoch ordered) {
        var asked = asker.asks(id(member));
        assertNotNull(asked);
        assertFalse(asked.getUnits());
        assertEquals(lacking, asked.getEpoch());
        asker.answered(id(member), asked, answer(ordered));
    }

    /** What it asks of this member, which it is to ask for units */
    private EpochAsked wantsUnitsOf(int member) {
        var asked = asker.asks(id(member));
        assertNotNull(asked, "nothing asked of: " + member);
        assertTrue(asked.getUnits());
        return asked;
    }

    private void honest(int member, EpochAsked asked) {
        asker.answered(id(member), asked,
                       asked.getUnits() ? answer(units(asked.getEpoch()).subList(asked.getFrom(), units(
                       asked.getEpoch()).size())) : answer(ordered(asked.getEpoch())));
    }

    /** @return whether it was asked */
    private boolean honest(int member) {
        var asked = asker.asks(id(member));
        if (asked != null) {
            honest(member, asked);
        }
        return asked != null;
    }

    @Test
    public void asksNothingWhenNothingIsLost() {
        newest = -1;
        assertNull(asker.asks(id(1)));
    }

    @Test
    public void believesNoOneAlone() {
        say(1, ordered(List.of(unit(0, 0, "x"), unit(0, 1, "y"))));
        assertNull(asker.asks(id(1)), "asked twice");
        say(2, ordered(0));
        assertNull(asker.asks(id(1)));
        assertNull(asker.asks(id(2)));
        say(3, ordered(0));

        var server = asker.asks(id(2)) != null ? 2 : 3;
        assertNull(asker.asks(id(1)), "it asks one that said something else");
        honest(server, wantsUnitsOf(server));

        assertEquals(List.of(units(0)), taken);
        assertNull(asker.asks(id(1)));
    }

    @Test
    public void takesNoUnitThatIsNotTheOneNamed() {
        say(1, ordered(0));
        say(2, ordered(0));
        var first = asker.asks(id(1)) != null ? 1 : 2;
        var second = 3 - first;
        asker.answered(id(first), wantsUnitsOf(first), answer(List.of(units(0).getFirst(), unit(0, 1, "other"))));

        // the first was right, and is kept
        assertEquals(1, wantsUnitsOf(second).getFrom());
        honest(second);
        assertEquals(List.of(units(0)), taken);

        // the one that failed is asked for units last from now on
        newest = 1;
        say(first, ordered(1));
        say(second, ordered(1));
        assertNull(asker.asks(id(first)));
        assertTrue(asker.asks(id(second)).getUnits());
    }

    /** The signature is not part of the hash, so a unit of any size could have the right one */
    @Test
    public void takesNoUnitThatIsTooLarge() {
        say(1, ordered(0));
        say(2, ordered(0));
        var first = asker.asks(id(1)) != null ? 1 : 2;
        var right = units(0).getFirst();
        var large = right.toBuilder()
                         .setSignature(right.getSignature().toBuilder().addSignatures(ByteString.copyFrom(new byte[MAX])))
                         .build();
        assertEquals(PreUnit.hashOf(right, DigestAlgorithm.DEFAULT), PreUnit.hashOf(large, DigestAlgorithm.DEFAULT));
        asker.answered(id(first), wantsUnitsOf(first), answer(List.of(large)));
        assertEquals(0, wantsUnitsOf(3 - first).getFrom());
    }

    /** What the hash does not cover could be anything, and would be written down and passed on */
    @Test
    public void keepsNothingThatTheHashDoesNotCover() {
        say(1, ordered(0));
        say(2, ordered(0));
        var server = asker.asks(id(1)) != null ? 1 : 2;
        var more = UnknownFieldSet.newBuilder()
                                  .addField(99, UnknownFieldSet.Field.newBuilder()
                                                                     .addLengthDelimited(ByteString.copyFromUtf8("more"))
                                                                     .build())
                                  .build();
        var padded = units(0).stream()
                             .map(u -> u.toBuilder()
                                        .setCrown(u.getCrown().toBuilder().setUnknownFields(more))
                                        .setSignature(Sig.newBuilder().addSignatures(ByteString.copyFromUtf8("any")))
                                        .setUnknownFields(more)
                                        .build())
                             .toList();
        asker.answered(id(server), wantsUnitsOf(server), answer(padded));
        assertEquals(List.of(units(0)), taken);
    }

    @Test
    public void asksTheFastestOfThoseWhoAnswer() {
        newest = 100;
        var asked = new HashMap<Integer, Integer>();
        while (lacking <= newest) {
            for (var i = 1; i < 4; i++) {
                var what = asker.asks(id(i));
                if (what != null) {
                    if (what.getUnits()) {
                        asked.merge(i, 1, Integer::sum);
                        now += i == 2 ? LostEpochs.TIME / 2 : 1_000; // still in time
                    }
                    honest(i, what);
                }
            }
        }
        assertTrue(asked.getOrDefault(2, 0) <= 1, "asked: " + asked);
    }

    @Test
    public void takesNoMoreUnitsThanThereAre() {
        say(1, ordered(0));
        say(2, ordered(0));
        var first = asker.asks(id(1)) != null ? 1 : 2;
        var more = new ArrayList<>(units(0));
        more.add(units(0).getFirst());
        asker.answered(id(first), wantsUnitsOf(first), answer(more));
        assertEquals(List.of(), taken);
        assertNotNull(wantsUnitsOf(3 - first));
    }

    @Test
    public void asksAnotherWhenOneDoesNotAnswerOrIsSlow() {
        say(1, ordered(0));
        say(2, ordered(0));
        say(3, ordered(0));
        var asked = new ArrayList<Integer>();
        for (var i = 1; i <= 3; i++) {
            if (asker.asks(id(i)) != null) {
                asked.add(i);
            }
        }
        assertEquals(1, asked.size(), "asked for the units: " + asked);
        asker.answered(id(asked.getFirst()), wantsUnitsOf(asked.getFirst()), null);
        for (var i = 1; i <= 3; i++) {
            if (!asked.contains(i) && asker.asks(id(i)) != null) {
                asked.add(i);
            }
        }
        assertEquals(2, asked.size());

        // one unit at a time, for ever
        var slow = asked.get(1);
        asker.answered(id(slow), wantsUnitsOf(slow), answer(units(0).subList(0, 1)));
        assertEquals(1, wantsUnitsOf(slow).getFrom());
        now += LostEpochs.TIME + 1;
        assertNull(asker.asks(id(slow)));
        var third = 6 - asked.get(0) - slow;
        assertEquals(1, wantsUnitsOf(third).getFrom());
        honest(third);
        assertEquals(List.of(units(0)), taken);
    }

    @Test
    public void whenAllHaveFailedTheyGetMoreTime() {
        say(1, ordered(0));
        say(2, ordered(0));
        var first = asker.asks(id(1)) != null ? 1 : 2;
        var second = 3 - first;
        now += LostEpochs.TIME + 1;
        assertNull(asker.asks(id(first)));
        assertNotNull(wantsUnitsOf(second));
        now += LostEpochs.TIME + 1;
        var again = asker.asks(id(1)) != null ? 1 : 2;
        now += LostEpochs.TIME + 1;
        assertNotNull(wantsUnitsOf(again));
        honest(again);
        assertEquals(List.of(units(0)), taken);
    }

    /** One that asks for time is not taken for a failure, but the time runs */
    @Test
    public void waitsForOneThatSaysLater() {
        say(1, ordered(0));
        say(2, ordered(0));
        var first = asker.asks(id(1)) != null ? 1 : 2;
        asker.answered(id(first), wantsUnitsOf(first), EpochAnswer.newBuilder().setLater(true).build());
        assertNull(asker.asks(id(first)));
        assertNull(asker.asks(id(3 - first)));
        now += LostEpochs.FIRST_DELAY;
        assertNotNull(wantsUnitsOf(first));
        now += LostEpochs.TIME;
        assertNull(asker.asks(id(first)));
        assertNotNull(wantsUnitsOf(3 - first));
    }

    @Test
    public void asksThoseWhoDoNotHaveItLaterAndLater() {
        var asked = 0;
        for (var i = 0; i < 1000; i++, now += LostEpochs.FIRST_DELAY) {
            var what = asker.asks(id(1));
            if (what != null) {
                asked++;
                asker.answered(id(1), what, i % 2 == 0 ? null : EpochAnswer.getDefaultInstance());
            }
        }
        assertTrue(asked > 10 && asked < 20, "asked: " + asked);
    }

    @Test
    public void rubbishIsNoAnswer() {
        for (var rubbish : List.of(OrderedEpoch.getDefaultInstance(),
                                   OrderedEpoch.newBuilder().addRounds(ByteString.EMPTY).build(),
                                   OrderedEpoch.newBuilder().addRounds(ByteString.copyFrom(new byte[31])).build(),
                                   OrderedEpoch.newBuilder().addRounds(ByteString.copyFrom(new byte[49 * 32])).build())) {
            say(1, rubbish);
            say(2, rubbish);
            assertNull(asker.asks(id(1)));
            assertNull(asker.asks(id(2)));
            now += LostEpochs.MOST_DELAY;
        }
        say(1, ordered(0));
        say(2, ordered(0));
        assertTrue(honest(1) || honest(2));
        assertEquals(List.of(units(0)), taken);
    }

    @Test
    public void goesOnFromOneEpochToTheNext() {
        newest = 5;
        own.addAll(List.of(1, 2, 4));
        for (var i = 0; i < 100 && lacking <= newest; i++) {
            honest(1 + i % 3);
        }
        assertEquals(List.of(units(0), units(3), units(5)), taken);
    }

    /** More than f lie, or there is a fault. It stays halted, and does not take what contradicts it */
    @Test
    public void asksNoMoreForAnEpochItCannotTake() {
        agrees = false;
        say(1, ordered(0));
        say(2, ordered(0));
        assertTrue(honest(1) || honest(2));
        for (var i = 1; i < 4; i++) {
            assertNull(asker.asks(id(i)));
        }
    }

    @Test
    public void asksAgainWhenTakingItFailed() {
        fails = true;
        say(1, ordered(0));
        say(2, ordered(0));
        assertThrows(IllegalStateException.class, () -> {
            honest(1);
            honest(2);
        });
        assertEquals(List.of(), taken);
        for (var i = 0; i < 10 && taken.isEmpty(); i++) {
            honest(1 + i % 3);
        }
        assertEquals(List.of(units(0)), taken);
    }

    @Test
    public void whatFPlusOneNoLongerHoldIsLost() {
        var asked = asker.asks(id(1));
        asker.answered(id(1), asked, EpochAnswer.newBuilder().setOldest(Integer.MAX_VALUE).build());
        assertEquals(List.of(), lost);
        asker.answered(id(1), asked, EpochAnswer.newBuilder().setOldest(Integer.MAX_VALUE).build());
        assertEquals(List.of(), lost, "one counts twice");
        asker.answered(id(2), asked, EpochAnswer.newBuilder().setOldest(7).build());
        assertEquals(List.of(6), lost);
        asker.answered(id(3), asked, EpochAnswer.newBuilder().setOldest(9).build());
        assertEquals(List.of(6, 8), lost);
        asker.answered(id(2), asked, EpochAnswer.newBuilder().setOldest(3).build());
        assertEquals(List.of(6, 8), lost);
    }

    /** What comes too late is of no use, and does no harm */
    @Test
    public void ignoresAnAnswerToWhatItDoesNotWantAnyMore() {
        var old = asker.asks(id(1));
        lacking = 1;
        newest = 1;
        assertEquals(1, asker.asks(id(2)).getEpoch());
        asker.answered(id(1), old, answer(ordered(0)));
        assertNotNull(asker.asks(id(1)));
        assertEquals(List.of(), taken);
    }
}
