// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Compares the rules of the view on the page with the Java.
//   java -cp CLASSPATH_OF_FIREFLIES check/ViewVectors.java > vectors.txt; node check/view.mjs vectors.txt
import {readFileSync} from 'node:fs';
import {digestOf} from '../js/selection.js';
import {monitor, quorum, viewOf} from '../js/view.js';

let n = 0, bad = 0;
for (const line of readFileSync(process.argv[2], 'utf8').split('\n').filter(l => /^\d/.test(l))) {
    const [size, rings, votes, c, stopped, observers, ...accused] = line.split(' ');
    const members = Array.from({length: +size}, (_, i) => ({i, id: digestOf('member ' + i)}));
    const down = new Set(stopped.split(',').map(Number)), live = m => !down.has(m.i);
    const view = viewOf(digestOf('context ' + c), members, +rings, digestOf('view ' + c));
    const same = (a, b) => { n++; if (String(a) !== String(b)) { bad++; console.log(line, a, b); } };
    same(quorum(+rings, (rings - 1) / 3), votes);
    same(view.observers.map(m => m.i).join(','), observers);
    for (const a of accused) {
        const [who, by] = a.split(':');
        same(view.rings.map(r => monitor(r, members[who], live).i).join(','), by);
    }
}
console.log(`${n} answers, ${bad} differ`);
process.exit(bad ? 1 : 0);
