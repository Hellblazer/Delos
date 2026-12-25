/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Hands on the ordered rounds of all epochs as one sequence: all of epoch e, up to the round at the last level, then
 * epoch e+1. Each epoch orders its own units on its own, and a member which lags may decide rounds of e+1 before the
 * last of e, so those are held until then. In the same sequence, between the two, it tells that epoch e+1 begins.
 * <p>
 * An epoch closed before its last round was handed on can never be finished here. Nothing after it may then be handed
 * on, as that would leave a hole, so this member hands on nothing more.
 *
 * @author hal.hildebrand
 */
final class EpochOrder {

    private static final Logger log = LoggerFactory.getLogger(EpochOrder.class);

    private final Consumer<List<Unit>>           deliver;
    private final IntConsumer                    begins;                      // told of each epoch before its rounds
    private final Map<Integer, List<List<Unit>>> held     = new HashMap<>(); // rounds of later epochs
    private final int                            lastLevel;
    private final String                         logLabel;
    private final Queue<Runnable>                ready    = new ArrayDeque<>();
    private final IntConsumer                    signal;                      // told of the epoch which halted this
    private       boolean                        draining = false;
    private       int                            epoch    = 0;                // whose rounds are handed on
    private       boolean                        halted   = false;
    private       int                            opened   = -1; // the newest epoch open here
    private       int                            told     = -1; // the newest epoch said to begin

    EpochOrder(int lastLevel, String logLabel, Consumer<List<Unit>> deliver) {
        this(lastLevel, logLabel, deliver, epoch -> {
        }, epoch -> {
        });
    }

    EpochOrder(int lastLevel, String logLabel, Consumer<List<Unit>> deliver, IntConsumer signal, IntConsumer begins) {
        this.begins = begins;
        this.signal = signal;
        this.lastLevel = lastLevel;
        this.logLabel = logLabel;
        this.deliver = deliver;
    }

    /** The epoch whose rounds are handed on: the first which is not wholly ordered here */
    synchronized int epoch() {
        return epoch;
    }

    /** Whether this hands on nothing more */
    synchronized boolean isHalted() {
        return halted;
    }

    /** The epoch is closed: its dag takes no further unit, so no further round of it will come */
    void closed(int closed) {
        if (!halt(closed)) {
            return;
        }
        log.error("Epoch: {} closed before all of it was ordered here, no further preblock is produced on: {}", closed,
                  logLabel);
        // outside the lock
        signal.accept(closed);
    }

    /** Whether the closing of this epoch is what halts this */
    private synchronized boolean halt(int closed) {
        if (halted || epoch > closed) {
            return false;
        }
        halted = true;
        held.clear();
        return true;
    }

    /** The epoch is open: it begins once all of the one before has been handed on */
    void opened(int epoch) {
        synchronized (this) {
            if (halted) {
                return;
            }
            opened = Math.max(opened, epoch);
            tell();
            if (draining || ready.isEmpty()) {
                return;
            }
            draining = true;
        }
        drain();
    }

    /** The next ordered round of an epoch, its timing unit last. Those of one epoch are offered in order */
    void offer(List<Unit> round) {
        synchronized (this) {
            var of = round.getLast().epoch();
            if (halted || of < epoch || round.getLast().level() > lastLevel) {
                return;
            }
            if (of > epoch) {
                held.computeIfAbsent(of, k -> new ArrayList<>()).add(round);
                return;
            }
            opened = Math.max(opened, of); // a round of an epoch says it is open
            tell();
            release(round);
            if (draining) {
                return;
            }
            draining = true;
        }
        drain();
    }

    // one thread at a time hands on, outside the lock
    private void drain() {
        var emptied = false;
        try {
            while (!emptied) {
                final Runnable next;
                synchronized (this) {
                    next = ready.poll();
                    if (next == null) {
                        draining = false;
                        emptied = true;
                    }
                }
                if (next != null) {
                    next.run();
                }
            }
        } finally {
            if (!emptied) {
                synchronized (this) {
                    draining = false;
                }
            }
        }
    }

    private void release(List<Unit> round) {
        ready.add(() -> deliver.accept(round));
        if (round.getLast().level() == lastLevel) {
            epoch++;
            var next = held.remove(epoch);
            if (next != null) {
                opened = Math.max(opened, epoch);
            }
            tell();
            if (next != null) {
                next.forEach(this::release);
            }
        }
    }

    /** Say that the epoch whose rounds are handed on begins, if it is open and this has not been said */
    private void tell() {
        if (told < epoch && epoch <= opened) {
            final var next = epoch;
            told = next;
            ready.add(() -> begins.accept(next));
        }
    }
}
