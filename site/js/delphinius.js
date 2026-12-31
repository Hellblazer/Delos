// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Access rights, for the reader to query and change.
import {accessFigure, answer, DOCUMENTS, LINKS, newRights, PEOPLE} from './access-figure.js';
import './panel.js';

const $ = id => document.getElementById(id);
let state = newRights(), width = 0;
const button = (text, on, data) => {
    const b = document.createElement('button');
    b.type = 'button';
    b.textContent = text;
    b.className = on ? 'in' : '';
    b.setAttribute('aria-pressed', on);
    Object.assign(b.dataset, data);
    return b;
};
const label = text => Object.assign(document.createElement('span'), {className: 'who', textContent: text});
const reset = Object.assign(document.createElement('button'), {type: 'button', id: 'again', className: 'plain', textContent: 'Reset'});
const tell = ([kind, a, b]) => kind === 'g' ? `${a} may edit ${b}` : `${a} in ${b}`;

function draw() {
    const {off, who, what} = state, way = answer(state);
    $('access').innerHTML = accessFigure(state, width);
    $('names').replaceChildren(label('Person'), ...PEOPLE.map(n => button(n, n === who, {node: n})), label('Document'), ...DOCUMENTS.map(n => button(n, n === what, {node: n})));
    $('links').replaceChildren(label('Relationships, click to remove'), ...LINKS.map((l, i) => {
        const b = button(tell(l), false, {link: i});
        b.className = off.has(i) ? 'out' : '';
        b.setAttribute('aria-pressed', !off.has(i));
        return b;
    }), reset);
    $('said').textContent = way ? `${who} may edit ${what}: ${way.join(' → ')}.` : `${who} may not edit ${what}.`;
}
$('try').addEventListener('click', ({target}) => {
    const {node, link} = target.dataset, row = target.parentNode.id;
    if (node) state[PEOPLE.includes(node) ? 'who' : 'what'] = node;
    else if (link !== undefined) state.off.delete(+link) || state.off.add(+link);
    else if (target.id === 'again') state = newRights();
    else return;
    draw();
    if (row === 'names' || row === 'links') $(row).querySelector(node ? `[data-node="${node}"]` : link ? `[data-link="${link}"]` : '#again').focus();
});
new ResizeObserver(([{contentRect}]) => {
    const w = Math.min(760, Math.round(contentRect.width));
    if (w && w !== width) { width = w; draw(); }
}).observe($('access'));
document.documentElement.classList.add('live');
