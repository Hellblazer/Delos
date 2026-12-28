/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.ethereal.proto.OrderedEpoch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Hands on the ordered rounds of all epochs as one sequence: all of epoch e, up to the round at the last level, then
 * epoch e+1. Each epoch orders its own units on its own, and a member which lags may decide rounds of e+1 before the
 * last of e, so those are held until then. In the same sequence, between the two, it tells that epoch e+1 begins. Of
 * each epoch that is wholly ordered it gives a record, before the epoch counts as ordered.
 * <p>
 * An epoch is lost once its units and votes are not to be had any more. If that happens before its last round was handed
 * on it cannot be finished here, and nothing after it may be handed on, as that would leave a hole: this is halted. It
 * goes on once it is given the epoch by those who have ordered it, see {@link #give}.
 *
 * @author hal.hildebrand
 */
final class EpochOrder {

    private static final Logger log = LoggerFactory.getLogger(EpochOrder.class);

    private final IntConsumer                       begins;                      // told of each epoch before its rounds
    private final Consumer<List<Unit>>              deliver;
    private final Map<Integer, List<List<Unit>>>    held     = new HashMap<>(); // rounds of later epochs
    private final int                               lastLevel;
    private final String                            logLabel;
    // the rounds ordered here, of the epochs not wholly ordered
    private final Map<Integer, OrderedEpoch.Builder> ordered  = new HashMap<>();
    private final Queue<Runnable>                   ready    = new ArrayDeque<>();
    private final BiConsumer<Integer, OrderedEpoch> record;
    private final IntConsumer                       signal;                      // told of the epoch which halted this
    private       int                               closed   = -1; // the newest epoch closed here
    private       boolean                           draining = false;
    private       int                               epoch    = 0;                // whose rounds are handed on
    private       int                               lost     = -1; // this epoch and those before it are not to be had
    private       int                               opened   = -1; // the newest epoch open here
    private       int                               told     = -1; // the newest epoch said to begin

    EpochOrder(int lastLevel, String logLabel, Consumer<List<Unit>> deliver) {
        this(lastLevel, logLabel, deliver, _ -> {
        }, _ -> {
        }, (_, _) -> {
        });
    }

    /**
     * @param signal - told of the epoch at which this halts, each time it does
     * @param record - given all of an epoch once it is ordered here, before it counts as ordered. It is called under the
     *               lock of this. If it fails the epoch is not ordered
     */
    EpochOrder(int lastLevel, String logLabel, Consumer<List<Unit>> deliver, IntConsumer signal, IntConsumer begins,
               BiConsumer<Integer, OrderedEpoch> record) {
        this.begins = begins;
        this.signal = signal;
        this.lastLevel = lastLevel;
        this.logLabel = logLabel;
        this.deliver = deliver;
        this.record = record;
    }

    private static ByteString hashes(List<Unit> round) {
        return round.stream().map(u -> ByteString.copyFrom(u.hash().getBytes())).reduce(ByteString.EMPTY,
                                                                                         ByteString::concat);
    }

    /** Whether what was ordered here of an epoch is the beginning of what others say was */
    synchronized boolean agrees(int of, OrderedEpoch all) {
        final var here = ordered.get(of);
        return here == null || here.getRoundsCount() <= all.getRoundsCount() && here.getRoundsList()
                                                                                    .equals(all.getRoundsList()
                                                                                               .subList(0,
                                                                                                        here.getRoundsCount()));
    }

    /** The epoch is closed: its dag takes no further unit, so no further round of it will come */
    void closed(int last) {
        synchronized (this) {
            closed = Math.max(closed, last);
            held.remove(last);
            if (last != epoch) { // of this one some rounds may have been handed on
                ordered.remove(last);
            }
        }
        lost(last);
    }

    /** The epoch whose rounds are handed on: the first which is not wholly ordered here */
    synchronized int epoch() {
        return epoch;
    }

    /**
     * Take all rounds of the epoch from those who have ordered it. The rounds of it that were handed on already are
     * passed over. The epoch has to be open or to have been.
     *
     * @return false if the epoch is not the one whose rounds are handed on
     */
    boolean give(int given, List<List<Unit>> rounds) {
        synchronized (this) {
            if (given != epoch) {
                return false;
            }
            tell();
            final var before = ordered.remove(given);
            rounds.stream()
                  .skip(before == null ? 0 : before.getRoundsCount())
                  .forEach(round -> ready.add(() -> deliver.accept(round)));
            next();
            if (draining) {
                return true;
            }
            draining = true;
        }
        drain();
        return true;
    }

    /** Whether this hands on nothing more until it is given the epoch it is at */
    synchronized boolean isHalted() {
        return epoch <= lost;
    }

    /** The first epoch that others have to give to this, or -1 if it is not halted */
    synchronized int lacking() {
        return epoch <= lost ? epoch : -1;
    }

    /** The first epoch that is not lost, once all of those before it have been ordered here, else -1 */
    synchronized int reachable() {
        return epoch <= lost ? -1 : lost + 1;
    }

    /** The first epoch that is neither wholly ordered here nor known to be lost */
    synchronized int firstWanted() {
        return Math.max(epoch, lost + 1);
    }

    /** This epoch, and those before it, are not to be had any more, except from those who have ordered them */
    void lost(int newest) {
        final int at;
        synchronized (this) {
            final var before = lost;
            lost = Math.max(lost, newest);
            if (epoch <= before || epoch > lost) {
                return;
            }
            at = epoch;
        }
        log.error("Epoch: {} is lost before all of it was ordered here, no further preblock is produced until others give it on: {}",
                  at, logLabel);
        // outside the lock
        signal.accept(at);
    }

    /** The next ordered round of an epoch, its timing unit last. Those of one epoch are offered in order */
    void offer(List<Unit> round) {
        synchronized (this) {
            final var of = round.getLast().epoch();
            if (of < epoch || of <= closed || round.getLast().level() > lastLevel) {
                return;
            }
            var all = ordered.computeIfAbsent(of, _ -> OrderedEpoch.newBuilder());
            if (round.getLast().level() == lastLevel) {
                record.accept(of, all.clone().addRounds(hashes(round)).build());
            }
            all.addRounds(hashes(round));
            if (of > epoch) {
                held.computeIfAbsent(of, _ -> new ArrayList<>()).add(round);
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

    /** The epoch is open: it begins once all of the one before has been handed on */
    void opened(int epoch) {
        synchronized (this) {
            opened = Math.max(opened, epoch);
            tell();
            if (draining || ready.isEmpty()) {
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

    /** All of the epoch has been handed on: go on with what is held of the one after it */
    private void next() {
        ordered.remove(epoch);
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

    private void release(List<Unit> round) {
        ready.add(() -> deliver.accept(round));
        if (round.getLast().level() == lastLevel) {
            next();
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
