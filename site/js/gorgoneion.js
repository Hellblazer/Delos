// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The admission, for the reader to disturb.
import {admission, admissionFigure, VALIDATORS} from './admission.js';
import './panel.js';

const $ = id => document.getElementById(id);
let state, width = 0;

function draw() {
    const {verdict, bad} = admission(state);
    $('exchange').innerHTML = admissionFigure(state, width);
    $('names').replaceChildren(...VALIDATORS.map(m => {
        const b = document.createElement('button'), down = state.stopped.has(m);
        b.type = 'button';
        b.textContent = b.dataset.name = m.name;
        b.className = down ? 'out' : 'in';
        b.setAttribute('aria-pressed', down);
        b.setAttribute('aria-label', `Stop ${m.name}`);
        return b;
    }));
    $('late').setAttribute('aria-pressed', state.what === 'late');
    $('twice').setAttribute('aria-pressed', state.what === 'again');
    $('said').textContent = verdict;
}
function toggle(name) {
    const m = VALIDATORS.find(x => x.name === name);
    if (!m) return;
    const focused = document.activeElement?.dataset?.name;
    if (!state.stopped.delete(m)) state.stopped.add(m);
    state.what = 'first';
    draw();
    if (focused) $('names').querySelector(`[data-name="${focused}"]`)?.focus();
}
const reset = () => state = {stopped: new Set(), what: 'first'};
$('names').addEventListener('click', e => toggle(e.target.dataset.name));
$('exchange').addEventListener('click', e => toggle(e.target.dataset.name));
for (const [id, what] of [['late', 'late'], ['twice', 'again']]) $(id).addEventListener('click', () => {
    state = {stopped: new Set(), what: state.what === what ? 'first' : what};
    draw();
});
$('again').addEventListener('click', () => { reset(); draw(); });
reset();
new ResizeObserver(([{contentRect}]) => {
    const w = Math.min(900, Math.round(contentRect.width));
    if (w && w !== width) { width = w; draw(); }
}).observe($('exchange'));
document.documentElement.classList.add('live');
