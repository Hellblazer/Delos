// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Two quorums, for the reader to resize.
import {overlap, quorumFigure, quorumOf} from './quorum-figure.js';

const $ = id => document.getElementById(id);
let width = 0;
const members = k => k === 1 ? '1 member' : `${k} members`;
function draw() {
    const n = +$('n').value, q = +$('q').value, {f, both, correct, safe, live} = overlap(n, q);
    $('nv').textContent = n;
    $('qv').textContent = q;
    $('overlap').innerHTML = quorumFigure(n, q, width);
    const common = both ? `At least ${members(both)} ${both === 1 ? 'is' : 'are'} in both quorums.` : 'The two quorums can have no member in common.';
    const result = !safe ? both ? `Up to ${f} can be faulty and vote for both, so two different decisions are possible.` : 'Two different decisions are possible, even if no member is faulty.'
        : `Up to ${f} can be faulty, so at least ${correct} ${correct === 1 ? 'is' : 'are'} correct. Two different decisions are not possible.`;
    $('said').textContent = `${common} ${result} ${live ? `If ${f} stop${f === 1 ? 's' : ''}, the other ${n - f} are sufficient for a decision.` : `If ${f} stop${f === 1 ? 's' : ''}, only ${n - f} remain, and no decision is possible.`}`;
}
$('n').addEventListener('input', () => {
    $('q').max = $('n').value;
    $('q').value = quorumOf(+$('n').value);
    draw();
});
$('q').addEventListener('input', draw);
new ResizeObserver(([{contentRect}]) => {
    const w = Math.min(760, Math.round(contentRect.width));
    if (w && w !== width) { width = w; draw(); }
}).observe($('overlap'));
document.documentElement.classList.add('live');
