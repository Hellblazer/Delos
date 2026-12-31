// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The key log, for the reader to work as its owner or as a thief.
import {act, newLog} from './keylog.js';
import {keylogFigure} from './keylog-figure.js';

const $ = id => document.getElementById(id);
let log, width = 0;

function draw() {
    width = $('log').clientWidth < 700 ? 358 : 825;
    $('log').innerHTML = keylogFigure(log, width);
    document.querySelectorAll('[data-act^=thief]').forEach(b => b.disabled = log.stolen === null);
}
function start() {
    log = newLog();
    ['write', 'rotate', 'write'].forEach(a => act(log, a));
    $('said').textContent = 'The current key is key 2. The log contains the digest of key 3.';
    draw();
}
document.querySelectorAll('[data-act]').forEach(b => b.addEventListener('click', () => {
    const [taken, words] = act(log, b.dataset.act);
    $('said').textContent = words;
    draw();
}));
$('again').addEventListener('click', start);
addEventListener('resize', () => ($('log').clientWidth < 700 ? 358 : 825) !== width && draw());
document.documentElement.classList.add('live');
start();
