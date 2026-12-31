// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The replicas of one key event log: what a write stores, what a read returns, and what reconciliation repairs. The
// rules are those of KerlDHT and KeyLogs. check/LogVectors.java and check/replicas.mjs compare the read with the Java.
import {bftSubset, digestOf, ringsOf} from './selection.js';
import {CONTEXT} from './members.js';

export const RINGS = 4, TOLERATED = 1; // of a group of 4 to 19 members
/** Context.quorum: a majority of the rings, or all members of a smaller group */
export const quorum = members => Math.min(RINGS - TOLERATED, members);
/** The events of the example, in order: the inception, interactions and rotations */
export const KINDS = ['inception', 'interaction', 'rotation', 'interaction', 'interaction', 'rotation', 'interaction', 'rotation'];

export const newStore = members => {
    const s = {members, stopped: new Set(), has: new Map(), written: 1, last: null, view: 1};
    replicas(s).forEach(m => s.has.set(m, 1));
    return s;
};
/** The members that hold the log in the present view */
export const replicas = s => bftSubset(CONTEXT, ringsOf(CONTEXT, s.members, RINGS), digestOf('identifier')).map(p => p.chosen).filter(Boolean);
const count = (s, m) => s.has.get(m) ?? 0;
const live = (s, m) => !s.stopped.has(m);

/** Append the next event, or the last one again if no quorum stored it. A replica needs the event before it */
export function write(s) {
    if (s.last?.stored !== false) s.written++;
    const n = s.written, all = replicas(s);
    for (const m of all) if (live(s, m) && count(s, m) === n - 1) s.has.set(m, n);
    const took = all.filter(m => live(s, m) && count(s, m) >= n).length;
    s.last = {event: n - 1, took, stored: took >= quorum(s.members.length)};
}

/**
 * KerlDHT.getKeyState: the state that a quorum of the answers agrees on, else the one that KeyLogs finds.
 * answers: how many events each replica has that answers. Returns the number of events in the log, or null.
 */
export function read(answers, needed, tolerated, kinds = KINDS) {
    const same = answers.find(a => answers.filter(b => b === a).length >= needed);
    return same !== undefined ? same : longest(answers, needed, tolerated, kinds);
}
/** KeyLogs: the longest log that counts. Here every log is a beginning of one and the same */
export function longest(answers, needed, tolerated, kinds = KINDS) {
    const counts = n => n > 0 && answers.filter(a => a <= n).length >= needed
        && (kinds[n - 1] !== 'interaction' || answers.filter(a => a >= n).length > tolerated);
    return Math.max(0, ...answers.filter(counts)) || null;
}

/** Every live replica has asked every other live member once */
export function reconcile(s) {
    const most = Math.max(0, ...s.members.filter(m => live(s, m)).map(m => count(s, m)));
    let added = 0;
    for (const m of replicas(s)) if (live(s, m)) {
        added += most - count(s, m);
        s.has.set(m, most);
    }
    // an event that a quorum has by now is stored, although its write failed
    if (s.last && !s.last.stored) s.last.stored = replicas(s).filter(m => count(s, m) >= s.written).length >= quorum(s.members.length);
    return added;
}

/** The next view, without the stopped members. The replicas follow from it */
export function nextView(s) {
    const before = replicas(s), gone = [...s.stopped];
    s.members = s.members.filter(m => live(s, m));
    s.stopped = new Set();
    s.view++;
    return {gone, added: replicas(s).filter(m => !before.includes(m))};
}

export function state(s) {
    const all = replicas(s), answers = all.filter(m => live(s, m)), needed = quorum(s.members.length);
    return {all, answers, needed, result: answers.length < needed ? null : read(answers.map(m => count(s, m)), needed, TOLERATED),
        behind: answers.some(m => count(s, m) < Math.max(...s.members.filter(x => live(s, x)).map(x => count(s, x)))), count: m => count(s, m)};
}
