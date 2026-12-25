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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The linear extension orders a unit in exactly one timing round. A unit that is ordered twice puts its data, and so
 * CHOAM's transactions, into two blocks.
 *
 * @author hal.hildebrand
 */
public class UnitOrderedOnceTest {
    private static final short N_PROC      = 4;
    private static final int   LEVELS      = 24;
    private static final int   DAGS        = 100;
    private static final int   SPLIT_DAGS  = 120;

    /**
     * Four processes, 24 levels. Each unit has its predecessor and two of the other three units of the level below as
     * parents, as when one unit arrives late.
     */
    private static List<Unit> units(long seed) {
        var random = new Random(seed);
        return units(N_PROC, LEVELS, seed, (_, pid) -> {
            var late = (pid + 1 + random.nextInt(N_PROC - 1)) % N_PROC;
            return IntStream.range(0, N_PROC).filter(p -> p != late).boxed().collect(Collectors.toSet());
        });
    }

    /**
     * For four to nine levels a process hears all of its own half and only as many of the other as a quorum needs. In the
     * other levels a unit has from a quorum to all units of the level below as parents.
     */
    private static List<Unit> splitUnits(short nProc, long seed) {
        var random = new Random(seed);
        var quorum = Config.quorum(nProc, 3);
        var from = 1 + random.nextInt(5);
        var to = from + 4 + random.nextInt(6);
        return units(nProc, LEVELS, seed, (level, pid) -> {
            var split = level >= from && level < to;
            var others = IntStream.range(0, nProc).filter(p -> p != pid).boxed().collect(Collectors.toList());
            Collections.shuffle(others, random);
            if (split) {
                others.sort(Comparator.comparing(p -> p < nProc / 2 != pid < nProc / 2)); // its own half first
            }
            var parents = new HashSet<>(others.subList(0, split ? quorum - 1 : quorum - 1 + random.nextInt(
            nProc - quorum + 1)));
            parents.add(pid);
            return parents;
        });
    }

    /**
     * A unit of every process on every level. The parents on the level below are chosen by the function of the level and
     * the process. Where it leaves one out, the parent is the newest unit of that process that the other parents have
     * seen, which is what the Creator does. The unit hashes come from the seed and not from a signature, so every DAG is
     * the same on every run.
     */
    private static List<Unit> units(short nProc, int levels, long seed,
                                    BiFunction<Integer, Integer, Set<Integer>> parentsOf) {
        var units = new ArrayList<Unit>();
        var below = new Unit[nProc];
        for (short pid = 0; pid < nProc; pid++) {
            below[pid] = unit(pid, new Unit[nProc], 0, seed);
            units.add(below[pid]);
        }
        for (int level = 1; level < levels; level++) {
            var next = new Unit[nProc];
            for (short pid = 0; pid < nProc; pid++) {
                var chosen = parentsOf.apply(level, (int) pid);
                var parents = new Unit[nProc];
                for (var p : chosen) {
                    parents[p] = below[p];
                }
                for (int p = 0; p < nProc; p++) {
                    for (var heard : chosen) {
                        var seen = below[heard].parents()[p];
                        if (!chosen.contains(p) && seen != null && (parents[p] == null
                        || seen.level() > parents[p].level())) {
                            parents[p] = seen;
                        }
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
        var nProc = parents.length;
        var heights = new int[nProc];
        var hashes = new Digest[nProc];
        for (int i = 0; i < nProc; i++) {
            heights[i] = parents[i] == null ? -1 : parents[i].height();
            hashes[i] = parents[i] == null ? null : parents[i].hash();
        }
        var crown = new Crown(heights, Digest.combine(DigestAlgorithm.DEFAULT, hashes));
        var name = seed + ":" + pid + ":" + level;
        return new preUnit(pid, 0, heights[pid] + 1, DigestAlgorithm.DEFAULT.digest(name), crown,
                           ByteString.copyFromUtf8(name), null, new byte[0]).from(parents, 3);
    }

    /** The rounds a member has when it has all the units. An insert orders one round at most, so the rest are asked for */
    private static List<List<Unit>> order(List<Unit> units) {
        var config = Config.newBuilder().setnProc((short) units.getFirst().parents().length).build();
        var dag = new Dag.DagImpl(config, 0);
        var extender = new Extender(dag, config);
        var rounds = new ArrayList<List<Unit>>();
        var last = new TimingRound[1];
        dag.afterInsert(_ -> last[0] = extender.chooseNextTimingUnits(last[0], rounds::add));
        units.forEach(dag::insert);
        for (var decided = -1; decided < rounds.size();) {
            decided = rounds.size();
            last[0] = extender.chooseNextTimingUnits(last[0], rounds::add);
        }
        return rounds;
    }

    private static List<Digest> hashes(List<List<Unit>> rounds) {
        return rounds.stream().flatMap(List::stream).map(Unit::hash).toList();
    }

    private static List<String> orderedAgain(long seed, List<List<Unit>> rounds) {
        var repeated = new ArrayList<String>();
        var seen = new HashMap<Digest, Integer>();
        for (int round = 0; round < rounds.size(); round++) {
            for (var unit : rounds.get(round)) {
                var first = seen.putIfAbsent(unit.hash(), round);
                if (first != null) {
                    repeated.add("seed: " + seed + " unit: " + unit.shortString() + " rounds: " + first + ", " + round);
                }
            }
        }
        return repeated;
    }

    @Test
    public void aRoundAskedAgainHasTheSameUnits() {
        var units = units(0);
        var expected = order(units);
        var config = Config.newBuilder().setnProc(N_PROC).build();
        var dag = new Dag.DagImpl(config, 0);
        units.forEach(dag::insert);

        // a consumer that fails the first time on every round. The caller keeps its last round, and asks again
        var extender = new Extender(dag, config);
        var rounds = new ArrayList<List<Unit>>();
        TimingRound last = null;
        for (int round = 0; round < expected.size(); round++) {
            var before = last;
            assertThrows(IllegalStateException.class, () -> extender.chooseNextTimingUnits(before, _ -> {
                throw new IllegalStateException("consumer");
            }));
            last = extender.chooseNextTimingUnits(before, rounds::add);
        }

        assertEquals(hashes(expected), hashes(rounds));
    }

    /**
     * The first unit of the permutation of a level can be late, and still be the one that is chosen in the end. A member
     * that decides before the DAG is three levels above does not know of it, and chooses another.
     */
    @Test
    public void aTimingUnitIsNotChosenWhileAnotherCanStillBe() {
        // [level - 1][pid]: the parents on the level below. Level 0 has the units in the order of their process, so the
        // first candidate is unit 0. Only one unit of level 1 is above it, and unit 1 of level 2 is not.
        var parents = List.of(List.of(Set.of(0, 1, 2), Set.of(1, 2, 3), Set.of(1, 2, 3), Set.of(1, 2, 3)),
                              List.of(Set.of(0, 1, 2), Set.of(1, 2, 3), Set.of(0, 1, 2), Set.of(0, 1, 3)),
                              List.of(Set.of(0, 2, 3), Set.of(1, 2, 3), Set.of(0, 2, 3), Set.of(0, 2, 3)),
                              List.of(Set.of(0, 2, 3), Set.of(1, 2, 3), Set.of(0, 2, 3), Set.of(0, 2, 3)));
        // The levels above that have all parents, so that the vote ends
        for (int run = 0; run < 50; run++) { // with other values each time
            sameOrderWhenLate(units(N_PROC, 16, 0,
                                    (level, pid) -> level > parents.size() ? Set.of(0, 1, 2, 3)
                                                                           : parents.get(level - 1).get(pid)));
        }
    }

    private static void sameOrderWhenLate(List<Unit> units) {
        var candidate = units.getFirst();
        // the units that have not heard of the candidate come first
        var late = new ArrayList<>(units.stream().filter(u -> !u.above(candidate)).toList());
        assertEquals(2, late.getLast().level(), "nothing above level 2 comes before the candidate");
        units.stream().filter(u -> u.above(candidate)).forEach(late::add);

        var rounds = hashes(order(units));
        assertTrue(rounds.contains(candidate.hash()), "the candidate is not ordered");
        assertEquals(rounds, hashes(order(late)));
    }

    @Test
    public void aUnitIsOrderedInOneRoundOnly() {
        var repeated = new ArrayList<String>();
        var decided = 0;
        for (long seed = 0; seed < DAGS; seed++) {
            var rounds = order(units(seed));
            decided += rounds.size();
            repeated.addAll(orderedAgain(seed, rounds));
        }
        assertTrue(decided > DAGS * LEVELS / 2, "only " + decided + " rounds decided");
        assertEquals(List.of(), repeated, repeated.size() + " units ordered again in a later round");
    }

    @ParameterizedTest(name = "{0} processes")
    @ValueSource(shorts = { 8, 10 })
    public void aUnitIsOrderedInOneRoundOnlyAfterASplit(short nProc) {
        var repeated = new ArrayList<String>();
        var decided = 0;
        for (long seed = 0; seed < SPLIT_DAGS; seed++) {
            var rounds = order(splitUnits(nProc, seed));
            decided += rounds.size();
            repeated.addAll(orderedAgain(seed, rounds));
        }
        assertTrue(decided > SPLIT_DAGS * LEVELS / 4, "only " + decided + " rounds decided");
        assertEquals(List.of(), repeated, repeated.size() + " units ordered again in a later round");
    }

    @Test
    public void everyUnitBelowATimingUnitIsOrdered() {
        for (long seed = 0; seed < DAGS; seed++) {
            assertEverythingBelowIsOrdered(seed, units(seed));
        }
        for (long seed = 0; seed < SPLIT_DAGS; seed++) {
            assertEverythingBelowIsOrdered(seed, splitUnits((short) 8, seed));
        }
    }

    private static void assertEverythingBelowIsOrdered(long seed, List<Unit> units) {
        var rounds = order(units);
        var ordered = new HashSet<>(hashes(rounds));
        var timingUnits = rounds.stream().map(List::getLast).toList();
        for (var unit : units) {
            assertEquals(timingUnits.stream().anyMatch(tu -> tu.above(unit)), ordered.contains(unit.hash()),
                         "seed: " + seed + " unit: " + unit.shortString());
        }
    }

    @Test
    public void theOrderDoesNotDependOnArrivalOrder() {
        var decided = 0;
        for (long seed = 0; seed < DAGS; seed++) {
            var units = units(seed);
            var expected = order(units);
            decided += expected.size();
            assertEquals(hashes(expected), hashes(order(arrival(units, new Random(seed)))), "seed: " + seed);
        }
        assertTrue(decided > DAGS * LEVELS / 2, "only " + decided + " rounds decided");
    }

    /** The units in an order in which they can arrive: each after its parents, and some levels late */
    static List<Unit> arrival(List<Unit> units, Random random) {
        var due = new HashMap<Digest, Double>();
        units.forEach(u -> due.put(u.hash(), u.level() + random.nextDouble() + (random.nextInt(4) == 0
                                                                                ? random.nextInt(5) : 0)));
        var waiting = new ArrayList<>(units);
        waiting.sort(Comparator.comparing(u -> due.get(u.hash())));
        var arrived = new LinkedHashMap<Digest, Unit>();
        while (!waiting.isEmpty()) {
            var next = waiting.stream()
                              .filter(u -> Stream.of(u.parents())
                                                 .allMatch(p -> p == null || arrived.containsKey(p.hash())))
                              .findFirst()
                              .orElseThrow();
            waiting.remove(next);
            arrived.put(next.hash(), next);
        }
        return new ArrayList<>(arrived.values());
    }
}
