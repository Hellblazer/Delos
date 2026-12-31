// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// What a member needs to continue a chain, after MissedBlocks, OldBlocks and Bootstrapper of CHOAM.
export const HEAD = 26, CHECKPOINTS = [8, 16, 24];
/** The last block of a view has the keys of the next committee. All members keep these blocks */
export const CHANGES = [3, 7, 11, 15, 19, 23];
/** The members keep the blocks from their last checkpoint but one */
export const KEPT = CHECKPOINTS.at(-2);
export const keeps = b => b >= KEPT || b === 0 || CHANGES.includes(b);

/** last: the last block that the member has, or null if it has no files */
export function recover(last) {
    if (last === null) {
        const from = CHECKPOINTS.at(-1);
        return {way: 'checkpoint', state: from, gets: b => b >= from, checks: b => b === 0 || CHANGES.includes(b)};
    }
    let missing = last + 1;
    while (missing <= HEAD && keeps(missing)) missing++;
    if (missing <= HEAD) return {way: 'stuck', missing, gets: b => b > last && b < missing, checks: () => false};
    return {way: 'blocks', gets: b => b > last, checks: () => false};
}

export function recoveryFigure(last, width) {
    const narrow = width < 640, left = narrow ? 0 : 172, col = (width - left) / (HEAD + 1), top = narrow ? 42 : 30, gap = narrow ? 56 : 40, h = 18;
    const x = b => +(left + col * b + 1).toFixed(1), w = +(col - 2.5).toFixed(1), r = recover(last);
    const box = (b, row, style) => `<rect x="${x(b)}" y="${top + row * gap}" width="${w}" height="${h}" rx="1.5" style="${style}"/>`;
    const label = (t, row) => `<text x="0" y="${narrow ? top + row * gap - 8 : top + row * gap + 14}" font-size="16">${t}</text>`;
    let o = '';
    for (const b of CHECKPOINTS) o += `<line x1="${x(b) - 1}" x2="${x(b) - 1}" y1="${narrow ? 18 : 16}" y2="${top + 2 * gap + h + 6}" class="s"/>`
        + `<text x="${x(b) + 3}" y="${narrow ? 12 : 14}" font-size="${narrow ? 13.5 : 14.5}" class="two">${b === CHECKPOINTS[0] && !narrow ? 'checkpoint ' : ''}${b}</text>`;
    o += label('Other members', 0) + label('This member', 1) + label('Obtained', 2);
    for (let b = 0; b <= HEAD; b++) {
        o += box(b, 0, keeps(b) ? 'fill:var(--ink)' : 'fill:none;stroke:var(--hair)');
        o += box(b, 1, last !== null && b <= last ? 'fill:var(--ink)' : 'fill:none;stroke:var(--hair)');
        o += box(b, 2, b === r.missing ? 'fill:none;stroke:var(--bad);stroke-width:2.5' : r.gets(b) ? 'fill:var(--ink)' : r.checks(b) ? 'fill:var(--key)' : 'fill:none;stroke:var(--hair)');
        if (b === r.state) o += `<path d="M${x(b)} ${top + 2 * gap + h + 5}h${w}" style="stroke:var(--write);stroke-width:4"/>`;
    }
    const under = (x, text, colour, anchor) => o += `<text x="${x}" y="${top + 2 * gap + h + 24}" text-anchor="${anchor}" font-size="14.5" style="fill:var(--${colour})">${text}</text>`;
    if (r.way === 'checkpoint') {
        under(left, 'keys of the committees', 'key', 'start');
        under(width, 'state, then blocks', 'write', 'end');
    } else if (r.missing) under(x(r.missing) + w / 2, 'missing', 'bad', 'middle');
    return `<svg viewBox="0 0 ${width} ${top + 2 * gap + h + 32}" role="img" aria-label="The blocks that the other members keep, those that this member has, and those that it obtains">${o}</svg>`;
}
