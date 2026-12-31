// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Draws an exchange of messages: a column for each member, a row for each message.

const f = n => +n.toFixed(1);
/**
 * lanes: {name, down, tone, act}. rows: {label, arrows: [from, to], marks: [lane, 'dot' | 'box' | 'miss'], tone, bad}.
 * Members with act can be clicked
 */
export function exchangeFigure({lanes, rows, label, atLeast = 0}, width) {
    const narrow = width < 640, left = narrow ? 24 : 330, gap = narrow ? 58 : 34, top = 44, tip = 'tip-x';
    const w = width - left - (narrow ? 24 : 40), x = i => f(left + (lanes.length > 1 ? w * i / (lanes.length - 1) : 0)), at = r => top + (r + 1) * gap - (narrow ? 14 : 8);
    const end = top + Math.max(rows.length, atLeast) * gap + 4, col = l => l.down ? 'bad' : l.tone ?? 'ink2';
    let o = `<defs>${['ink', 'key', 'bad', 'write', 'com'].map(c => `<marker id="${tip}-${c}" viewBox="0 0 8 8" refX="7" refY="4" markerWidth="7" markerHeight="7" orient="auto"><path d="M0 .5L8 4L0 7.5z" style="fill:var(--${c})"/></marker>`).join('')}</defs>`;
    lanes.forEach((l, i) => {
        o += `<line x1="${x(i)}" x2="${x(i)}" y1="26" y2="${end}" class="s" ${l.down ? 'stroke-dasharray="2 4"' : ''}/>`
            + `<text x="${x(i)}" y="14" text-anchor="middle" font-size="15.5" ${l.act ? `class="pt" data-name="${l.name}"` : ''} style="fill:var(--${l.tone || l.down ? col(l) : 'ink'});font-weight:700">${l.name}</text>`;
    });
    rows.forEach((r, i) => {
        const y = at(i), c = r.tone ?? 'ink';
        o += narrow ? `<text x="0" y="${y - 12}" font-size="14.5" style="fill:var(--ink)${r.bad ? ';font-weight:700' : ''};paint-order:stroke;stroke:var(--bg);stroke-width:5">${r.label}</text>`
            : `<text x="0" y="${y + 5}" font-size="16" ${r.bad ? 'style="font-weight:700"' : ''}>${r.label}</text>`;
        const far = {};
        for (const [a, b] of r.arrows ?? []) (far[a + (b > a ? '>' : '<')] ??= [a]).push(b);
        for (const [a, ...to] of Object.values(far)) {
            const right = to[0] > a, last = right ? Math.max(...to) : Math.min(...to);
            o += `<line x1="${x(a)}" x2="${f(x(last) - (right ? 6 : -6))}" y1="${y}" y2="${y}" style="stroke:var(--${c});stroke-width:1.3" ${r.marks?.length ? '' : `marker-end="url(#${tip}-${c})"`}/>`;
        }
        for (const [lane, kind] of r.marks ?? []) {
            const X = x(lane);
            o += kind === 'box' ? `<rect x="${X - 6}" y="${y - 6}" width="12" height="12" rx="1.5" style="fill:var(--${c})"/>`
                : kind === 'miss' ? `<circle cx="${X}" cy="${y}" r="5.5" style="fill:var(--bg);stroke:var(--bad);stroke-width:2"/>`
                : `<circle cx="${X}" cy="${y}" r="6" style="fill:var(--${c})"/>`;
        }
    });
    return `<svg viewBox="0 0 ${width} ${end + 6}" role="img" aria-label="${label}">${o}</svg>`;
}
