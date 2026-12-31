// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Draws the replicas of one key event log: a row for each replica, with the events that it has.
import {KINDS, state} from './replicas.js';

const text = (x, y, s, a = '') => `<text x="${x}" y="${y}" ${a}>${s}</text>`;
const plural = (n, what) => `${n} ${what}${n === 1 ? '' : 's'}`;

/** What a write and a read give, in words */
export function results(s) {
    const {answers, needed, result} = state(s), {last} = s;
    return {
        write: !last ? 'Write: none yet' : `Write of event ${last.event}: ${last.stored ? 'stored' : 'failed'}`,
        read: result ? `Read: returns event ${result - 1}` : result === 0 ? 'Read: identifier unknown'
            : answers.length < needed ? `Read: fails, ${plural(answers.length, 'answer')}, ${needed} required` : 'Read: fails, no log confirmed',
        writes: !last || last.stored, reads: !!result,
    };
}

export function logFigure(s, width) {
    const {all, count} = state(s), narrow = width < 600, x0 = narrow ? 68 : 96, step = narrow ? 34 : 56, gap = 40, y0 = 62;
    const most = Math.max(s.written, ...all.map(count));
    const mark = (i, x, y, how) => KINDS[i] === 'interaction'
        ? `<circle cx="${x}" cy="${y}" r="6.5" ${how('ink2')}/>` : `<rect x="${x - 7}" y="${y - 7}" width="14" height="14" rx="1.5" ${how('key')}/>`;
    const full = c => `style="fill:var(--${c});stroke:var(--${c});stroke-width:1.5"`, none = () => 'style="fill:none;stroke:var(--ink2);stroke-width:1.2;stroke-dasharray:2 3"';
    let o = text(0, 14, 'Event', 'font-size="15" class="two"');
    for (let i = 0; i < most; i++) o += text(x0 + i * step, 14, i, `font-size="15" text-anchor="middle" ${s.last?.event === i ? 'style="fill:var(--write);font-weight:700"' : 'class="two"'}`);
    o += text(0, 42, `Replicas in view ${s.view}`, 'font-size="16" style="font-weight:700"');
    all.forEach((m, r) => {
        const y = y0 + 10 + r * gap, down = s.stopped.has(m), n = count(m);
        o += `<circle class="pt" data-name="${m.name}" cx="7" cy="${y}" r="6" style="fill:var(--${down ? 'bg' : 'com'});stroke:var(--${down ? 'bad' : 'com'});stroke-width:2"/>`
            + text(19, y + 5, m.name, `font-size="15.5" style="fill:var(--${down ? 'bad' : 'com'})"`)
            + `<g ${down ? 'opacity=".4"' : ''}>`;
        for (let i = 0; i < most; i++) o += mark(i, x0 + i * step, y, i < n ? full : none);
        o += '</g>';
        if (!narrow) o += text(x0 + most * step, y + 5, down ? 'stopped' : n === most ? 'complete' : `${plural(most - n, 'event')} missing`, `font-size="15" ${down ? 'style="fill:var(--bad)"' : 'class="two"'}`);
    });
    const {write, read, writes, reads} = results(s), y = y0 + all.length * gap + 22, tone = ok => `font-size="16" style="${ok ? 'fill:var(--ink)' : 'fill:var(--bad)'}"`;
    o += text(0, y, write, tone(writes)) + text(narrow ? 0 : 300, narrow ? y + 24 : y, read, tone(reads));
    const k = narrow ? y + 56 : y + 34;
    o += `<rect x="0" y="${k - 11}" width="12" height="12" rx="1.5" ${full('key')}/>` + text(19, k, 'inception or rotation: sets the keys', 'font-size="14.5" class="two"')
        + `<circle cx="${narrow ? 6 : 306}" cy="${narrow ? k + 17 : k - 5}" r="6" ${full('ink2')}/>` + text(narrow ? 19 : 319, narrow ? k + 22 : k, 'interaction', 'font-size="14.5" class="two"');
    return `<svg viewBox="0 0 ${width} ${narrow ? k + 30 : k + 10}" role="img" aria-label="The replicas of one key event log in view ${s.view}. ${write}. ${read}.">${o}</svg>`;
}
