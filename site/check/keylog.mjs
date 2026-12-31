// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Compares the key log of the page with the Java.
//   java -cp CLASSPATH_OF_STEREOTOMY check/KeyLogVectors.java > vectors.txt; node check/keylog.mjs vectors.txt
import {readFileSync} from 'node:fs';
import {act, newLog} from '../js/keylog.js';

const ACTION = {w: 'write', r: 'rotate', s: 'steal', W: 'thiefWrites', R: 'thiefRotates'};
let turns = 0, bad = 0;
const lines = readFileSync(process.argv[2], 'utf8').split('\n').filter(l => /^([wrsWR][+-])+ i/.test(l));
for (const line of lines) {
    const [run, end] = line.split(' '), log = newLog();
    let here = '';
    for (const [, a] of run.matchAll(/(.)[+-]/g)) here += a + (act(log, ACTION[a])[0] ? '+' : '-'), turns++;
    const last = log.entries.map(e => e.kind === 'interaction' ? e.thief ? 'W' : 'w' : e.kind[0]).join('');
    if (here !== run || last !== end) bad++, console.log(`Java ${line}\nhere ${here} ${last}`);
}
console.log(`${lines.length} logs, ${turns} turns, ${bad} differ`);
process.exit(bad || !lines.length ? 1 : 0);
