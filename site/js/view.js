// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// A membership view with stopped members: who accuses them, and whether the observers can install the next view. The
// rules are those of View and Context. check/ViewVectors.java and check/view.mjs compare the two.
import {bftSubset, ringsOf} from './selection.js';

/** View.viewMajority: the votes, and then the confirmations, that a new view needs */
export const quorum = (rings, t) => Math.min(rings - t, Math.max(Math.floor(rings * 3 / 4), Math.floor((rings + t) / 2) + 1));

/** The monitor of a member on a ring: the nearest live member before it. A stopped member in between monitors nobody */
export function monitor(ring, member, live) {
    const at = ring.findIndex(e => e.member === member);
    for (let i = 1; i < ring.length; i++) {
        const before = ring[(at - i + ring.length) % ring.length].member;
        if (live(before)) return before;
    }
    return null;
}

/** The rings and the observers of a view */
export function viewOf(context, members, ringCount, key) {
    const rings = ringsOf(context, members, ringCount);
    return {rings, observers: bftSubset(context, rings, key).map(s => s.chosen).filter(Boolean)};
}

