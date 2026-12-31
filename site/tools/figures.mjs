// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Writes the figures into the pages, between <!--figure NAME--> and <!--/figure-->, so that they show without scripts.
//   node tools/figures.mjs          after a change to a figure
import {readFileSync, writeFileSync} from 'node:fs';
import {writeFigure} from '../js/write-figure.js';
import {cutFigure, pickFigure} from '../js/rings-figure.js';
import {partsFigure, partsList} from '../js/parts-figure.js';
import {keylogFigure} from '../js/keylog-figure.js';
import {act, newLog} from '../js/keylog.js';
import {viewFigure} from '../js/view-figure.js';
import {quorum} from '../js/view.js';
import {logFigure} from '../js/log-figure.js';
import {newStore, write} from '../js/replicas.js';
import {admissionFigure} from '../js/admission.js';
import {extend, grow, newGraph} from '../js/order.js';
import {graphFigure} from '../js/graph-figure.js';
import {change, newChain, submit} from '../js/chain.js';
import {chainFigure} from '../js/chain-figure.js';
import {resultsFigure, STATEMENTS} from '../js/statements.js';
import {accessFigure, newRights} from '../js/access-figure.js';
import {quorumFigure, quorumOf} from '../js/quorum-figure.js';
import {recoveryFigure} from '../js/recovery-figure.js';
import {MEMBERS} from '../js/members.js';
import {ringsFor, tolerance} from '../js/selection.js';

const ten = MEMBERS.slice(0, 10);
const log = newLog();
['write', 'rotate', 'write'].forEach(a => act(log, a));
const store = newStore(ten);
write(store);
write(store);
const graph = newGraph(4);
for (let l = 0; l < 7; l++) grow(graph, new Set());
extend(graph);
const chain = newChain();
submit(chain);
submit(chain);
change(chain);
submit(chain);
const both = draw => `<div class="wide">${draw(1120)}</div><div class="tall">${draw(358)}</div>`;

function sizes() {
    const rows = [];
    for (let n = 4; n <= 400; n++) if (rows.at(-1)?.rings !== ringsFor(n)) rows.push({from: n, rings: ringsFor(n), t: tolerance(n)});
    return rows.slice(0, 5).map(({from, rings, t}, i) => `<tr><td>${from}${i < 4 ? ' to ' + (rows[i + 1].from - 1) : ' to ' + (rows[5].from - 1)}</td>`
        + `<td class="dots" aria-hidden="true">${'<i></i>'.repeat(rings - t)}${'<i class="f"></i>'.repeat(t)}</td>`
        + `<td class="pk">${rings}</td><td>${t}</td><td>${rings - t}</td></tr>`).join('\n');
}

const figures = {
    write: () => `<div class="wide">${writeFigure(false)}</div><div class="tall">${writeFigure(true)}</div>`,
    cut: () => both(w => cutFigure(ten, 'view 1', w)),
    pick: () => both(w => pickFigure(ten, 'view 1', w).svg),
    sizes,
    parts: partsFigure,
    partslist: partsList,
    view: () => both(w => viewFigure({members: ten, view: 1, stopped: new Set([ten[6]]), wrong: null}, w)),
    quorums: () => [1, 2, 3, 4].map(t => `<tr><td>${3 * t + 1}</td><td>${quorum(3 * t + 1, t)}</td><td>${3 * t + 1 - quorum(3 * t + 1, t)}</td></tr>`).join('\n'),
    log: () => both(w => logFigure(store, w === 1120 ? 760 : 358)),
    exchange: () => both(w => admissionFigure({stopped: new Set(), what: 'first'}, w === 1120 ? 825 : 358)),
    graph: () => both(w => graphFigure({graph, stopped: new Set(), picked: null}, w === 1120 ? 760 : 358)),
    chain: () => both(w => chainFigure(chain, w === 1120 ? 760 : 358)),
    results: () => resultsFigure(STATEMENTS[1]),
    access: () => both(w => accessFigure(newRights(), w === 1120 ? 760 : 358)),
    overlap: () => both(w => quorumFigure(4, 3, w === 1120 ? 760 : 358)),
    sizesofquorums: () => [4, 5, 6, 7, 8, 9, 10, 13].map(n => `<tr><td>${n}</td><td>${quorumOf(n)}</td><td>${n - quorumOf(n)}</td></tr>`).join('\n'),
    recovery: () => both(w => recoveryFigure(18, w === 1120 ? 860 : 358)),
    keylog: () => both(w => keylogFigure(log, w === 1120 ? 825 : 358)),
};
for (const page of ['index.html', 'rings.html', 'stereotomy.html', 'fireflies.html', 'thoth.html', 'gorgoneion.html', 'ethereal.html', 'choam.html', 'sql-state.html', 'delphinius.html', 'quorums.html', 'recovery.html']) {
    const file = new URL('../' + page, import.meta.url), old = readFileSync(file, 'utf8');
    writeFileSync(file, old.replace(/(<!--figure (\w+)-->)[^]*?(<!--\/figure-->)/g, (_, a, name, b) => a + figures[name]() + b));
}
