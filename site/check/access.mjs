// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Compares js/access.js with the answers of AccessVectors.java:  node check/access.mjs access.txt
import {readFileSync} from 'node:fs';
import {check} from '../js/access.js';

let graphs = 0, asked = 0, yes = 0, wrong = 0;
for (const line of readFileSync(process.argv[2], 'utf8').split('\n').filter(l => l.startsWith('V '))) {
    const [, answers, ...links] = line.trim().split(' '), of = kind => links.filter(l => l[0] === kind).map(l => [l[1], l[2]]);
    const rights = {subjects: of('s'), objects: of('o'), grants: of('g')};
    graphs++;
    [...answers].forEach((a, i) => {
        const mine = check(rights, String(Math.floor(i / 6)), String(i % 6)) !== null;
        asked++;
        yes += mine;
        wrong += mine !== (a === '1');
    });
}
console.log(`${graphs} graphs, ${asked} checks, ${yes} allowed, ${wrong} differ`);
