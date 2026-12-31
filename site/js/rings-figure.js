// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Draws picks on the rings. Positions and picks come from selection.js.
import {bftSubset, digestOf, fraction, ringsFor, ringsOf} from './selection.js';
import {CONTEXT} from './members.js';

const f = n => +n.toFixed(1);
const text = (x, y, s, a = '') => `<text x="${f(x)}" y="${f(y)}" ${a}>${s}</text>`;

export function select(members, point) {
    const rings = ringsOf(CONTEXT, members, ringsFor(members.length));
    return {rings, seats: bftSubset(CONTEXT, rings, digestOf(point))};
}

/** One ring, cut at the point and laid flat: the nearest member to the right that is not picked yet is the pick. */
function row(entries, seat, seated, x0, w, y, every) {
    const from = fraction(seat.place);
    const at = entries.map(({member, place}) => ({member, v: (fraction(place) - from + 1) % 1})).sort((a, b) => a.v - b.v);
    const reach = at.findIndex(e => e.member === seat.chosen);
    let o = `<line x1="${x0}" x2="${f(x0 + w)}" y1="${y}" y2="${y}" class="s"/>`;
    if (reach >= 0) o += `<line x1="${x0}" x2="${f(x0 + w * at[reach].v)}" y1="${y}" y2="${y}" class="c"/>`;
    o += `<path d="M${x0 - 5} ${y - 10}h10l-5 9z" style="fill:var(--ink)"/>`;
    // names go below the line, or above it where the one before is too near
    const end = [-99, -99];
    let noted = false, last = ''; // the pick is drawn last, over its neighbours
    at.forEach(({member, v}, i) => {
        const x = x0 + w * v, pick = i === reach, had = seated.has(member), named = every || i <= reach;
        const half = member.name.length * 3.9;
        const mark = `<circle class="pt" data-name="${member.name}" cx="${f(x)}" cy="${y}" r="${pick ? 5.5 : 3.6}" style="fill:${
            pick ? 'var(--com)' : had ? 'var(--bg)' : 'var(--ink2)'};stroke:${pick || had ? 'var(--com)' : 'var(--ink2)'}"/>`;
        if (pick) last = mark; else o += mark;
        if (!named) return;
        const up = x - half < end[0] + 3 ? 1 : 0;
        if (up && x - half < end[1] + 2 && !pick) return; // no room, the names below the figure have it
        end[up] = x + half;
        o += text(x, up ? y - 12 : y + 21, member.name, `font-size="14.5" text-anchor="middle" class="${pick || (had && i < reach) ? 'com' : 'two'}"${
            pick ? ' font-weight="700"' : ''}`);
        if (had && i < reach && !up && !noted) {
            noted = true;
            o += text(x, y + 35, 'already selected', 'font-size="13" text-anchor="middle" class="com"');
        }
    });
    return o + last;
}

/** All rings for one point, as the content of an svg of the given width in pixels. */
export function pickFigure(members, point, width) {
    const {rings, seats} = select(members, point), narrow = width < 700;
    const x0 = narrow ? 52 : 64, w = width - x0 - (narrow ? 58 : 90), gap = narrow ? 56 : 58, seated = new Set();
    let o = '';
    rings.forEach((ring, r) => {
        const y = 24 + r * gap, {chosen} = seats[r];
        o += text(x0 - 12, y + 5, `ring ${r}`, 'font-size="15" text-anchor="end" class="two"');
        o += row(ring, seats[r], seated, x0, w, y, !narrow && members.length <= 12);
        o += text(x0 + w + 12, y + 5, chosen ? chosen.name : 'none left', `font-size="${chosen ? 17 : 13}" class="${chosen ? 'com' : 'two'}" font-weight="500"`);
        if (chosen) seated.add(chosen);
    });
    const height = 24 + rings.length * gap;
    return {seats: seats.filter(s => s.chosen).map(s => s.chosen.name), rings: rings.length,
            svg: `<svg viewBox="0 0 ${width} ${height}" role="img" aria-label="The rings, starting at the selection key ${
                point.replace(/[&<>"]/g, '')}, and the member selected on each">${o}</svg>`};
}

/** One ring as a circle, and the same ring cut at the point. */
export function cutFigure(members, point, width) {
    const {rings, seats} = select(members, point), narrow = width < 700;
    const cx = narrow ? width / 2 : 172, cy = 136, R = 84, turn = v => 2 * Math.PI * v - Math.PI / 2;
    const on = (v, r) => [cx + r * Math.cos(turn(v)), cy + r * Math.sin(turn(v))];
    const pick = seats[0].chosen, from = fraction(seats[0].place);
    const at = rings[0].map(({member, place}) => ({member, v: fraction(place)}));
    const labels = at.map(e => e.v); // moved apart where two are too near to be read
    for (let n = 0; n < 60; n++) {
        for (let i = 1; i < labels.length; i++) {
            const d = 0.036 - (labels[i] - labels[i - 1]);
            if (d > 0) { labels[i] += d / 2; labels[i - 1] -= d / 2; }
        }
    }
    const [ax, ay] = on(from, R), to = at.find(e => e.member === pick).v, [bx, by] = on(to, R);
    let o = `<circle cx="${cx}" cy="${cy}" r="${R}" class="s"/>`;
    o += `<path d="M${f(ax)} ${f(ay)}A${R} ${R} 0 ${(to - from + 1) % 1 > 0.5 ? 1 : 0} 1 ${f(bx)} ${f(by)}" class="c"/>`;
    o += `<path d="M-5 -10h10l-5 9z" transform="translate(${f(ax)} ${f(ay)}) rotate(${f(from * 360)})" style="fill:var(--ink)"/>`;
    at.forEach(({member, v}, i) => {
        const [x, y] = on(v, R), [lx, ly] = on(labels[i], R + 13), c = Math.cos(turn(labels[i])), is = member === pick;
        o += `<circle cx="${f(x)}" cy="${f(y)}" r="${is ? 5.5 : 3.6}" style="fill:var(--${is ? 'com' : 'ink2'})"/>`;
        o += text(lx, ly + 5, member.name, `font-size="14.5" text-anchor="${Math.abs(c) < 0.25 ? 'middle' : c > 0 ? 'start' : 'end'}" class="${is ? 'com' : 'two'}"${is ? ' font-weight="700"' : ''}`);
    });
    const [px, py] = on(from, R + 16);
    o += text(px, py + 4, 'selection key', `font-size="14.5" font-style="italic" text-anchor="${Math.cos(turn(from)) > 0 ? 'start' : 'end'}"`);
    const x0 = narrow ? 8 : 370, w = width - x0 - 16, y = narrow ? 290 : cy;
    o += row(rings[0], seats[0], new Set(), x0, w, y, true);
    o += text(x0 - (narrow ? 5 : 0), y - 30, 'The same ring, starting at the selection key', 'font-size="15" font-style="italic"');
    return `<svg viewBox="0 0 ${width} ${narrow ? 322 : 268}" role="img" aria-label="Ring 0 as a circle, and the same ring as a line that starts at the selection key">${o}</svg>`;
}
