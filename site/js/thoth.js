// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The replicas of a log, for the reader to stop members of.
import {MEMBERS} from './members.js';
import {KINDS, newStore, nextView, reconcile, state, write} from './replicas.js';
import {logFigure} from './log-figure.js';
import {isOff, off} from './panel.js';

const $ = id => document.getElementById(id);
const list = names => names.length < 2 ? names.join('') : names.slice(0, -1).join(', ') + ' and ' + names.at(-1);
let s, width = 0;

function draw(said) {
    const {all, answers, needed, result, behind} = state(s), {last} = s;
    $('log').innerHTML = logFigure(s, width);
    $('names').replaceChildren(...s.members.map(m => {
        const b = document.createElement('button'), down = s.stopped.has(m);
        b.type = 'button';
        b.textContent = b.dataset.name = m.name;
        b.className = down ? 'out' : all.includes(m) ? 'in' : '';
        b.setAttribute('aria-pressed', down);
        b.setAttribute('aria-label', `Stop ${m.name}${all.includes(m) ? ', replica' : ''}`);
        return b;
    }));
    off($('write'), s.written === KINDS.length && last?.stored !== false);
    $('write').textContent = last?.stored === false ? 'Retry write' : 'Write event';
    off($('repair'), !behind);
    off($('next'), !s.stopped.size || behind);
    const reads = answers.length < needed ? ` Only ${answers.length} ${answers.length === 1 ? 'replica answers' : 'replicas answer'} and ${needed} are required, so a read fails.`
        : result ? ` A read returns event ${result - 1}.` : result === 0 ? ' The replicas do not have the log.' : ' The answers do not confirm any log, so a read fails.';
    $('said').textContent = said + reads;
}
function toggle(name) {
    const m = s.members.find(x => x.name === name);
    if (!m) return;
    const focused = document.activeElement?.dataset?.name, holds = state(s).all.includes(m);
    if (s.stopped.delete(m)) {
        const n = Math.max(...state(s).all.map(state(s).count)) - state(s).count(m);
        draw(`${name} has restarted.` + (holds && n > 0 ? ` It lacks ${n} ${n === 1 ? 'event' : 'events'}.` : ''));
    } else if (holds && state(s).all.filter(x => s.stopped.has(x)).length > 1) {
        draw('Two replicas are already stopped. Install the next view to replace them.');
    } else if (s.members.length - s.stopped.size > 4) {
        s.stopped.add(m);
        draw(holds ? `${name} has stopped. It is one of the replicas.` : `${name} has stopped. It is not a replica of this log.`);
    } else draw('The example needs at least four running members.');
    if (focused) $('names').querySelector(`[data-name="${focused}"]`)?.focus();
}
function reset() {
    s = newStore(MEMBERS.slice(0, 10));
    write(s);
    write(s);
    if (width) draw('All replicas have the complete log.');
}
$('names').addEventListener('click', e => toggle(e.target.dataset.name));
$('log').addEventListener('click', e => toggle(e.target.dataset.name));
$('write').addEventListener('click', () => {
    if (isOff($('write'))) return draw(`The example ends with event ${KINDS.length - 1}. Select Reset to start again.`);
    write(s);
    const {all, answers, needed} = state(s), {event, took, stored} = s.last, lag = answers.length - took;
    draw(`${took} of ${all.length} replicas took event ${event}, and ${needed} are required, so the write ${stored ? 'succeeded' : 'failed'}.`
        + (lag > 0 ? ` ${lag === 1 ? 'One running replica' : `${lag} running replicas`} could not take it, because an earlier event is missing there.` : ''));
});
$('repair').addEventListener('click', () => {
    if (isOff($('repair'))) return draw('Nothing to reconcile: no running replica lacks an event. For an example, stop a replica, write an event, and restart the replica.');
    const n = reconcile(s);
    draw(`The running replicas fetched ${n} missing ${n === 1 ? 'event' : 'events'} from other members.`);
});
$('next').addEventListener('click', () => {
    if (isOff($('next'))) return draw(s.stopped.size ? 'A running replica lacks events. In this example, reconcile first.' : 'All members are running, so there is no new view to install. Stop a member first.');
    const {gone, added} = nextView(s);
    draw(`View ${s.view} is installed without ${list(gone.map(m => m.name))}.`
        + (added.length ? ` ${list(added.map(m => m.name))} ${added.length > 1 ? 'are new replicas and do' : 'is a new replica and does'} not have the log yet.` : ' The replicas are the same.'));
});
$('again').addEventListener('click', reset);
reset();
new ResizeObserver(([{contentRect}]) => {
    const w = Math.min(760, Math.round(contentRect.width));
    if (w && w !== width) {
        const first = !width;
        width = w;
        first ? draw('All replicas have the complete log.') : $('log').innerHTML = logFigure(s, width);
    }
}).observe($('log'));
document.documentElement.classList.add('live');
