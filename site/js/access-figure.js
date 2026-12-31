// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Draws subjects, groups and objects, and the way of one answer.
import {check} from './access.js';

export const PEOPLE = ['Dan', 'Ada', 'Ben', 'Cleo'], DOCUMENTS = ['report', 'draft', 'budget'];
/** kind: s for a subject in a group, o for an object in a folder, g for a grant */
export const LINKS = [['s', 'Ada', 'editors'], ['s', 'Ben', 'editors'], ['s', 'editors', 'staff'], ['s', 'Cleo', 'staff'],
    ['o', 'report', 'plans'], ['o', 'draft', 'plans'], ['g', 'editors', 'plans'], ['g', 'staff', 'budget'], ['g', 'Dan', 'report']];
export const newRights = () => ({off: new Set(), who: 'Ada', what: 'report'});
export function answer({off, who, what}) {
    const of = kind => LINKS.filter((l, i) => l[0] === kind && !off.has(i)).map(l => l.slice(1));
    return check({subjects: of('s'), objects: of('o'), grants: of('g')}, who, what);
}
const ROW = {Dan: 0, Ada: 1.2, Ben: 2.2, Cleo: 3.8, editors: 1.6, staff: 3.8, plans: 1.6, report: 0, draft: 2.4, budget: 3.8};

export function accessFigure(state, width) {
    const narrow = width < 640, col = narrow ? [0, 88, 188, 296] : [0, 190, 420, 640], size = narrow ? 16 : 18, step = narrow ? 58 : 54;
    const column = n => PEOPLE.includes(n) ? 0 : DOCUMENTS.includes(n) ? 3 : n === 'plans' ? 2 : 1;
    const x = n => col[column(n)], y = n => 52 + ROW[n] * step, wide = n => n.length * size * .5 + 6;
    const way = answer(state) ?? [], on = (a, b) => way.some((n, i) => (n === a && way[i + 1] === b) || (n === b && way[i + 1] === a));
    let o = ['People', 'Groups', narrow ? 'Folder' : 'Folders', narrow ? 'Files' : 'Documents'].map((t, i) => `<text x="${col[i]}" y="14" font-size="15" class="two" style="font-style:italic">${t}</text>`).join('');
    LINKS.forEach(([kind, a, b], i) => {
        const [l, r] = kind === 'o' ? [b, a] : [a, b], off = state.off.has(i), up = a === 'editors' && b === 'staff';
        const d = up ? `M${x(a) + 12} ${y(a) + 10}V${y(b) - 20}` : `M${x(l) + wide(l)} ${y(l) - 5}L${x(r) - 7} ${y(r) - 5}`;
        const colour = off ? 'var(--ink2)' : on(a, b) ? 'var(--com)' : kind === 'g' ? 'var(--ink)' : 'var(--line)';
        o += `<path d="${d}" style="fill:none;stroke:${colour};stroke-width:${kind === 'g' ? 3 : 1.4}${off ? ';stroke-dasharray:2 7' : ''}"/>`
            + `<path d="${d}" class="pt" data-link="${i}" style="fill:none;stroke:transparent;stroke-width:22"/>`;
    });
    for (const n of Object.keys(ROW)) {
        const asked = n === state.who || n === state.what, pick = column(n) === 0 || column(n) === 3;
        o += `<text x="${x(n)}" y="${y(n)}" font-size="${size}"${pick ? ` class="pt" data-node="${n}"` : ''} style="font-weight:${asked ? 700 : 400}${way.includes(n) ? ';fill:var(--com)' : ''}${asked ? ';text-decoration:underline' : ''}">${n}</text>`;
    }
    return `<svg viewBox="0 0 ${width} ${Math.round(52 + 3.8 * step + 14)}" role="img" aria-label="People, groups, folders and documents, and the rights between them">${o}</svg>`;
}
