// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Compares the read on the page with KeyLogs, once all have answered: node check/replicas.mjs vectors.txt
import {readFileSync} from 'node:fs';
import {longest} from '../js/replicas.js';

const KIND = {e: 'inception', i: 'interaction', r: 'rotation'};
let n = 0, bad = 0;
for (const line of readFileSync(process.argv[2], 'utf8').split('\n').filter(l => l.startsWith('v '))) {
    const [, kinds, needed, tolerated, answers, expected] = line.split(' ');
    n++;
    const got = longest(answers.split(',').map(Number), +needed, +tolerated, [...kinds].map(k => KIND[k])) ?? 0;
    if (got !== +expected) { bad++; console.log(line, got); }
}
console.log(`${n} reads, ${bad} differ`);
process.exit(bad || !n ? 1 : 0);
