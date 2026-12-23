/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal.linear;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Unit;

/**
 * @param currentTU the timing unit of this round
 * @param level     the level of the timing unit
 * @param lastTUs   the timing units of the preceding rounds, newest first, at most
 *                  {@link UnanimousVoter#ZERO_VOTE_ROUND} of them
 * @author hal.hildebrand
 *
 */
public record TimingRound(Unit currentTU, int level, List<Unit> lastTUs) {

    private static final Logger log = LoggerFactory.getLogger(TimingRound.class);

    @Override
    public String toString() {
        return String.format("TimingRound [current: %s, level: %s, lastTUs: %s]", currentTU.shortString(), level,
                             lastTUs.stream().map(Unit::shortString).toList());
    }

    /**
     * returns all units ordered in this timing round.
     * 
     * @param digestAlgorithm
     **/
    public List<Unit> orderedUnits(DigestAlgorithm digestAlgorithm, String logLabel) {
        var layers = getAntichainLayers(logLabel);
        var sortedUnits = mergeLayers(layers, digestAlgorithm);
        return sortedUnits;
    }

    /**
     * A unit was ordered in an earlier round if it is below the timing unit of that round. It is enough to look at the
     * last k timing units, where k is UnanimousVoter.ZERO_VOTE_ROUND, the first round whose common vote is UNPOPULAR.
     * <p>
     * Write TU(L) for the timing unit of level L; round m has level m. Every unit v at level L+k or above is above
     * TU(L). Suppose a v at level L+3 is not. Then nothing below v is above TU(L), so the quorum of units at L+2 below
     * v all vote UNPOPULAR. Every other unit at L+3 has a quorum below it too, which shares a correct process with that
     * one, so it votes UNPOPULAR or is undecided, and undecided counts as the common vote of round 3, UNPOPULAR. All
     * votes from L+4 on are then UNPOPULAR. A popular decision at L+2 needs a quorum at L+1 above TU(L), which shares a
     * correct process with the quorum below any unit at L+2, so v would be above TU(L). None is made at L+3, whose
     * common vote is UNPOPULAR. TU(L) could not have been decided popular. A unit above level L+3 is above some unit of
     * level L+3.
     * <p>
     * So in round m, for every j <= m-4, TU(j) is below TU(m-1), and so is all that TU(j) ordered. That leaves TU(m-1),
     * TU(m-2) and TU(m-3) to look at. The newest alone is not enough: it need not be above the two before it.
     */
    private boolean checkIfAlreadyOrdered(Unit u) {
        for (var tu : lastTUs) {
            if (u.level() <= tu.level() && tu.above(u)) {
                return true;
            }
        }
        return false;
    }

    /**
     * getAntichainLayers for a given timing unit tu, returns all the units in its
     * timing round divided into layers. 0-th layer is formed by minimal units in
     * this timing round. 1-st layer is formed by minimal units when the 0th layer
     * is removed. etc.
     *
     * @param logLabel
     */
    private List<List<Unit>> getAntichainLayers(String logLabel) {
        var unitToLayer = new HashMap<Digest, Integer>();
        var seenUnits = new HashMap<Digest, Boolean>();
        var result = new ArrayList<List<Unit>>();
        traverse(currentTU, unitToLayer, seenUnits, result, logLabel);
        return result;
    }

    private void traverse(Unit u, HashMap<Digest, Integer> unitToLayer, HashMap<Digest, Boolean> seenUnits,
                          ArrayList<List<Unit>> result, String logLabel) {
        seenUnits.put(u.hash(), true);
        log.trace("Traversing: {} parents: {} on: {}", u.shortString(), u.parents(), logLabel);
        var minLayerBelow = -1;
        for (var uParent : u.parents()) {
            if ((uParent == null) || checkIfAlreadyOrdered(uParent)) {
                if (uParent != null) {
                    log.trace("Traversing: {}, already ordered parent: {} on: {}", u.shortString(),
                              uParent.shortString(), logLabel);
                }
                continue;
            }
            if (!seenUnits.getOrDefault(uParent.hash(), false)) {
                traverse(uParent, unitToLayer, seenUnits, result, logLabel);
            }
            if (unitToLayer.get(uParent.hash()) > minLayerBelow) {
                minLayerBelow = unitToLayer.get(uParent.hash());
            }
        }
        var uLayer = minLayerBelow + 1;
        unitToLayer.put(u.hash(), uLayer);
        if (result.size() <= uLayer) {
            var l = new ArrayList<Unit>();
            l.add(u);
            result.add(l);
            log.trace("Traversed and added: {}, added layer: {} on: {}", u.shortString(), uLayer, logLabel);
        } else {
            result.get(uLayer).add(u);
            log.trace("Traversed added: {} to layer: {} on: {}", u.shortString(), uLayer, logLabel);
        }
    }

    private List<Unit> mergeLayers(List<List<Unit>> layers, DigestAlgorithm digestAlgorithm) {
        Digest totalXOR = digestAlgorithm.getOrigin();
        for (int i = 0; i < layers.size(); i++) {
            for (var u : layers.get(i)) {
                totalXOR = totalXOR.xor(u.hash());
            }
        }
        // tiebreaker is a map from units to its tiebreaker value
        var tiebreaker = new HashMap<Digest, Digest>();
        for (int l = 0; l < layers.size(); l++) {
            for (var u : layers.get(l)) {
                tiebreaker.put(u.hash(), totalXOR.xor(u.hash()));
            }
        }

        List<Unit> sortedUnits = new ArrayList<Unit>();

        for (int l = 0; l < layers.size(); l++) {
            layers.get(l).sort((a, b) -> tiebreaker.get(a.hash()).compareTo(tiebreaker.get(b.hash())));
            sortedUnits.addAll(layers.get(l));
        }
        return sortedUnits;
    }

}
