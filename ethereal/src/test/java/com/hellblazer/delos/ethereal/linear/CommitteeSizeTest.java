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
import com.hellblazer.delos.ethereal.Creator;
import com.hellblazer.delos.ethereal.Crown;
import com.hellblazer.delos.ethereal.Dag;
import com.hellblazer.delos.ethereal.EpochProofBuilder.epochProofImpl;
import com.hellblazer.delos.ethereal.EpochProofBuilder.sharesDB;
import com.hellblazer.delos.ethereal.PreUnit.preUnit;
import com.hellblazer.delos.ethereal.Unit;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Members that have the units of a DAG in different orders choose the same timing units, and they do choose, in a
 * committee of any size and with either bias. The units have as few parents as the Creator accepts.
 *
 * @author hal.hildebrand
 */
public class CommitteeSizeTest {
    private static final int LEVELS = 24;
    private static final int DAGS   = 100;

    /** With all processes, and with all but the f that say nothing */
    @ParameterizedTest
    @CsvSource({ "3, 4", "3, 5", "3, 7", "3, 8", "3, 10", "3, 13", "2, 3", "2, 5", "2, 7", "2, 9" })
    public void membersAgreeAndDecide(int bias, int nProc) {
        var config = Config.newBuilder().setnProc((short) nProc).setBias(bias).build();
        for (var talking : List.of(nProc, nProc - config.toleranceLevel())) {
            for (var split : List.of(false, true)) {
                var rounds = 0;
                for (long seed = 0; seed < DAGS; seed++) {
                    var units = units(config, talking, seed, parents(config, talking, split, seed));
                    var one = timingUnits(config, late(units, nProc, true, new Random(seed)));
                    var other = timingUnits(config, late(units, nProc, false, new Random(seed + 1)));
                    assertEquals(one, other, "talking: " + talking + " split: " + split + " seed: " + seed);
                    rounds += one.size();
                }
                // With as few parents as this, a quorum of the parents has the same vote less often with a bias of 2, and
                // the vote goes on to the levels with a coin
                assertTrue(rounds >= DAGS * LEVELS / (bias == 2 ? 5 : 2),
                           "talking: " + talking + " split: " + split + " rounds: " + rounds);
            }
        }
    }

    /**
     * The halves of the committee hear only themselves for a few heights, which gives units f+2 parents or a few more. If
     * that is enough for the next level, the two members choose different first timing units. It is not a quorum, so
     * these units stay on the level of their parents. An Adder refuses them, see QuorumTest.
     */
    @ParameterizedTest
    @ValueSource(ints = { 8, 10 })
    public void unitsWithoutAQuorumOfParentsDoNotSplitTheMembers(int nProc) {
        var config = Config.newBuilder().setnProc((short) nProc).build();
        var half = nProc / 2;
        var low = range(0, half);
        var high = range(half, nProc);
        var highAndOne = range(half - 1, nProc);
        var butFirst = range(1, nProc);
        var units = units(config, nProc, 0, (level, pid) -> switch (level) {
            case 1 -> pid == 0 ? low : butFirst;
            case 2 -> pid < half ? low : butFirst;
            case 3 -> pid < half ? low : high;
            case 4 -> pid < half ? low : highAndOne;
            default -> range(0, nProc);
        });
        var first = units.getFirst();
        var firstIsLate = new ArrayList<>(units.stream().filter(u -> !u.above(first)).toList());
        units.stream().filter(u -> u.above(first)).forEach(firstIsLate::add);

        assertEquals(timingUnits(config, units), timingUnits(config, firstIsLate));
    }

    /** The units of one half arrive up to eight levels late, each after its parents */
    private static List<Unit> late(List<Unit> units, int nProc, boolean low, Random random) {
        var delay = random.nextInt(9);
        var due = new HashMap<Digest, Double>();
        for (var unit : units) {
            var at = unit.height() + random.nextDouble() + ((unit.creator() < nProc / 2) == low ? delay : 0);
            for (var parent : unit.parents()) {
                if (parent != null) {
                    at = Math.max(at, due.get(parent.hash()) + 1e-6);
                }
            }
            due.put(unit.hash(), at);
        }
        return units.stream().sorted(Comparator.comparing(unit -> due.get(unit.hash()))).toList();
    }

    /** The number of parents of the unit a member makes for level 1, when the others of level 0 arrive one at a time */
    private static int fewestParents(Config config) {
        var created = new ArrayList<Unit>();
        var shares = new sharesDB(config, new ConcurrentHashMap<>());
        var creator = new Creator(config, null, new LinkedList<>(), created::add,
                                  epoch -> new epochProofImpl(config, epoch, shares), null);
        creator.start();
        for (short pid = 1; pid < config.nProc() && created.size() == 1; pid++) {
            creator.consume(unit(pid, new Unit[config.nProc()], 0, 0, config.bias()));
        }
        return (int) Arrays.stream(created.getLast().parents()).filter(Objects::nonNull).count();
    }

    /** The fewest parents, the predecessor one of them. While the committee is split, those of the own half first */
    private static BiFunction<Integer, Integer, Set<Integer>> parents(Config config, int talking, boolean split,
                                                                      long seed) {
        var random = new Random(seed);
        var from = 1 + random.nextInt(4);
        var to = from + 4 + random.nextInt(6);
        var half = config.nProc() / 2;
        var fewest = fewestParents(config);
        return (level, pid) -> {
            var others = new ArrayList<>(range(0, talking));
            others.remove(pid);
            Collections.shuffle(others, random);
            if (split && level >= from && level < to) {
                others.sort(Comparator.comparing(p -> p < half != pid < half));
            }
            var parents = new HashSet<>(others.subList(0, fewest - 1));
            parents.add(pid);
            return parents;
        };
    }

    private static Set<Integer> range(int from, int to) {
        return IntStream.range(from, to).boxed().collect(Collectors.toSet());
    }

    /** The timing units a member chooses, asked for after each unit it gets and then until there are no more */
    private static List<String> timingUnits(Config config, List<Unit> units) {
        var dag = new Dag.DagImpl(config, 0);
        var extender = new Extender(dag, config);
        var chosen = new ArrayList<TimingRound>();
        for (var unit : units) {
            dag.insert(unit);
            next(extender, chosen);
        }
        while (next(extender, chosen)) {
        }
        return chosen.stream().map(round -> round.currentTU().shortString()).toList();
    }

    private static boolean next(Extender extender, List<TimingRound> chosen) {
        var last = chosen.isEmpty() ? null : chosen.getLast();
        var next = extender.nextRound(last);
        return next != last && chosen.add(next);
    }

    private static Unit unit(short pid, Unit[] parents, int level, long seed, double bias) {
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
                           ByteString.copyFromUtf8(name), null, new byte[0]).from(parents, bias);
    }

    /**
     * The first processes talk. Each makes one unit for each level, with the given parents on the level below. Where
     * these leave a process out, the parent is the newest unit of that process that they have seen, as the Creator does
     * it. The hashes come from the seed and not from a signature, so every DAG is the same on every run.
     */
    private static List<Unit> units(Config config, int talking, long seed,
                                    BiFunction<Integer, Integer, Set<Integer>> parentsOf) {
        var nProc = config.nProc();
        var units = new ArrayList<Unit>();
        var below = new Unit[nProc];
        for (short pid = 0; pid < talking; pid++) {
            below[pid] = unit(pid, new Unit[nProc], 0, seed, config.bias());
            units.add(below[pid]);
        }
        for (int level = 1; level < LEVELS; level++) {
            var next = new Unit[nProc];
            for (short pid = 0; pid < talking; pid++) {
                var chosen = parentsOf.apply(level, (int) pid);
                var parents = new Unit[nProc];
                for (var p : chosen) {
                    parents[p] = below[p];
                }
                for (int p = 0; p < nProc; p++) {
                    for (var heard : chosen) {
                        var seen = below[heard].parents()[p];
                        if (!chosen.contains(p) && seen != null && (parents[p] == null
                        || seen.height() > parents[p].height())) {
                            parents[p] = seen;
                        }
                    }
                }
                next[pid] = unit(pid, parents, level, seed, config.bias());
                units.add(next[pid]);
            }
            below = next;
        }
        return units;
    }
}
