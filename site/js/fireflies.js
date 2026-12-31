// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The view, for the reader to stop members in.
import {MEMBERS} from './members.js';
import {off} from './panel.js';
import {outcome, viewFigure} from './view-figure.js';

const $ = id => document.getElementById(id);
const list = names => names.length < 2 ? names.join('') : names.slice(0, -1).join(', ') + ' and ' + names.at(-1);
let state, width = 0, count = 0;

function draw(what = '') {
    const {observers, accusations, votes, required, changes} = outcome(state), {stopped, members, view} = state;
    $('view').innerHTML = viewFigure(state, width);
    $('names').replaceChildren(...members.map(m => {
        const b = document.createElement('button');
        b.type = 'button';
        b.textContent = b.dataset.name = m.name;
        b.className = stopped.has(m) ? 'out' : observers.includes(m) ? 'in' : '';
        b.setAttribute('aria-pressed', stopped.has(m));
        b.setAttribute('aria-label', `Stop ${m.name}${observers.includes(m) ? ', observer' : ''}`);
        return b;
    }));
    off($('install'), !changes);
    let said = what;
    if (!said && !stopped.size) said = `View ${view} has ${members.length} members, and all of them respond.`;
    if (stopped.size && !state.wrong) {
        const names = list([...stopped].map(m => m.name)), by = new Set(accusations.filter(a => !a.wrong).map(a => a.by.name));
        said += ` ${names} ${stopped.size > 1 ? 'do' : 'does'} not respond and ${stopped.size > 1 ? 'are' : 'is'} accused by ${list([...by])}. `
            + (changes ? `${votes.length} observers can vote, and ${required} votes are required, so the next view can be installed.`
                : members.length < required ? `The group has fewer than ${required} members, so it cannot change its view.`
                : `${votes.length ? `Only ${votes.length} ${votes.length === 1 ? 'observer' : 'observers'}` : 'No observer'} can vote, and ${required} votes are required. The view cannot change until observers return.`);
    }
    $('said').textContent = said.trim();
}
function toggle(name) {
    const m = state.members.find(x => x.name === name);
    if (!m) return;
    const focused = document.activeElement?.dataset?.name;
    state.wrong = null;
    if (state.stopped.delete(m)) draw(`${name} has restarted and rebuts the accusations.`);
    else if (state.stopped.size < state.members.length - 1) {
        state.stopped.add(m);
        draw();
    } else draw('One member has to keep running in this example.');
    if (focused) $('names').querySelector(`[data-name="${focused}"]`)?.focus();
}
function reset() {
    state = {members: MEMBERS.slice(0, 10), view: 1, stopped: new Set([MEMBERS[6]]), wrong: null};
    if (width) draw();
}
$('names').addEventListener('click', e => toggle(e.target.dataset.name));
$('view').addEventListener('click', e => toggle(e.target.dataset.name));
$('install').addEventListener('click', () => {
    if (!outcome(state).changes) {
        state.wrong = null;
        return draw(state.stopped.size ? '' : 'All members respond, so there is no new view to install. Stop a member first.');
    }
    const gone = [...state.stopped].map(m => m.name);
    state = {members: state.members.filter(m => !state.stopped.has(m)), view: state.view + 1, stopped: new Set(), wrong: null};
    const {observers} = outcome(state);
    draw(`View ${state.view} is installed without ${list(gone)}. It has ${state.members.length} members, and its observers are ${list(observers.map(m => m.name))}.`);
});
$('wrong').addEventListener('click', () => {
    const live = state.members.filter(m => !state.stopped.has(m));
    if (live.length < 2) return draw('An accusation requires two running members.');
    state.wrong = {ring: count % 4, accused: live[count++ % live.length]};
    const {by, accused, ring} = outcome(state).accusations.at(-1);
    draw(`${by.name} falsely accuses ${accused.name} on ring ${ring}. ${accused.name} is running, so it rebuts with a new note that disables ring ${ring}. It stays in the view.`);
});
$('again').addEventListener('click', reset);
reset();
new ResizeObserver(([{contentRect}]) => {
    const w = Math.round(contentRect.width);
    if (w && w !== width) { width = w; draw(); }
}).observe($('view'));
document.documentElement.classList.add('live');
