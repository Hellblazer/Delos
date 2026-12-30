/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.membership.Member;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * @author hal.hildebrand
 */
public class SubmissionTargetsTest {

    private final AtomicLong        now     = new AtomicLong(1_000);
    private final List<Member>      members = IntStream.range(0, 4).mapToObj(_ -> mock(Member.class)).toList();
    private final SubmissionTargets targets = new SubmissionTargets(members, now::get);

    @Test
    public void anAvoidedMemberGetsItsTurnsBackAfterTheBound() {
        var avoided = members.getFirst();
        targets.avoid(avoided);

        assertEquals(0, turns(avoided, 100));
        now.addAndGet(SubmissionTargets.AVOIDANCE.toNanos() - 1);
        assertEquals(0, turns(avoided, 100), "still within the bound");

        now.addAndGet(1);
        var back = turns(avoided, 100);
        assertTrue(back >= 20, "every fourth turn is its own again: " + back);
    }

    @Test
    public void aMemberThatDoesNotAnswerGetsNoTurnsUntilItHas() {
        var silent = members.getFirst();
        var first = targets.ask(silent);
        var second = targets.ask(silent);
        now.addAndGet(SubmissionTargets.SILENCE.toNanos() - 1);
        assertTrue(turns(silent, 100) > 0, "it may still answer in time");

        now.addAndGet(1);
        assertEquals(0, turns(silent, 100));
        first.close();
        assertEquals(0, turns(silent, 100), "the other call has no answer");
        second.close();
        assertTrue(turns(silent, 100) >= 20);
    }

    @Test
    public void theOnlyMemberNotAvoidedGetsEveryTurn() {
        members.subList(1, 4).forEach(targets::avoid);
        assertEquals(100, turns(members.getFirst(), 100));
    }

    @Test
    public void someoneIsChosenWhenAllAreAvoided() {
        members.forEach(targets::avoid);
        var chosen = IntStream.range(0, 100).mapToObj(_ -> targets.next()).collect(Collectors.toSet());
        assertTrue(members.containsAll(chosen));
    }

    private long turns(Member member, int of) {
        return IntStream.range(0, of).mapToObj(_ -> targets.next()).filter(member::equals).count();
    }
}
