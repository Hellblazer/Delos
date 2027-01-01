/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.Gone;
import com.hellblazer.delos.cryptography.Digest;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Which members are gone from the group, as the members of a committee have told each other through consensus. More of them
 * than can be faulty have to say so of a member, so that a correct one does.
 * <p>
 * What is ordered in an epoch counts from the next one on. The values of the members show in an epoch what it draws, and
 * what this decides is which draw counts. If it still counted in that epoch, the last to say so could choose.
 *
 * @author hal.hildebrand
 */
final class GoneMembers {
    private final int                    faulty;
    private final Map<Digest, Said>      said = new HashMap<>(); // by who says so, the last
    private volatile Set<Digest>         gone = Set.of();
    private volatile boolean             news;

    /** @param faulty the most members of the committee that can be */
    GoneMembers(int faulty) {
        this.faulty = faulty;
    }

    /** Consensus has ordered the list of the member. It takes the place of the one before */
    void said(Digest by, Gone list) {
        var held = said.get(by);
        if (held != null && held.number >= list.getNumber()) {
            return;
        }
        said.put(by, new Said(list.getNumber(),
                              list.getGoneList().stream().map(Digest::from).collect(Collectors.toUnmodifiableSet())));
        news = !counted().equals(gone);
    }

    /** What the member has said last, null if nothing */
    Said lastOf(Digest member) {
        return said.get(member);
    }

    /** An epoch begins, and what was ordered before it counts */
    void newEpoch() {
        gone = counted();
        news = false;
    }

    /** Those which count as gone in this epoch */
    Set<Digest> gone() {
        return gone;
    }

    /** Whether others will count as gone with the next epoch */
    boolean hasNews() {
        return news;
    }

    private Set<Digest> counted() {
        var by = new HashMap<Digest, Integer>();
        said.values().forEach(s -> s.gone.forEach(id -> by.merge(id, 1, Integer::sum)));
        return by.entrySet()
                 .stream()
                 .filter(e -> e.getValue() > faulty)
                 .map(Map.Entry::getKey)
                 .collect(Collectors.toUnmodifiableSet());
    }

    record Said(long number, Set<Digest> gone) {
    }
}
