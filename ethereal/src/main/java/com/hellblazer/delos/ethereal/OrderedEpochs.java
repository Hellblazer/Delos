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
import com.hellblazer.delos.ethereal.proto.LogEntry;
import com.hellblazer.delos.ethereal.proto.OrderedEpoch;
import com.hellblazer.delos.ethereal.proto.PreUnit_s;

import java.util.*;

/**
 * Reads the epochs that were wholly ordered from the {@link ConsensusLog} of this member, for itself and for others.
 *
 * @author hal.hildebrand
 */
final class OrderedEpochs {
    // the epochs whose units were looked for last. Of each it is some kilobytes, and to look costs reading all its units
    private static final int REMEMBERED = 256;

    private final DigestAlgorithm      algorithm;
    private final ConsensusLog         journal;
    private final Map<Integer, Placed> last = new LinkedHashMap<>(REMEMBERED, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, Placed> eldest) {
            return size() > REMEMBERED;
        }
    };

    OrderedEpochs(ConsensusLog journal, DigestAlgorithm algorithm) {
        this.journal = journal;
        this.algorithm = algorithm;
    }

    /** The hashes of the units in the order they have, without the rounds */
    static List<Digest> hashes(OrderedEpoch epoch, DigestAlgorithm algorithm) {
        final var hashes = new ArrayList<Digest>();
        final var length = algorithm.digestLength();
        for (var round : epoch.getRoundsList()) {
            for (int i = 0; i < round.size(); i += length) {
                hashes.add(new Digest(algorithm, round.substring(i, i + length).toByteArray()));
            }
        }
        return hashes;
    }

    /** Whether this can be what was ordered in an epoch, in which there are at most so many units */
    static boolean isWellFormed(OrderedEpoch epoch, DigestAlgorithm algorithm, int most) {
        final var length = algorithm.digestLength();
        long units = 0;
        for (var round : epoch.getRoundsList()) {
            if (round.isEmpty() || round.size() % length != 0) {
                return false;
            }
            units += round.size() / length;
        }
        return units > 0 && units <= most;
    }

    /** Put the units of the epoch, in their order, into its rounds */
    static List<List<Unit>> rounds(OrderedEpoch epoch, List<PreUnit_s> units, DigestAlgorithm algorithm, int nProc) {
        final var hashes = hashes(epoch, algorithm);
        final var rounds = new ArrayList<List<Unit>>();
        var next = 0;
        for (var round : epoch.getRoundsList()) {
            final var of = new ArrayList<Unit>();
            for (int i = round.size() / algorithm.digestLength(); i > 0; i--, next++) {
                of.add(PreUnit.given(units.get(next), hashes.get(next), nProc));
            }
            rounds.add(of);
        }
        return rounds;
    }

    /** What was ordered in the epoch, if all of it was and this member has it in its log */
    Optional<OrderedEpoch> order(int epoch) {
        return placed(epoch).map(Placed::order);
    }

    /**
     * The units of the epoch from the first on, counted over all its rounds in their order, as many as there is room for.
     * None if the epoch is not in the log, or has no more
     */
    List<PreUnit_s> units(int epoch, int first, Room room) {
        final var placed = placed(epoch);
        if (placed.isEmpty() || first < 0) {
            return List.of();
        }
        final var units = new ArrayList<PreUnit_s>();
        final var at = placed.get().units();
        for (int i = first; i < at.length; i++) {
            final var unit = unitOf(journal.read(at[i]));
            if (!room.forUnit(unit)) {
                break;
            }
            units.add(unit);
        }
        return units;
    }

    /** All units of the epoch in their order */
    List<PreUnit_s> units(int epoch) {
        return placed(epoch).map(p -> Arrays.stream(p.units()).mapToObj(at -> unitOf(journal.read(at))).toList())
                            .orElseGet(List::of);
    }

    private static PreUnit_s unitOf(LogEntry entry) {
        return entry.hasTaken() ? entry.getTaken() : entry.getUnit();
    }

    private synchronized Optional<Placed> placed(int epoch) {
        final var known = last.get(epoch);
        if (known != null) {
            return Optional.of(known);
        }
        final var kept = journal.kept(epoch);
        OrderedEpoch order = null;
        // the entry which says what was ordered is among the last
        for (int i = kept.length - 1; i >= 0 && order == null; i--) {
            final var entry = journal.read(kept[i]);
            order = entry.hasOrdered() ? entry.getOrdered() : entry.hasGiven() ? entry.getGiven() : null;
        }
        if (order == null) {
            return Optional.empty();
        }
        final var places = new HashMap<Digest, Long>();
        for (var at : kept) {
            final var entry = journal.read(at);
            if (entry.hasUnit() || entry.hasTaken()) {
                places.put(PreUnit.hashOf(unitOf(entry), algorithm), at);
            }
        }
        final var units = hashes(order, algorithm).stream().map(places::get).toList();
        if (units.contains(null)) {
            throw new IllegalStateException("The consensus log lacks units that were ordered in epoch: " + epoch);
        }
        final var placed = new Placed(order, units.stream().mapToLong(Long::longValue).toArray());
        last.put(epoch, placed);
        return Optional.of(placed);
    }

    /** What was ordered, and where in the log each of the units is */
    private record Placed(OrderedEpoch order, long[] units) {
    }
}
