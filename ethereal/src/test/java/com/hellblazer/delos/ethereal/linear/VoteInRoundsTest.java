/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal.linear;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Dag;
import com.hellblazer.delos.ethereal.DagFactory;
import com.hellblazer.delos.ethereal.DagReader;
import com.hellblazer.delos.ethereal.LevelValues;
import com.hellblazer.delos.ethereal.Unit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests that the vote on a timing unit ends, and that it ends one way
 *
 * @author hal.hildebrand
 */
public class VoteInRoundsTest {

    /** The values of a run, in place of keys */
    private static LevelValues seeded(long seed) {
        return new LevelValues() {
            @Override
            public int proofLength() {
                throw new UnsupportedOperationException();
            }

            @Override
            public byte[] prove(int epoch, int level) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Digest value(Unit unit) {
                return DigestAlgorithm.DEFAULT.digest(seed + "/" + unit.creator() + "/" + unit.level());
            }
        };
    }

    private static UnanimousVoter voter(Dag dag, Unit candidate, LevelValues values) {
        return new UnanimousVoter(dag, candidate, new ConcurrentHashMap<>(), "test", values);
    }

    /** The levels above the candidate that a member needs to decide, or -1 */
    private static int levelsNeeded(Dag dag, Unit candidate, LevelValues values) {
        var decider = new UnanimousVoter.SuperMajorityDecider(voter(dag, candidate, values));
        for (int top = candidate.level(); top <= dag.maxLevel(); top++) {
            if (decider.decideUnitIsPopular(top).decision() != Vote.UNDECIDED) {
                return top - candidate.level();
            }
        }
        return -1;
    }

    /** All that any unit of the DAG decides: a member may have any part of it, and decide by any of them */
    private static Set<Vote> decisions(Dag dag, Unit candidate, LevelValues values) {
        var voter = voter(dag, candidate, values);
        var found = EnumSet.noneOf(Vote.class);
        for (int level = candidate.level() + 1; level <= dag.maxLevel(); level++) {
            if (!UnanimousVoter.decides(level - candidate.level())) {
                continue;
            }
            for (var unit : dag.unitsOnLevel(level)) {
                if (unit != null) {
                    found.add(voter.quorumOfParents(unit));
                }
            }
        }
        found.remove(Vote.UNDECIDED);
        return found;
    }

    /** A unit has all units of the level below as parents with the chance given, in 100, and else a quorum of them */
    private static Dag random(int members, int levels, int all, Random random) {
        return graph(members, levels, (_, pid) -> someParents(members, random.nextInt(100) < all ? members
                                                                                                 : quorum(members), pid,
                                                              Set.of(), Set.of(), random));
    }

    /**
     * The vote on the unit of member 0 on level 1 is still open on the last level with a fixed vote. On each second level
     * just the last member finds a quorum against the candidate. A quorum of the units above hears of that and follows,
     * and the others take the fixed vote.
     */
    private static Dag splitUntilTheCoin(int members, int levels, Random random) {
        int quorum = quorum(members);
        int last = members - 1;
        return graph(members, levels, (level, pid) -> {
            var round = level - 1;
            var against = pid >= members - quorum;
            Set<Integer> with = Set.of();
            Set<Integer> without = Set.of();
            if (round == 1) {
                with = against ? with : Set.of(0);
                without = against ? Set.of(0) : without;
            } else if (round == 2 || round == 4) {
                if (pid == last) {
                    return IntStream.range(members - quorum, members).boxed().collect(Collectors.toSet());
                }
                with = Set.of(0);
            } else if (round == 3 || round == 5) {
                with = against ? Set.of(last) : with;
                without = against ? without : Set.of(last);
            }
            return someParents(members, quorum, pid, with, without, random);
        });
    }

    private static int quorum(int members) {
        return members - (members - 1) / 3;
    }

    private static Set<Integer> someParents(int members, int count, int pid, Set<Integer> with, Set<Integer> without,
                                            Random random) {
        var parents = new HashSet<>(with);
        parents.add(pid);
        var others = new ArrayList<>(IntStream.range(0, members).boxed().toList());
        others.removeAll(parents);
        others.removeAll(without);
        Collections.shuffle(others, random);
        parents.addAll(others.subList(0, count - parents.size()));
        return parents;
    }

    /** Where the parents leave a member out, the parent is its unit of the level before */
    private static Dag graph(int members, int levels, BiFunction<Integer, Integer, Set<Integer>> parentsOf) {
        var dag = new StringBuilder(members + "\n");
        for (int pid = 0; pid < members; pid++) {
            dag.append(pid).append("-0-0\n");
        }
        for (int level = 1; level <= levels; level++) {
            for (int pid = 0; pid < members; pid++) {
                var parents = parentsOf.apply(level, pid);
                dag.append(pid).append("-").append(level).append("-0");
                for (int other = 0; other < members; other++) {
                    if (parents.contains(other)) {
                        dag.append(" ").append(other).append("-").append(level - 1).append("-0");
                    } else if (level > 1) {
                        dag.append(" ").append(other).append("-").append(level - 2).append("-0");
                    }
                }
                dag.append("\n");
            }
        }
        return DagReader.readDag(new ByteArrayInputStream(dag.toString().getBytes(StandardCharsets.UTF_8)),
                                 new DagFactory.TestDagFactory());
    }

    /** Graphs of 74 levels above the candidate, in each of which its vote stayed split with the same votes at every level */
    @ParameterizedTest
    @ValueSource(ints = { 3, 9, 20 })
    public void aVoteThatStaysSplitIsDecided(int level) throws Exception {
        Dag dag;
        try (var in = getClass().getResourceAsStream("/stall/" + level + ".txt")) {
            dag = DagReader.readDag(in, new DagFactory.TestDagFactory());
        }
        var candidate = dag.unitsOnLevel(level).get(3);
        for (long seed = 0; seed < 20; seed++) {
            var needed = levelsNeeded(dag, candidate, seeded(seed));
            assertTrue(needed > 0 && needed <= 20, "levels needed: " + needed);
            assertEquals(1, decisions(dag, candidate, seeded(seed)).size());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7, 13 })
    public void noTwoUnitsDecideDifferently(int members) {
        var random = new Random(members);
        for (int run = 0; run < 30; run++) {
            var dag = random(members, 34, 30 * (run % 4), random);
            for (int level = 1; level <= 3; level++) {
                for (var candidate : dag.unitsOnLevel(level)) {
                    var needed = levelsNeeded(dag, candidate, seeded(run));
                    assertTrue(needed > 0, "not decided: " + candidate);
                    assertEquals(1, decisions(dag, candidate, seeded(run)).size());
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7, 13 })
    public void noTwoUnitsDecideDifferentlyWithCoins(int members) {
        var found = EnumSet.noneOf(Vote.class);
        for (int run = 0; run < 100; run++) {
            var dag = splitUntilTheCoin(members, 40, new Random(run));
            var candidate = dag.unitsOnLevel(1).getFirst();
            var needed = levelsNeeded(dag, candidate, seeded(run));
            assertTrue(needed > 5, "decided with the fixed votes: " + needed);
            var decided = decisions(dag, candidate, seeded(run));
            assertEquals(1, decided.size());
            found.addAll(decided);
        }
        assertEquals(EnumSet.of(Vote.POPULAR, Vote.UNPOPULAR), found, "the coins all fell on one side");
    }

    /** If a level has none, it has no timing unit, and no later level has one either */
    @ParameterizedTest
    @ValueSource(ints = { 4, 7, 13 })
    public void everyLevelHasAPopularCandidate(int members) {
        var random = new Random(members);
        for (int run = 0; run < 40; run++) {
            everyLevelHasAPopularCandidate(random(members, 24, 0, random), run);
        }
    }

    /** Each unit leaves out two others, in turn such that no unit two levels above a candidate has a quorum for one vote */
    @Test
    public void everyLevelHasAPopularCandidateWhenNoVoteHasAQuorum() {
        everyLevelHasAPopularCandidate(graph(7, 24, (level, pid) -> {
            var parents = new HashSet<>(IntStream.range(0, 7).boxed().toList());
            parents.remove((pid + 1) % 7);
            parents.remove((pid + 2 + level % 2) % 7);
            return parents;
        }), 0);
    }

    private static void everyLevelHasAPopularCandidate(Dag dag, long seed) {
        for (int level = 0; level <= dag.maxLevel() - 5; level++) {
            assertTrue(dag.unitsOnLevel(level)
                          .stream()
                          .anyMatch(c -> decisions(dag, c, seeded(seed)).contains(Vote.POPULAR)),
                       "none on level: " + level + " run: " + seed);
        }
    }

    /** Liars can put any value in their units, or none: it changes how long a vote takes, never that it ends one way */
    @Test
    public void noValuesDoNotSplitADecision() {
        var random = new Random(1);
        var none = new LevelValues() {
            @Override
            public int proofLength() {
                throw new UnsupportedOperationException();
            }

            @Override
            public byte[] prove(int epoch, int level) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Digest value(Unit unit) {
                return null;
            }
        };
        for (int run = 0; run < 30; run++) {
            var dag = random(4, 34, 0, random);
            for (var candidate : dag.unitsOnLevel(1)) {
                assertTrue(decisions(dag, candidate, none).size() <= 1);
            }
        }
    }
}
