/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.membership;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Labelled timers: scheduling a label again replaces the timer it names
 *
 * @author hal.hildebrand
 */
public class RoundSchedulerTest {

    @Test
    public void onlyTheLatestTimerOfALabelFires() {
        var scheduler = new RoundScheduler("test", 1);
        var fired = new ArrayList<Integer>();

        scheduler.schedule("label", () -> fired.add(1), 2);
        scheduler.schedule("label", () -> fired.add(2), 2);
        scheduler.schedule("label", () -> fired.add(3), 2);
        for (var i = 0; i < 4; i++) {
            scheduler.tick();
        }

        assertEquals(List.of(3), fired);
    }

    /** Another thread cancels timers while they come due */
    @Test
    public void cancellingWhileTickingLosesNoOtherTimer() throws Exception {
        var scheduler = new RoundScheduler("test", 1);
        var done = new AtomicBoolean();
        var cancelling = new Thread(() -> {
            while (!done.get()) {
                scheduler.schedule("cancelled", () -> {
                }, 1);
                scheduler.cancel("cancelled");
            }
        });
        cancelling.start();
        try {
            for (int i = 0; i < 300_000; i++) {
                var due = scheduler.get() + 2;
                var fired = new AtomicInteger();
                scheduler.schedule(() -> fired.set(scheduler.get()), 2);
                scheduler.tick();
                scheduler.tick();
                assertEquals(due, fired.get());
            }
        } finally {
            done.set(true);
            cancelling.join();
        }
    }

    @Test
    public void rescheduledTimerCanBeCancelledByLabel() {
        var scheduler = new RoundScheduler("test", 1);
        var fired = new ArrayList<Integer>();

        scheduler.schedule("label", () -> fired.add(1), 2);
        scheduler.schedule("label", () -> fired.add(2), 2);
        scheduler.cancel("label");
        for (var i = 0; i < 4; i++) {
            scheduler.tick();
        }

        assertEquals(List.of(), fired);
    }

    /**
     * A replaced timer is cancelled, so fire() returns at once. The timer that reaches the removal after losing its
     * label is one a tick was already firing when the replacement was scheduled; a timer of no delay, which is never
     * registered, stands in for it here
     */
    @Test
    public void firingAReplacedTimerLeavesTheCurrentOneRegistered() {
        var scheduler = new RoundScheduler("test", 1);
        var fired = new ArrayList<Integer>();

        scheduler.schedule("label", () -> fired.add(1), 2);
        scheduler.schedule("label", () -> fired.add(0), 0).fire();
        scheduler.cancel("label");
        for (var i = 0; i < 4; i++) {
            scheduler.tick();
        }

        assertEquals(List.of(0), fired);
    }
}
