// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Draws the graph of units: a row for each member, a column for each level. Units that have a position show its number.
import {MEMBERS} from './members.js';

const f = n => +n.toFixed(1);
export const NAMES = MEMBERS.slice(0, 4).map(m => m.name);
export const shown = width => width < 640 ? 7 : 9;

export function graphFigure({graph, stopped, picked}, width) {
    const narrow = width < 640, left = narrow ? 48 : 70, r = narrow ? 13 : 14, gap = narrow ? 62 : 58, top = 44, most = shown(width);
    const last = graph.levels.length - 1, first = Math.max(0, last - most + 1);
    const x = l => f(left + 14 + (l - first) * ((width - left - 34) / (most - 1))), y = p => top + p * gap;
    const at = new Map(graph.order.map((u, i) => [u, i + 1])), timing = new Set(graph.timing);
    const near = u => !picked || u === picked || picked.below.has(u);
    let lines = '', dots = '', o = '';
    for (let l = first; l <= last; l++) {
        o += `<text x="${x(l)}" y="14" text-anchor="middle" font-size="15" class="two">${l === first && !narrow ? 'level ' : ''}${l}</text>`;
        for (const u of graph.levels[l]) if (u) {
            for (const p of u.parents) if (p && p.level === l - 1 && l > first) {
                const strong = picked && near(u) && near(p);
                lines += `<line x1="${x(l)}" y1="${y(u.pid)}" x2="${x(l - 1)}" y2="${y(p.pid)}" style="stroke:var(--${strong ? 'ink' : 'line'});stroke-width:${strong ? 1.4 : 1}" ${picked && !strong ? 'opacity=".35"' : ''}/>`;
            }
            const n = at.get(u), blue = timing.has(u), name = `${NAMES[u.pid]}, level ${l}`;
            dots += `<g class="pt" data-unit="${u.pid}-${l}" role="button" tabindex="${u === picked || (!picked && l === last && !dots.includes('tabindex="0"')) ? 0 : -1}" aria-label="${name}${n ? `, position ${n}` : ''}" ${near(u) ? '' : 'opacity=".35"'}><title>${name}${n ? `, position ${n}` : ''}</title>`
                + `<circle cx="${x(l)}" cy="${y(u.pid)}" r="${r}" style="fill:var(--${blue ? 'com' : n ? 'ink' : 'bg'});stroke:var(--${blue ? 'com' : 'ink'});stroke-width:${u === picked ? 3 : 1.4}"/>`
                + (n ? `<text x="${x(l)}" y="${y(u.pid) + 5}" text-anchor="middle" font-size="${n > 99 ? 12.5 : 14.5}" style="fill:var(--bg);font-weight:700;font-variant-numeric:lining-nums">${n}</text>` : '') + '</g>';
        }
    }
    NAMES.forEach((name, p) => o += `<text x="0" y="${y(p) + 5}" font-size="16" style="font-weight:700${stopped.has(p) ? ';fill:var(--bad)' : ''}">${name}</text>`);
    return `<svg viewBox="0 0 ${width} ${top + 3 * gap + 22}" role="group" aria-label="The units of four members on levels ${first} to ${last}. ${graph.order.length} units have a position">${o}${lines}${dots}</svg>`;
}
