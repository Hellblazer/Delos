/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.proto.EpochAnswer;
import com.hellblazer.delos.ethereal.proto.EpochAsked;
import com.hellblazer.delos.ethereal.proto.OrderedEpoch;
import com.hellblazer.delos.ethereal.proto.PreUnit_s;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * Gets the epochs which a member that is halted has lost, one after the other, from those who have ordered them. Every
 * partner is asked what was ordered in the first of them. What f+1 say alike is true, as one of them is honest. One of
 * those is then asked for the units, and each unit is checked by its hash. If that one fails, or takes too long, another
 * is asked. Those who failed least are asked first, and of those the one who was fastest when it was last asked. What a
 * partner did for one epoch is remembered for the next.
 * <p>
 * A partner is identified by its certificate, so none counts twice.
 *
 * @author hal.hildebrand
 */
final class LostEpochs {
    static final         long   FIRST_DELAY = TimeUnit.MILLISECONDS.toNanos(50);
    static final         long   MOST_DELAY  = TimeUnit.SECONDS.toNanos(5);
    /** The time one partner has for the units of an epoch, twice as long each time that all have failed */
    static final         long   TIME        = TimeUnit.SECONDS.toNanos(20);
    static final         long   MOST_TIME   = TimeUnit.MINUTES.toNanos(20);
    private static final Logger log         = LoggerFactory.getLogger(LostEpochs.class);

    private final DigestAlgorithm           algorithm;
    private final Map<Digest, OrderedEpoch> answers  = new HashMap<>(); // of the epoch wanted
    private final int                       enough;   // of which one is honest
    private final Map<Digest, Integer>      failures = new HashMap<>();
    private final Taker                     give;
    private final IntSupplier               lacking;
    private final String                    logLabel;
    private final IntConsumer               lost;
    private final int                       maxUnitSize;
    private final int                       mostUnits;
    private final LongSupplier              nanoTime;
    private final Map<Digest, Integer>      oldest   = new HashMap<>(); // the oldest epoch each says it holds
    private final IntPredicate              own;
    private final Map<Digest, Pause>        pauses   = new HashMap<>();
    private final Map<Digest, Long>         took     = new HashMap<>(); // the time for the last epoch each gave
    private final Set<Digest>               tried    = new HashSet<>(); // for the units, since the time was set
    private final List<PreUnit_s>           units    = new ArrayList<>(); // checked, from the first
    private       OrderedEpoch              believed;
    private       boolean                   giving;
    private       List<Digest>              hashes;   // of the units believed
    private       int                       refused  = -1; // the epoch this member cannot take
    private       Digest                    server;   // who is asked for the units
    private       long                      since;
    private       long                      time;
    private       int                       wanted   = -1;

    /**
     * @param enough    - the number of members of which one is honest
     * @param mostUnits - the most units that are ordered in an epoch
     * @param lacking   - the first epoch that has to be got from others, or -1
     * @param own       - take the epoch from what this member itself has written down, false if it is not there
     * @param give      - take the epoch as others have given it, false if it contradicts what was ordered here
     * @param lost      - told that an epoch, and those before it, are not to be had except in this way
     */
    LostEpochs(int enough, int mostUnits, int maxUnitSize, DigestAlgorithm algorithm, IntSupplier lacking,
               IntPredicate own, Taker give, IntConsumer lost, LongSupplier nanoTime, String logLabel) {
        this.enough = enough;
        this.mostUnits = mostUnits;
        this.maxUnitSize = maxUnitSize;
        this.algorithm = algorithm;
        this.lacking = lacking;
        this.own = own;
        this.give = give;
        this.lost = lost;
        this.nanoTime = nanoTime;
        this.logLabel = logLabel;
    }

    /** What the partner answered, null if it did not */
    void answered(Digest partner, EpochAsked asked, EpochAnswer answer) {
        final int gone;
        var complete = false;
        synchronized (this) {
            gone = answer == null ? -1 : holds(partner, answer.getOldest());
            if (asked.getEpoch() == wanted && !giving) {
                if (!asked.getUnits()) {
                    ordered(partner, answer);
                } else if (partner.equals(server)) {
                    units(partner, answer);
                }
                complete = believed != null && units.size() == hashes.size();
                giving = complete;
            }
        }
        if (gone >= 0) {
            lost.accept(gone);
        }
        if (complete) {
            try {
                final var taken = give.take(asked.getEpoch(), believed, List.copyOf(units));
                synchronized (this) {
                    if (taken) {
                        took.put(server, nanoTime.getAsLong() - since);
                    } else {
                        refused = asked.getEpoch();
                    }
                }
            } finally { // if it failed, it asks again
                synchronized (this) {
                    giving = false;
                    want(-1);
                }
            }
        }
    }

    /** What to ask the partner now, null if nothing */
    EpochAsked asks(Digest partner) {
        while (true) {
            final int next;
            synchronized (this) {
                next = lacking.getAsInt();
                if (giving || next < 0 || next == refused) {
                    return null;
                }
                if (next == wanted) {
                    return ask(partner);
                }
                want(next);
                giving = true;
            }
            var taken = false;
            try {
                taken = own.test(next);
            } finally {
                synchronized (this) {
                    giving = false;
                    if (taken) {
                        want(-1);
                    }
                }
            }
        }
    }

    private EpochAsked ask(Digest partner) {
        final var now = nanoTime.getAsLong();
        if (believed != null) {
            if (server != null && now - since > time) {
                log.info("Epoch: {} not given in time by: {} on: {}", wanted, server, logLabel);
                failed(server);
            }
            if (server == null) {
                choose(now);
            }
        }
        final var pause = pauses.get(partner);
        if (pause != null && now - pause.until() < 0) {
            return null;
        }
        if (partner.equals(server)) {
            return EpochAsked.newBuilder().setEpoch(wanted).setUnits(true).setFrom(units.size()).build();
        }
        return answers.containsKey(partner) ? null : EpochAsked.newBuilder().setEpoch(wanted).build();
    }

    /** Of those who said what is believed, the one to ask for the units */
    private void choose(long now) {
        final var candidates = answers.entrySet()
                                      .stream()
                                      .filter(e -> e.getValue().equals(believed))
                                      .map(Map.Entry::getKey)
                                      .toList();
        if (tried.containsAll(candidates)) {
            tried.clear();
            time = Math.min(2 * time, MOST_TIME);
        }
        server = candidates.stream()
                           .filter(c -> !tried.contains(c))
                           .min(Comparator.<Digest>comparingInt(c -> failures.getOrDefault(c, 0))
                                          .thenComparingLong(c -> took.getOrDefault(c, 0L)))
                           .orElseThrow();
        since = now;
    }

    /** Another is asked for the rest of the units. Those which were checked are right, whoever gave them */
    private void failed(Digest partner) {
        failures.merge(partner, 1, Integer::sum);
        tried.add(partner);
        server = null;
        pause(partner);
    }

    /** @return the newest epoch that is gone at one honest member at least, if that is news. Else -1 */
    private int holds(Digest partner, int from) {
        if (from <= oldest.getOrDefault(partner, 0)) {
            return -1;
        }
        oldest.put(partner, from);
        return oldest.size() < enough ? -1 : oldest.values()
                                                   .stream()
                                                   .sorted(Comparator.reverseOrder())
                                                   .skip(enough - 1)
                                                   .findFirst()
                                                   .orElseThrow() - 1;
    }

    private void ordered(Digest partner, EpochAnswer answer) {
        if (answer == null || !answer.hasOrdered()) {
            pause(partner);
            return;
        }
        if (!OrderedEpochs.isWellFormed(answer.getOrdered(), algorithm, mostUnits)) {
            log.warn("Not what can be ordered in epoch: {} from: {} on: {}", wanted, partner, logLabel);
            failures.merge(partner, 1, Integer::sum);
            pause(partner);
            return;
        }
        final var said = answers.merge(partner, answer.getOrdered(), (_, now) -> now);
        if (believed == null && answers.values().stream().filter(said::equals).count() >= enough) {
            believed = said;
            hashes = OrderedEpochs.hashes(said, algorithm);
        } else if (believed != null && !believed.equals(said)) {
            log.warn("Epoch: {} is not what: {} says on: {}", wanted, partner, logLabel);
        }
    }

    /** Ask this partner later, each time later than before */
    private void pause(Digest partner) {
        final var before = pauses.get(partner);
        final var delay = before == null ? FIRST_DELAY : Math.min(2 * before.delay(), MOST_DELAY);
        pauses.put(partner, new Pause(nanoTime.getAsLong() + delay, delay));
    }

    private void units(Digest partner, EpochAnswer answer) {
        if (answer != null && answer.getLater()) {
            pauses.put(partner, new Pause(nanoTime.getAsLong() + FIRST_DELAY, FIRST_DELAY));
            return;
        }
        if (answer == null || answer.getUnitsCount() == 0 || answer.getUnitsCount() > hashes.size() - units.size()) {
            failed(partner);
            return;
        }
        for (var unit : answer.getUnitsList()) {
            if (!isRight(unit)) {
                log.warn("Wrong unit: {} of epoch: {} from: {} on: {}", units.size(), wanted, partner, logLabel);
                failed(partner);
                return;
            }
            units.add(PreUnit.bare(unit, hashes.get(units.size())));
        }
    }

    private boolean isRight(PreUnit_s unit) {
        try {
            // The signature is not in the hash, so it could be of any size
            return unit.getSerializedSize() <= maxUnitSize && PreUnit.decode(unit.getId()).epoch() == wanted
            && PreUnit.hashOf(unit, algorithm).equals(hashes.get(units.size()));
        } catch (RuntimeException e) {
            log.debug("Malformed unit of epoch: {} on: {}", wanted, logLabel, e);
            return false;
        }
    }

    private void want(int epoch) {
        wanted = epoch;
        answers.clear();
        pauses.clear();
        tried.clear();
        units.clear();
        believed = null;
        hashes = null;
        server = null;
        time = TIME;
    }

    @FunctionalInterface
    interface Taker {
        boolean take(int epoch, OrderedEpoch ordered, List<PreUnit_s> units);
    }

    private record Pause(long until, long delay) {
    }
}
