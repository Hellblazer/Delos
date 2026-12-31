// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Compares the sizes of js/quorum-figure.js with those of QuorumVectors.java:  node check/quorums.mjs quorums.txt
import {readFileSync} from 'node:fs';
import {overlap, quorumOf, tolerance} from '../js/quorum-figure.js';

let sizes = 0, wrong = 0;
for (const line of readFileSync(process.argv[2], 'utf8').split('\n').filter(l => l.startsWith('V '))) {
    const [, n, f, q] = line.split(' ').map(Number), o = overlap(n, q);
    sizes++;
    if (tolerance(n) !== f || quorumOf(n) !== q || !o.safe || !o.live || overlap(n, 2 * f).safe && n === 3 * f + 1) wrong++;
}
console.log(`${sizes} sizes, ${wrong} differ`);
