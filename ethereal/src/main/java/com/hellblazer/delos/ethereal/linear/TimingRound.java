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
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Unit;

/**
 * @param currentTU the timing unit of this round
 * @param level     the level of the timing unit
 * @param ordered   the units ordered in this epoch, each with the level of the round that ordered it. The rounds of an
 *                  epoch share it
 * @author hal.hildebrand
 *
 */
public record TimingRound(Unit currentTU, int level, Map<Digest, Integer> ordered) {

    private static final Logger log = LoggerFactory.getLogger(TimingRound.class);

    @Override
    public String toString() {
        return String.format("TimingRound [current: %s, level: %s]", currentTU.shortString(), level);
    }

    /**
     * returns all units ordered in this timing round: the timing unit, and every unit below it that no earlier round
     * ordered. Asked again, the round has the same answer.
     * <p>
     * Members that choose the same timing units order the same units in each round. What a round orders depends only on
     * its timing unit and those before it: the units below a timing unit are fixed by the hashes in it, and arrive
     * before it.
     *
     * @param digestAlgorithm
     **/
    public List<Unit> orderedUnits(DigestAlgorithm digestAlgorithm, String logLabel) {
        var layers = getAntichainLayers(logLabel);
        var sortedUnits = mergeLayers(layers, digestAlgorithm);
        sortedUnits.forEach(u -> ordered.putIfAbsent(u.hash(), level));
        return sortedUnits;
    }

    /**
     * A round orders everything below its timing unit, so nothing below a unit of an earlier round is left to order.
     * <p>
     * The timing units before this one do not answer this, however many are looked at. A timing unit need not be above
     * the ones before it, and how far back the last one that is not can be depends on how many parents a unit has.
     */
    private boolean checkIfAlreadyOrdered(Unit u) {
        var round = ordered.get(u.hash());
        return round != null && round < level;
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
