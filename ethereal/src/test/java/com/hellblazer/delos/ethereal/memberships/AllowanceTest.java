/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal.memberships;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class AllowanceTest {
    private long            now   = Long.MAX_VALUE - TimeUnit.SECONDS.toNanos(5); // which overflows
    private final Allowance given = new Allowance(() -> now);

    @Test
    public void oneRequestOfEachAtATime() {
        var one = DigestAlgorithm.DEFAULT.digest("one");
        var other = DigestAlgorithm.DEFAULT.digest("other");
        assertTrue(given.begin(one));
        assertFalse(given.begin(one));
        assertTrue(given.begin(other));
        given.end(one, 100);
        assertTrue(given.begin(one));
        assertFalse(given.begin(other));
    }

    @Test
    public void noMoreThanTheRate() {
        var one = DigestAlgorithm.DEFAULT.digest("one");
        long bytes = 0;
        for (var i = 0; i < 10_000; i++, now += TimeUnit.MILLISECONDS.toNanos(1)) {
            if (given.begin(one)) {
                given.end(one, 3_000_000);
                bytes += 3_000_000;
            }
        }
        assertTrue(bytes <= 10L * Allowance.RATE + 6_000_000, "given: " + bytes);
        assertTrue(bytes >= 9L * Allowance.RATE, "given: " + bytes);
    }

    @Test
    public void anAnswerThatTakesLongCountsForMore() {
        var one = DigestAlgorithm.DEFAULT.digest("one");
        long busy = 0;
        for (var i = 0; i < 10_000; i++, now += TimeUnit.MILLISECONDS.toNanos(1)) {
            if (given.begin(one)) {
                now += TimeUnit.MILLISECONDS.toNanos(3);
                i += 3;
                given.end(one, 10);
                busy += 3;
            }
        }
        assertTrue(busy > 2_400 && busy < 2_600, "busy for ms: " + busy);
    }

    @Test
    public void smallAnswersFollowOneAnother() {
        var one = DigestAlgorithm.DEFAULT.digest("one");
        for (var i = 0; i < 100; i++) {
            assertTrue(given.begin(one));
            given.end(one, 100);
        }
    }
}
