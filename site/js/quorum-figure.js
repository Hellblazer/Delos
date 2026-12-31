// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Sizes of quorums, after Context.toleranceLevel and Config.quorum, and a figure of two quorums that overlap least.
export const tolerance = n => Math.floor((n - 1) / 3);
export const quorumOf = n => n - tolerance(n);
/** Two groups of q of the n members with the fewest members in both. The faulty members are in both, if there is room */
export function overlap(n, q) {
    const f = tolerance(n), both = Math.max(0, 2 * q - n);
    return {f, both, correct: both - Math.min(both, f), safe: both > f, live: n - f >= q};
}

export function quorumFigure(n, q, width) {
    const narrow = width < 640, left = narrow ? 0 : 150, col = Math.min((width - left) / n, narrow ? 44 : 62), r = Math.min(col * .36, 13), top = narrow ? 44 : 26, gap = narrow ? 76 : 58;
    const {f, both} = overlap(n, q), x = i => +(left + col * (i + .5)).toFixed(1);
    const text = `paint-order:stroke;stroke:var(--bg);stroke-width:5`, faulty = i => i >= n - q && i < n - q + Math.min(f, both), inBoth = i => i >= n - q && i < q;
    let o = both ? `<rect x="${(left + col * (n - q)).toFixed(1)}" y="${narrow ? 24 : 4}" width="${(col * both).toFixed(1)}" height="${gap + (narrow ? 42 : 44)}" rx="4" style="fill:none;stroke:var(--line);stroke-dasharray:3 4"/>` : '';
    [['First quorum', i => i < q], ['Second quorum', i => i >= n - q]].forEach(([label, votes], row) => {
        const y = top + row * gap;
        o += `<text x="0" y="${narrow ? y - 24 : y + 6}" font-size="16" style="${text}">${label}</text>`;
        for (let i = 0; i < n; i++) o += `<circle cx="${x(i)}" cy="${y}" r="${r.toFixed(1)}" style="${votes(i) ? faulty(i) ? 'fill:var(--bg);stroke:var(--bad);stroke-width:2.5' : 'fill:var(--com)' : 'fill:none;stroke:var(--ink2);stroke-width:1'}"/>`;
    });
    const low = top + gap + (narrow ? 40 : 42), mid = Math.max(left + 50, Math.min(width - 50, left + col * n / 2)), k = Math.min(both, f);
    o += `<text x="${mid}" y="${low}" text-anchor="middle" font-size="14.5" class="two">${both ? `in both: ${both}` : 'none in both'}</text>`;
    if (k) o += `<text x="${mid}" y="${low + 18}" text-anchor="middle" font-size="14.5" style="fill:var(--bad)">${k} can be faulty</text>`;
    return `<svg viewBox="0 0 ${width} ${low + 24}" role="img" aria-label="Two groups of ${q} of ${n} members. ${both} members are in both, of which ${Math.min(both, f)} may be faulty">${o}</svg>`;
}
