// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Draws a view: the rings with the accusations against stopped members, and the votes of the observers.
import {digestOf, fraction} from './selection.js';
import {CONTEXT} from './members.js';
import {monitor, quorum, viewOf} from './view.js';

const RINGS = 4, TOLERATED = 1; // of a group of 4 to 19 members
const f = n => +n.toFixed(1);
const text = (x, y, s, a = '') => `<text x="${f(x)}" y="${f(y)}" ${a}>${s}</text>`;

/** state: {members, view, stopped: Set of members, wrong: null or {ring, accused}} */
export function outcome({members, view, stopped, wrong}) {
    const {rings, observers} = viewOf(CONTEXT, members, RINGS, digestOf(`view ${view}`)), live = m => !stopped.has(m);
    const accusations = [...stopped].flatMap(accused =>
        rings.map((ring, r) => ({ring: r, accused, by: monitor(ring, accused, live)})).filter(a => a.by));
    if (wrong) accusations.push({...wrong, by: monitor(rings[wrong.ring], wrong.accused, live), wrong: true});
    const votes = observers.filter(live), required = quorum(RINGS, TOLERATED);
    return {rings, observers, accusations, votes, required, changes: stopped.size > 0 && votes.length >= required};
}

export function viewFigure(state, width) {
    const {rings, observers, accusations, votes, required, changes} = outcome(state), {stopped, view} = state;
    const narrow = width < 700, x0 = narrow ? 48 : 64, w = width - x0 - 12, gap = narrow ? 74 : 78;
    let o = '<defs><marker id="tip" viewBox="0 0 8 8" refX="7" refY="4" markerWidth="7" markerHeight="7" orient="auto"><path d="M0 0.5L8 4L0 7.5z" style="fill:var(--ink)"/></marker></defs>';
    rings.forEach((ring, r) => {
        const y = 38 + r * gap, x = m => x0 + w * fraction(ring.find(e => e.member === m).place), here = accusations.filter(a => a.ring === r);
        o += text(x0 - 12, y + 5, `ring ${r}`, 'font-size="15" text-anchor="end" class="two"') + `<line x1="${x0}" x2="${x0 + w}" y1="${y}" y2="${y}" class="s"/>`;
        for (const a of here) {
            const from = x(a.by), to = x(a.accused), dash = a.wrong ? 'stroke-dasharray="3 3"' : '';
            const h = d => Math.min(26, 8 + d / 9), arc = (p, q, tip) => {
                const up = h(Math.abs(q - p));
                return `<path d="M${f(p)} ${y - 6}C${f(p)} ${f(y - 6 - up)} ${f(q)} ${f(y - 6 - up)} ${f(q)} ${y - 6}" fill="none" class="k" ${dash} ${tip ? 'marker-end="url(#tip)"' : ''}/>`;
            };
            // the ring goes on from its end to its beginning
            if (to > from) o += arc(from, to, true);
            else o += `<path d="M${f(from)} ${y - 6}V${y - 20}H${x0 + w}M${x0} ${y - 20}H${f(to)}V${y - 7}" fill="none" class="k" ${dash} marker-end="url(#tip)"/>`;
        }
        const named = m => !narrow || here.some(a => a.by === m || a.accused === m), end = [-99, -99, -99];
        for (const {member: m} of ring) {
            const at = x(m), down = stopped.has(m), half = m.name.length * 3.9;
            o += `<circle class="pt" data-name="${m.name}" cx="${f(at)}" cy="${y}" r="4" style="fill:var(--${down ? 'bg' : 'ink2'});stroke:var(--${down ? 'bad' : 'ink2'});stroke-width:${down ? 2 : 1}"/>`;
            if (!named(m)) continue;
            const row = end.findIndex(e => at - half > e + 3), put = row < 0 ? 2 : row, tx = Math.min(Math.max(at, x0 + half - 6), x0 + w + 10 - half);
            end[put] = tx + half;
            o += text(tx, y + 20 + 14 * put, m.name, `font-size="14.5" text-anchor="middle" ${down ? 'style="fill:var(--bad);font-weight:700"' : 'class="two"'}`);
        }
    });
    const y = 38 + RINGS * gap + 22, step = narrow ? 62 : 84;
    o += text(0, y, `Observers of view ${view}`, 'font-size="16" style="font-weight:700"');
    observers.forEach((m, i) => {
        const x = 8 + i * step, down = stopped.has(m);
        o += `<circle cx="${x}" cy="${y + 24}" r="6" style="fill:var(--${down ? 'bg' : 'com'});stroke:var(--${down ? 'bad' : 'com'});stroke-width:2"/>`;
        o += text(x + 12, y + 29, m.name, `font-size="15" style="fill:var(--${down ? 'bad' : 'com'})"`);
    });
    const verdict = !stopped.size ? 'No vote: no member has joined or left'
        : `${votes.length} ${votes.length === 1 ? 'vote' : 'votes'}, ${required} required: ${changes ? `view ${view + 1} can be installed` : `view ${view} cannot change`}`;
    o += narrow ? text(0, y + 58, verdict, 'font-size="16"') : text(8 + 4 * step + 24, y + 29, verdict, 'font-size="16"');
    return `<svg viewBox="0 0 ${width} ${y + (narrow ? 68 : 40)}" role="img" aria-label="View ${view}: the rings, the accusations and the votes. ${verdict}">${o}</svg>`;
}
