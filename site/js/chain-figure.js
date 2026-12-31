// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Draws a chain: a column for each block, a row for each member.
import {GROUP} from './chain.js';

const f = n => +n.toFixed(1), LABEL = {genesis: 'genesis', next: 'select', data: 'data', change: 'change'};
export function chainFigure(chain, width) {
    const narrow = width < 640, most = narrow ? 6 : 12, left = narrow ? 52 : 74, col = (width - left) / most, top = 74, row = narrow ? 25 : 24;
    const blocks = chain.blocks.slice(-most), x = i => f(left + col * (i + .5)), y = i => top + i * row;
    const view = b => b.committee, end = y(GROUP.length - 1) + 16;
    let o = '';
    blocks.forEach((b, i) => {
        const w = Math.min(col - 10, 46);
        if (i || b.height) o += `<line x1="${f(i ? x(i - 1) + w / 2 : left)}" x2="${f(x(i) - w / 2)}" y1="20" y2="20" class="k"/>`;
        o += `<rect x="${f(x(i) - w / 2)}" y="6" width="${f(w)}" height="28" rx="2" style="fill:${b.kind === 'change' ? 'var(--com)' : 'var(--bg)'};stroke:var(--${b.kind === 'change' ? 'com' : b.kind === 'data' ? 'write' : 'ink'});stroke-width:1.5"/>`
            + `<text x="${x(i)}" y="25" text-anchor="middle" font-size="15" style="font-variant-numeric:lining-nums${b.kind === 'change' ? ';fill:var(--bg)' : ''}">${b.height}</text>`
            + `<text x="${x(i)}" y="50" text-anchor="middle" font-size="${narrow ? 13.5 : 14.5}" class="two">${LABEL[b.kind]}</text>`;
        GROUP.forEach((m, r) => {
            const seat = b.committee.includes(m);
            o += b.signed.has(m) ? `<circle cx="${x(i)}" cy="${y(r)}" r="7" style="fill:var(--com)"/>`
                : b.have.has(m) ? `<circle cx="${x(i)}" cy="${y(r)}" r="2.8" style="fill:var(--ink)"/>` : '';
            if (seat && !b.signed.has(m)) o += `<circle cx="${x(i)}" cy="${y(r)}" r="7" style="fill:none;stroke:var(--bad);stroke-width:1.6"/>`;
        });
        if (i && view(blocks[i - 1]) !== view(b)) o += `<line x1="${f(x(i) - col / 2)}" x2="${f(x(i) - col / 2)}" y1="58" y2="${end}" class="s"/>`;
    });
    GROUP.forEach((m, r) => {
        const seat = chain.committee.includes(m), down = chain.stopped.has(m);
        o += `<text x="0" y="${y(r) + 5}" font-size="16" class="pt" data-name="${m.name}" style="font-weight:${seat ? 700 : 400};fill:var(--${down ? 'bad' : seat ? 'com' : 'ink'})">${m.name}</text>`;
    });
    return `<svg viewBox="0 0 ${width} ${end}" role="img" aria-label="The last ${blocks.length} blocks of the chain and the members that signed them. The committee is ${chain.committee.map(m => m.name).join(', ')}">${o}</svg>`;
}
