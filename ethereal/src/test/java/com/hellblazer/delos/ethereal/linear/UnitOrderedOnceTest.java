/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal.linear;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.ethereal.Crown;
import com.hellblazer.delos.ethereal.Dag;
import com.hellblazer.delos.ethereal.PreUnit.preUnit;
import com.hellblazer.delos.ethereal.Unit;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The linear extension orders a unit in exactly one timing round. A unit that is ordered twice puts its data, and so
 * CHOAM's transactions, into two blocks.
 *
 * @author hal.hildebrand
 */
public class UnitOrderedOnceTest {
    private static final short N_PROC = 4;
    private static final int   LEVELS = 24;
    private static final int   DAGS   = 100;

    /**
     * Four processes, 24 levels. Each unit has its predecessor and two of the other three units of the level below as
     * parents, as when one unit arrives late. The missing parent is the newest unit of that process that the other
     * parents have seen, which is what the Creator does. The unit hashes come from the seed and not from a signature, so
     * every DAG is the same on every run.
     */
    private static List<Unit> units(long seed) {
        var random = new Random(seed);
        var units = new ArrayList<Unit>();
        var below = new Unit[N_PROC];
        for (short pid = 0; pid < N_PROC; pid++) {
            below[pid] = unit(pid, new Unit[N_PROC], 0, seed);
            units.add(below[pid]);
        }
        for (int level = 1; level < LEVELS; level++) {
            var next = new Unit[N_PROC];
            for (short pid = 0; pid < N_PROC; pid++) {
                var late = (pid + 1 + random.nextInt(N_PROC - 1)) % N_PROC;
                var parents = below.clone();
                parents[late] = null;
                for (var parent : parents.clone()) {
                    var seen = parent == null ? null : parent.parents()[late];
                    if (seen != null && (parents[late] == null || seen.level() > parents[late].level())) {
                        parents[late] = seen;
                    }
                }
                next[pid] = unit(pid, parents, level, seed);
                assertEquals(level, next[pid].level());
                units.add(next[pid]);
            }
            below = next;
        }
        return units;
    }

    private static Unit unit(short pid, Unit[] parents, int level, long seed) {
        var heights = new int[N_PROC];
        var hashes = new Digest[N_PROC];
        for (int i = 0; i < N_PROC; i++) {
            heights[i] = parents[i] == null ? -1 : parents[i].height();
            hashes[i] = parents[i] == null ? null : parents[i].hash();
        }
        var crown = new Crown(heights, Digest.combine(DigestAlgorithm.DEFAULT, hashes));
        var name = seed + ":" + pid + ":" + level;
        return new preUnit(pid, 0, heights[pid] + 1, DigestAlgorithm.DEFAULT.digest(name), crown,
                           ByteString.copyFromUtf8(name), null, new byte[0]).from(parents, 3);
    }

    private static List<List<Unit>> order(List<Unit> units) {
        var config = Config.newBuilder().setnProc(N_PROC).build();
        var dag = new Dag.DagImpl(config, 0);
        var extender = new Extender(dag, config);
        var rounds = new ArrayList<List<Unit>>();
        var last = new TimingRound[1];
        dag.afterInsert(_ -> last[0] = extender.chooseNextTimingUnits(last[0], rounds::add));
        units.forEach(dag::insert);
        return rounds;
    }

    private static List<Digest> hashes(List<List<Unit>> rounds) {
        return rounds.stream().flatMap(List::stream).map(Unit::hash).toList();
    }

    @Test
    public void aUnitIsOrderedInOneRoundOnly() {
        var repeated = new ArrayList<String>();
        var decided = 0;
        for (long seed = 0; seed < DAGS; seed++) {
            var rounds = order(units(seed));
            decided += rounds.size();
            var seen = new HashSet<Digest>();
            for (int round = 0; round < rounds.size(); round++) {
                for (var unit : rounds.get(round)) {
                    if (!seen.add(unit.hash())) {
                        repeated.add("seed: " + seed + " round: " + round + " unit: " + unit.shortString());
                    }
                }
            }
        }
        assertTrue(decided > DAGS * LEVELS / 2, "only " + decided + " rounds decided");
        assertEquals(List.of(), repeated, repeated.size() + " units ordered again in a later round");
    }

    @Test
    public void everyUnitBelowATimingUnitIsOrdered() {
        for (long seed = 0; seed < DAGS; seed++) {
            var units = units(seed);
            var rounds = order(units);
            var ordered = new HashSet<>(hashes(rounds));
            var timingUnits = rounds.stream().map(List::getLast).toList();
            for (var unit : units) {
                assertEquals(timingUnits.stream().anyMatch(tu -> tu.above(unit)), ordered.contains(unit.hash()),
                             "seed: " + seed + " unit: " + unit.shortString());
            }
        }
    }

    @Test
    public void theOrderDoesNotDependOnArrivalOrder() {
        for (long seed = 0; seed < DAGS; seed++) {
            var units = units(seed);
            var expected = hashes(order(units));
            assertFalse(expected.isEmpty());
            var shuffled = new ArrayList<Unit>();
            for (int level = 0; level < LEVELS; level++) {
                var arrival = new ArrayList<>(units.subList(level * N_PROC, (level + 1) * N_PROC));
                Collections.shuffle(arrival, new Random(seed + level));
                shuffled.addAll(arrival);
            }
            assertEquals(expected, hashes(order(shuffled)), "seed: " + seed);
        }
    }
}
