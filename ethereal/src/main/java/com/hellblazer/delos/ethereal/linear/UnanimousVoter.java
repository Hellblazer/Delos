/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal.linear;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.ethereal.Dag;
import com.hellblazer.delos.ethereal.LevelValues;
import com.hellblazer.delos.ethereal.Unit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * The vote on whether a candidate is popular, so that it can be the timing unit of its level. Every unit above the
 * candidate has a vote, which follows from the units below it. With d the number of levels it is above the candidate:
 * <pre>
 * d = 1          POPULAR if it is above the candidate, UNPOPULAR if not
 * d = 2, 4       the vote that a quorum of its parents has, else none
 * d = 3, 5       the vote that some parent has, else POPULAR
 * d = 6, 9, ..   the vote that a quorum of its parents has, else none
 * d = 7, 10, ..  the vote that some parent has, else none
 * d = 8, 11, ..  the vote that some parent has, else the coin
 * </pre>
 * A unit decides at d = 3, 5, 7, 10, 13, .. when a quorum of its parents has the same vote.
 * <p>
 * Two quorums have an honest member in common. So the units of a level where votes need a quorum never have both votes
 * among them, and once a unit decides, every unit of its level has that vote and so do all levels above. This holds
 * whatever the coin gives. The coin is what ends a vote that is split again and again: it is a bit of the least of the
 * parents' {@link LevelValues}, which no member can choose, and which nobody knows before the units that carry them.
 * <p>
 * Every level has a popular candidate, as the vote at d = 3 without one from the parents is POPULAR. Each unit is above
 * a quorum of the candidates, so on average less than a quorum of the units are not above a candidate, and there is one
 * for which that is so. No unit at d = 2 finds a quorum against that one, and then all units at d = 3 are for it.
 *
 * @author hal.hildebrand
 */
public record UnanimousVoter(Dag dag, Unit uc, Map<Digest, Vote> votingMemo, String logLabel, LevelValues values) {

    private static final Logger log                   = LoggerFactory.getLogger(UnanimousVoter.class);
    private static final int    FIRST_DECIDING_ROUND  = 3;
    private static final int    FIRST_VOTING_ROUND    = 1;
    /** The last round with a fixed vote for units whose parents have none. A coin is used from there on */
    private static final int    LAST_FIXED_ROUND      = 5;
    private static final int    MAX_VOTE_MEMO_SIZE    = 10_000;
    private static final int    ROUNDS_FOR_EACH_COIN  = 3;

    public record Decision(Vote decision, int decisionLevel) {
    }

    private record Votes(int popular, int unpopular) {
    }

    public static class SuperMajorityDecider {
        private final UnanimousVoter voter;
        private       Vote           decision = Vote.UNDECIDED;
        private       int            decisionLevel;

        public SuperMajorityDecider(UnanimousVoter v) {
            this.voter = v;
        }

        /**
         * Decides if uc is popular (i.e. it can be used as a timing unit). Returns vote and the level on which the
         * decision was made
         */
        public Decision decideUnitIsPopular(int dagMaxLevel) {
            if (decision != Vote.UNDECIDED) {
                return new Decision(decision, decisionLevel);
            }
            for (int level = voter.uc.level() + FIRST_DECIDING_ROUND; level <= dagMaxLevel; level++) {
                if (!decides(level - voter.uc.level())) {
                    continue;
                }
                var found = new AtomicReference<>(Vote.UNDECIDED);
                voter.dag.iterateUnitsOnLevel(level, unit -> {
                    found.set(voter.quorumOfParents(unit));
                    return found.get() == Vote.UNDECIDED;
                });
                if (found.get() != Vote.UNDECIDED) {
                    decision = found.get();
                    decisionLevel = level;
                    voter.votingMemo.clear();
                    log.trace("Decided: {} for: {} at: {} on: {}", decision, voter.uc, level, voter.logLabel);
                    return new Decision(decision, level);
                }
            }
            return new Decision(Vote.UNDECIDED, -1);
        }
    }

    /** Whether units this many levels above the candidate can decide */
    static boolean decides(int round) {
        return round == FIRST_DECIDING_ROUND || round == LAST_FIXED_ROUND
        || round > LAST_FIXED_ROUND && round % ROUNDS_FOR_EACH_COIN == 1;
    }

    /**
     * Computes and caches the vote of unit u. It depends on the units below u alone, so threads that compute it at the
     * same time come to the same vote. It is not computed inside the map, as it may need the votes of units below that
     * are not cached yet, and a map cannot be changed while it computes an entry.
     *
     * @param u the unit to vote on
     * @return the vote result (POPULAR, UNPOPULAR, or UNDECIDED)
     */
    public Vote voteUsing(Unit u) {
        var round = u.level() - uc.level();
        if (round < FIRST_VOTING_ROUND) {
            return Vote.UNDECIDED;
        }

        // Bound cache size to prevent memory exhaustion in long-running instances
        if (votingMemo.size() >= MAX_VOTE_MEMO_SIZE) {
            log.debug("Vote memo cache at limit ({}), clearing old entries on: {}", MAX_VOTE_MEMO_SIZE, logLabel);
            votingMemo.clear();
        }

        var cached = votingMemo.get(u.hash());
        if (cached != null) {
            return cached;
        }
        var vote = computeVote(u, round);
        votingMemo.put(u.hash(), vote);
        log.trace("Vote: {} candidate: {} unit: {} on: {}", vote, uc, u, logLabel);
        return vote;
    }

    private Vote computeVote(Unit u, int round) {
        if (round == FIRST_VOTING_ROUND) {
            return u.above(uc) ? Vote.POPULAR : Vote.UNPOPULAR;
        }
        if (needsQuorum(round)) {
            return quorumOfParents(u);
        }
        var votes = votesOfParents(u);
        if (votes.popular > 0) {
            return Vote.POPULAR;
        }
        if (votes.unpopular > 0) {
            return Vote.UNPOPULAR;
        }
        if (round <= LAST_FIXED_ROUND) {
            return Vote.POPULAR;
        }
        return round % ROUNDS_FOR_EACH_COIN == 1 ? Vote.UNDECIDED : coin(u);
    }

    /** Whether a unit in the round has a vote only if a quorum of its parents has it */
    private static boolean needsQuorum(int round) {
        return round < LAST_FIXED_ROUND ? round % 2 == 0 : round % ROUNDS_FOR_EACH_COIN == 0;
    }

    /** The vote that a quorum of the parents of u has. In a round that decides, it is the decision */
    Vote quorumOfParents(Unit u) {
        var votes = votesOfParents(u);
        if (dag.isQuorum((short) votes.popular)) {
            return Vote.POPULAR;
        }
        return dag.isQuorum((short) votes.unpopular) ? Vote.UNPOPULAR : Vote.UNDECIDED;
    }

    private Votes votesOfParents(Unit u) {
        var popular = new boolean[dag.nProc()];
        var unpopular = new boolean[dag.nProc()];
        forEachParent(u, parent -> {
            switch (voteUsing(parent)) {
            case POPULAR -> popular[parent.creator()] = true;
            case UNPOPULAR -> unpopular[parent.creator()] = true;
            default -> {
            }
            }
        });
        return new Votes(count(popular), count(unpopular));
    }

    private static int count(boolean[] members) {
        var count = 0;
        for (var member : members) {
            count += member ? 1 : 0;
        }
        return count;
    }

    /** A bit of the least value among the parents. One that carries no value it can prove is passed over */
    private Vote coin(Unit u) {
        var least = new AtomicReference<Digest>();
        forEachParent(u, parent -> {
            var value = values.value(parent);
            if (value == null) {
                log.debug("No value proven by: {} on: {}", parent, logLabel);
            } else if (least.get() == null || value.compareTo(least.get()) < 0) {
                least.set(value);
            }
        });
        if (least.get() == null) {
            return Vote.UNPOPULAR;
        }
        // Not of the first byte, which the least of many values has low
        var bytes = least.get().getBytes();
        return (bytes[bytes.length - 1] & 1) == 0 ? Vote.UNPOPULAR : Vote.POPULAR;
    }

    /** The units one level below u that u is above, the first of each member on that level */
    private void forEachParent(Unit u, Consumer<Unit> action) {
        for (short pid = 0; pid < dag.nProc(); pid++) {
            for (var top : u.floor(pid)) {
                var first = top;
                for (var below = top; below != null && below.level() >= u.level() - 1; below = below.predecessor()) {
                    first = below;
                }
                if (first.level() == u.level() - 1) {
                    action.accept(first);
                }
            }
        }
    }
}
