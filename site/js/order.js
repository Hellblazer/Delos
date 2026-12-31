// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The order of the units in a graph, after UnanimousVoter, Extender and TimingRound of Ethereal.
// check/OrderVectors.java and check/order.mjs compare the two.
import {blake2b256, compare, digestOf} from './selection.js';

export const quorum = n => n - Math.floor((n - 1) / 3);

/** The graph as one member has it. No member has two units on a level here */
export function newGraph(n, {coin = u => digestOf(`value ${u.pid}/${u.level}`), permutation} = {}) {
    return {n, levels: [], coin, permutation: permutation ?? (tu => members(n).map(pid => ({pid, at: blake2b256([...tu.hash, pid])}))
        .sort((a, b) => compare(a.at, b.at)).map(p => p.pid)), timing: [], order: [], votes: new Map()};
}
const members = n => Array.from({length: n}, (_, i) => i);

/** parents: for each member its newest unit that this one names, or undefined */
export function add(graph, {pid, level, parents, hash}) {
    const u = {pid, level, parents, hash, below: new Set()};
    for (const p of parents) if (p) {
        u.below.add(p);
        p.below.forEach(x => u.below.add(x));
    }
    (graph.levels[level] ??= [])[pid] = u;
    return u;
}
/** The units one level below u that it is above */
const parentsOf = (graph, u) => graph.levels[u.level - 1].filter(p => p && u.below.has(p));

const needsQuorum = d => d < 5 ? d % 2 === 0 : d % 3 === 0;
const decides = d => d === 3 || d === 5 || d > 5 && d % 3 === 1;

/** The vote of u on the candidate: true, false, or undefined for none */
function vote(graph, c, u) {
    const d = u.level - c.level;
    if (d < 1) return undefined;
    if (d === 1) return u.below.has(c);
    let of = graph.votes.get(c);
    if (!of) graph.votes.set(c, of = new Map());
    if (!of.has(u)) of.set(u, compute(graph, c, u, d));
    return of.get(u);
}
function compute(graph, c, u, d) {
    if (needsQuorum(d)) return quorumOf(graph, c, u);
    const votes = parentsOf(graph, u).map(p => vote(graph, c, p));
    if (votes.includes(true)) return true;
    if (votes.includes(false)) return false;
    if (d <= 5) return true;
    if (d % 3 === 1) return undefined;
    const least = parentsOf(graph, u).map(graph.coin).sort(compare)[0];
    return (least.at(-1) & 1) === 1;
}
function quorumOf(graph, c, u) {
    const votes = parentsOf(graph, u).map(p => vote(graph, c, p));
    for (const v of [true, false]) if (votes.filter(x => x === v).length >= quorum(graph.n)) return v;
    return undefined;
}
/** Whether the candidate is accepted, with the level that decides it, or null while that is open */
export function decide(graph, c) {
    for (let level = c.level + 3; level < graph.levels.length; level++) {
        if (!decides(level - c.level)) continue;
        for (const u of graph.levels[level]) {
            const v = u && quorumOf(graph, c, u);
            if (v !== undefined && u) return {accepted: v, level, by: u};
        }
    }
    return null;
}

/** Order what can be ordered. The rounds that are new, each with its timing unit and the units that it orders */
export function extend(graph) {
    const news = [], done = new Set(graph.order);
    for (;;) {
        const level = graph.timing.length;
        if (graph.levels.length - 1 < level + 3) return news;
        const last = graph.timing.at(-1), candidates = (last ? graph.permutation(last) : members(graph.n)).map(pid => graph.levels[level][pid]).filter(Boolean);
        let timing, at;
        for (const c of candidates) {
            const d = decide(graph, c);
            if (!d) return news;
            if (d.accepted) {
                timing = c;
                at = d.level;
                break;
            }
        }
        if (!timing) return news;
        graph.timing.push(timing);
        const units = round(timing, done);
        units.forEach(u => done.add(u));
        graph.order.push(...units);
        news.push({timing, units, at});
    }
}
/** The units below the timing unit that no round before has ordered: in layers, and within these by their hashes */
function round(timing, done) {
    const units = [timing, ...timing.below].filter(u => !done.has(u)), layer = new Map();
    const total = new Uint8Array(32);
    for (const u of units.sort((a, b) => a.level - b.level)) {
        layer.set(u, Math.max(-1, ...u.parents.filter(p => layer.has(p)).map(p => layer.get(p))) + 1);
        u.hash.forEach((b, i) => total[i] ^= b);
    }
    const tie = new Map(units.map(u => [u, u.hash.map((b, i) => b ^ total[i])]));
    return units.sort((a, b) => layer.get(a) - layer.get(b) || compare(tie.get(a), tie.get(b)));
}

/**
 * The units of the next level. Each member names the units of a quorum, its own one among them, and knows of older units
 * by way of these. stopped: a Set of members. False if there are too few for a level.
 */
export function grow(graph, stopped, seed = '') {
    const level = graph.levels.length, up = members(graph.n).filter(p => !stopped.has(p));
    if (!level) {
        up.forEach(pid => add(graph, {pid, level, parents: [], hash: digestOf(`${seed}${pid}/0`)}));
        return true;
    }
    const before = graph.levels[level - 1].filter(Boolean);
    if (before.length < quorum(graph.n)) return false;
    for (const pid of up) {
        const mine = before.find(u => u.pid === pid);
        const others = before.filter(u => u !== mine).map(u => ({u, at: digestOf(`${seed}${pid}/${level}/${u.pid}`)})).sort((a, b) => compare(a.at, b.at));
        const direct = [mine, ...others.map(o => o.u)].filter(Boolean).slice(0, quorum(graph.n));
        const own = graph.levels.map(l => l[pid]).filter(Boolean);
        const known = new Set([...direct, ...own]);
        [...known].forEach(u => u.below.forEach(x => known.add(x)));
        const parents = members(graph.n).map(q => [...known].filter(u => u.pid === q).sort((a, b) => b.level - a.level)[0]);
        add(graph, {pid, level, parents, hash: digestOf(`${seed}${pid}/${level}`)});
    }
    return true;
}
