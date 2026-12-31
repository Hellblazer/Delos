// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// node check/order.mjs order.txt     compares js/order.js with the output of OrderVectors.java
import {readFileSync} from 'node:fs';
import {add, decide, extend, grow, newGraph} from '../js/order.js';

const unhex = s => Uint8Array.from(s.match(/../g), h => parseInt(h, 16));
let graphs = 0, rounds = 0, wrong = 0, late = 0, prefixes = 0;
let g, want, perms;
function finish() {
    if (!g) return;
    graphs++;
    const got = extend(g);
    got.forEach(r => { if (r.at > r.timing.level + 3) late++; });
    for (let i = 0; i < Math.max(got.length, want.length); i++) {
        rounds++;
        if (got[i]?.units.map(u => `${u.pid}-${u.level}`).join() !== want[i]?.units) wrong++;
    }
    // A member that has only a part of the graph has the beginning of the same order
    for (const top of g.levels.at(-3)) {
        const part = newGraph(g.n, {permutation: g.permutation});
        [...top.below, top].forEach(u => { (part.levels[u.level] ??= [])[u.pid] = u; });
        for (let l = 0; l < part.levels.length; l++) part.levels[l] = Array.from({length: g.n}, (_, p) => part.levels[l][p]);
        extend(part);
        prefixes++;
        if (part.order.some((u, i) => u !== g.order[i])) wrong++;
    }
}
for (const line of readFileSync(process.argv[2], 'utf8').split('\n')) {
    const [kind, ...f] = line.split(' ');
    if (kind === 'g') {
        finish();
        const order = perms = new Map();
        g = newGraph(+f[0], {permutation: tu => order.get(Buffer.from(tu.hash).toString('hex')) ?? []});
        want = [];
    } else if (kind === 'u') {
        add(g, {pid: +f[0], level: +f[1], hash: unhex(f[2]), parents: f[3].split(',').map((l, p) => l === '-' ? undefined : g.levels[+l][p])});
    } else if (kind === 't') {
        perms.set(f[0], f[1].split(',').map(Number));
        want.push({units: f[2]});
    }
}
finish();
console.log(`${graphs} graphs, ${rounds} rounds, ${late} decided later than after 3 levels, ${prefixes} partial graphs, ${wrong} differ`);
process.exit(wrong ? 1 : 0);
