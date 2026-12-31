// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The graph of units, for the reader to extend.
import {decide, extend, grow, newGraph} from './order.js';
import {graphFigure, NAMES} from './graph-figure.js';
import './panel.js';

const $ = id => document.getElementById(id);
let state, width = 0, said;

const name = u => `${NAMES[u.pid]}’s unit on level ${u.level}`;
function tell(news) {
    if (!news.length) {
        const level = state.graph.timing.length;
        return state.graph.levels.length < level + 4 ? `Level ${level} has no timing unit yet. This requires units on level ${level + 3}.`
            : `The vote on the timing unit of level ${level} is still open. It continues on the next levels.`;
    }
    const units = news.flatMap(r => r.units), to = state.graph.order.length, from = to - units.length + 1;
    const who = news.map(r => name(r.timing));
    return `${who.length > 1 ? who.slice(0, -1).join(', ') + ' and ' + who.at(-1) + ' are timing units' : who[0] + ' is the timing unit'}. ${units.length > 1 ? `Units ${from} to ${to} now have their positions` : `Unit ${to} now has its position`}.`;
}
function draw() {
    const {graph, stopped} = state;
    $('graph').innerHTML = graphFigure(state, width);
    $('names').replaceChildren(...NAMES.map((n, i) => {
        const b = document.createElement('button'), down = stopped.has(i);
        b.type = 'button';
        b.textContent = n;
        b.dataset.name = i;
        b.className = down ? 'out' : '';
        b.setAttribute('aria-pressed', down);
        b.setAttribute('aria-label', `Stop ${n}`);
        return b;
    }));
    $('said').textContent = said;
}
function next() {
    const {graph, stopped} = state;
    state.picked = null;
    if (stopped.size > 1) {
        // Those that run still make a unit on the level after the last full one, and then wait
        if (graph.levels.at(-1).filter(Boolean).length >= 3) grow(graph, stopped);
        state.stuck = true;
        said = `${stopped.size === 4 ? 'No member is' : 4 - stopped.size === 1 ? 'Only one member is' : 'Only 2 members are'} running. A unit must reference units of 3 members, so no further level is possible.`;
    } else {
        if (graph.levels.at(-1).filter(Boolean).length < 3) late();
        grow(graph, stopped);
        state.stuck = false;
        said = tell(extend(graph));
    }
    draw();
}
/** A level that too few had reached: those that run again make their units on it */
function late() {
    const {graph, stopped} = state, level = graph.levels.length - 1, had = graph.levels[level];
    graph.levels.pop();
    grow(graph, new Set([...stopped, ...had.keys()].filter(p => stopped.has(p) || had[p])));
    had.forEach((u, p) => { if (u) graph.levels[level][p] = u; });
}
function reset() {
    state = {graph: newGraph(4), stopped: new Set(), picked: null, stuck: false};
    for (let l = 0; l < 7; l++) grow(state.graph, state.stopped);
    said = tell(extend(state.graph));
}
$('names').addEventListener('click', e => {
    const p = e.target.dataset.name;
    if (p === undefined) return;
    if (!state.stopped.delete(+p)) state.stopped.add(+p);
    said = `${NAMES[p]} ${state.stopped.has(+p) ? 'is stopped and makes no units' : 'is running again and continues on the next level'}.`;
    state.stuck = false;
    draw();
    $('names').querySelector(`[data-name="${p}"]`)?.focus();
});
$('graph').addEventListener('click', e => {
    const id = e.target.closest('[data-unit]')?.dataset.unit;
    if (!id) return;
    const [p, l] = id.split('-'), u = state.graph.levels[l][p];
    state.picked = state.picked === u ? null : u;
    if (state.picked) said = `${name(u)} is above ${u.below.size} other unit${u.below.size === 1 ? '' : 's'}.`;
    else said = 'No unit is selected.';
    draw();
});
// One unit takes the focus, and the arrow keys move it
$('graph').addEventListener('keydown', e => {
    const id = e.target.dataset?.unit;
    if (!id) return;
    if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault();
        e.target.dispatchEvent(new MouseEvent('click', {bubbles: true}));
        return focus(id);
    }
    const by = {ArrowLeft: [0, -1], ArrowRight: [0, 1], ArrowUp: [-1, 0], ArrowDown: [1, 0]}[e.key];
    if (!by) return;
    e.preventDefault();
    const [p, l] = id.split('-').map(Number);
    focus(`${p + by[0]}-${l + by[1]}`);
});
function focus(id) {
    const to = [...$('graph').querySelectorAll(`[data-unit="${id}"]`)].find(u => u.getClientRects().length);
    if (!to) return;
    $('graph').querySelectorAll('[tabindex="0"]').forEach(u => u.setAttribute('tabindex', -1));
    to.setAttribute('tabindex', 0);
    to.focus();
}
$('next').addEventListener('click', next);
$('again').addEventListener('click', () => { reset(); draw(); });
reset();
new ResizeObserver(([{contentRect}]) => {
    const w = Math.min(900, Math.round(contentRect.width));
    if (w && w !== width) { width = w; draw(); }
}).observe($('graph'));
document.documentElement.classList.add('live');
