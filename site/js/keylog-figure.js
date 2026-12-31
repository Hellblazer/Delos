// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Draws the key log: an entry a line, a bar for each key while it counts, and the link from its digest to the key itself.
const ROW = 46, SHOWN = 7;
const NAMES = {inception: 'inception', rotation: 'rotation', interaction: 'interaction'};

export function keylogFigure(log, width) {
    const narrow = width < 600, n = log.entries.length;
    // what the last rotation has removed stands before it
    const rows = log.entries.map((e, i) => ({...e, i}));
    rows.splice(n - 1, 0, ...log.removed.map((e, j) => ({...e, i: n - 1 + j, gone: true})));
    const skip = Math.max(0, rows.length - SHOWN), shown = rows.slice(skip), top = skip ? 40 : 18;
    const y = r => top + ROW * shown.indexOf(r) + 6, height = Math.max(4, shown.length) * ROW + top;
    const X = narrow ? {bar: 6, dot: 26, what: 42, by: 42, link: width - 14} : {bar: 6, dot: 34, what: 56, by: 300, link: 640};
    let s = '';
    if (skip) s += `<text x="${X.what}" y="18" font-size="15" class="two">${skip} earlier events</text>`;
    // the keys: from the entry that shows one to the next that does
    const establishing = log.entries.map((e, i) => ({...e, i})).filter(e => e.kind !== 'interaction');
    establishing.forEach((e, k) => {
        const from = shown.find(r => !r.gone && r.i >= e.i && r.i < (establishing[k + 1]?.i ?? n));
        if (!from) return;
        const next = establishing[k + 1], till = next ? y(shown.find(r => !r.gone && r.i === next.i)) - 14 : top + ROW * shown.length - 12;
        s += `<line x1="${X.bar}" x2="${X.bar}" y1="${y(from) - 8}" y2="${till}" stroke-width="5" style="stroke:var(--key)"${next ? ' stroke-opacity=".3"' : ''}></line>`;
    });
    shown.forEach((r, at) => {
        const v = y(r), ink = r.thief ? 'fill:var(--bad)' : '', strike = r.gone ? ';text-decoration:line-through' : '';
        if (at < shown.length - 1) s += `<line x1="${X.dot}" x2="${X.dot}" y1="${v}" y2="${v + ROW}" class="s"></line>`;
        s += r.kind === 'interaction' ? `<circle cx="${X.dot}" cy="${v}" r="4" style="fill:var(--bg);stroke:${r.thief ? 'var(--bad)' : 'var(--ink)'};stroke-width:1.5"></circle>`
            : `<circle cx="${X.dot}" cy="${v}" r="5" style="fill:var(--key)"></circle>`;
        s += `<text x="${X.what}" y="${v + 5}" font-size="17" style="${ink}${strike}"><tspan style="font-weight:700">${r.i}</tspan>  ${NAMES[r.kind]}${r.thief ? ' (attacker)' : ''}</text>`;
        const signed = `signed with key ${r.key}`, next = r.kind === 'interaction' ? '' : `, contains the digest of key ${r.key + 1}`;
        s += `<text x="${X.by}" y="${v + (narrow ? 22 : 5)}" font-size="${narrow ? 14 : 16}" class="two">${signed}${next}</text>`;
    });
    // from the digest of a key to the entry that shows it
    establishing.forEach((e, k) => {
        const a = shown.find(r => !r.gone && r.i === e.i), next = establishing[k + 1];
        if (!a) return;
        const x = X.link - (narrow ? 24 : 0), v = y(a);
        if (next) {
            const w = y(shown.find(r => !r.gone && r.i === next.i));
            s += `<path d="M${x} ${v}h10a6 6 0 0 1 6 6V${w - 12}a6 6 0 0 1 -6 6h-10" class="g" style="stroke-width:1.5"></path>`;
            if (!narrow) s += `<text x="${X.link + 26}" y="${(v + w) / 2 + 2}" font-size="15" style="fill:var(--key)">key ${e.key + 1} matches</text>`;
        } else s += `<path d="M${x} ${v}h10a6 6 0 0 1 6 6v10" class="g" stroke-dasharray="2 3" style="stroke-width:1.5"></path>`
            + (narrow ? '' : `<text x="${X.link + 26}" y="${v + 12}" font-size="15" class="two">key ${e.key + 1}, not yet published</text>`);
    });
    return `<svg viewBox="0 0 ${width} ${height}" role="img" aria-label="A key log of ${n} events">${s}</svg>`;
}
