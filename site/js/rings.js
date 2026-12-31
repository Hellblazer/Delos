// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The figure of the picks, for the reader to work.
import {MEMBERS} from './members.js';
import './panel.js';
import {pickFigure} from './rings-figure.js';

const $ = id => document.getElementById(id);
const out = new Set();
let before = null, width = 0;

const list = names => names.length < 2 ? names.join('') : names.slice(0, -1).join(', ') + ' and ' + names.at(-1);

function draw(what) {
    const present = MEMBERS.slice(0, +$('size').value), members = present.filter(m => !out.has(m.name));
    const point = $('point').value || ' ';
    const {svg, seats, rings} = pickFigure(members, point, width);
    $('pick').innerHTML = svg;
    $('sizeis').textContent = `Group size: ${members.length}`;
    $('names').replaceChildren(...present.map(({name}) => {
        const b = document.createElement('button');
        b.type = 'button';
        b.textContent = name;
        b.dataset.name = name;
        b.className = out.has(name) ? 'out' : seats.includes(name) ? 'in' : '';
        b.setAttribute('aria-pressed', out.has(name));
        b.setAttribute('aria-label', `${name}, ${out.has(name) ? 'removed, restore' : 'remove'}`);
        return b;
    }));
    let said = `${rings} rings, ${seats.length} members selected: ${list(seats)}.`;
    if (before && what) {
        const came = seats.filter(n => !before.includes(n)), left = before.filter(n => !seats.includes(n));
        const change = came.length || left.length
            ? [came.length && `Added: ${list(came)}.`, left.length && `No longer selected: ${list(left)}.`].filter(Boolean).join(' ')
            : 'The selection is unchanged.';
        said = `${what} ${change} ${said}`;
    }
    $('said').textContent = said;
    before = seats;
}

function toggle(name) {
    if (!name) return;
    const focused = document.activeElement?.dataset?.name;
    const back = out.delete(name);
    if (!back) {
        if (+$('size').value - out.size <= 1) return draw('The last member cannot be removed.');
        out.add(name);
    }
    draw(back ? `${name} restored.` : `${name} removed.`);
    if (focused) $('names').querySelector(`[data-name="${focused}"]`)?.focus();
}

$('pick').addEventListener('click', e => toggle(e.target.dataset.name));
$('names').addEventListener('click', e => toggle(e.target.dataset.name));
$('next').addEventListener('click', () => {
    const m = $('point').value.match(/^(.*?)(\d{1,9})$/);
    $('point').value = m ? m[1] + (+m[2] + 1) : 'view 1';
    draw(`Selection key: ${$('point').value}.`);
});
$('point').addEventListener('input', () => draw('Selection key changed.'));
$('size').addEventListener('input', () => {
    out.clear();
    draw(`Group size: ${$('size').value}.`);
});
new ResizeObserver(([{contentRect}]) => {
    const w = Math.round(contentRect.width);
    if (w && w !== width) { width = w; draw(); }
}).observe($('pick'));
document.documentElement.classList.add('live');
