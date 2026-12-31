// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The modules, what each is for by itself, and which others it builds on (compile scope of its pom.xml, helpers left
// out). check/parts.mjs compares `needs` with the poms.
export const PARTS = [
    {name: 'cryptography', col: 0, row: 1, needs: [], does: ['Self-describing digests,', 'keys and signatures']},
    {name: 'stereotomy', col: 1, row: 1, needs: ['cryptography'], does: ['Identifiers with a', 'verifiable key history', '(KERI)']},
    {name: 'memberships', col: 2, row: 1, needs: ['stereotomy'], does: ['Membership context,', 'rings, gossip and', 'message routing']},
    {name: 'thoth', col: 3, row: 0, needs: ['stereotomy', 'memberships'], does: ['Replicated store for', 'key histories', '(DHT)']},
    {name: 'gorgoneion', col: 3, row: 1, needs: ['memberships'], does: ['Admission of new', 'members by a quorum of', 'endorsements']},
    {name: 'fireflies', col: 4, row: 1, needs: ['memberships', 'gorgoneion'], does: ['Group membership and', 'failure detection']},
    {name: 'ethereal', col: 3, row: 2, needs: ['memberships'], does: ['Leaderless Byzantine', 'consensus on a total', 'order']},
    {name: 'choam', col: 4, row: 2, needs: ['memberships', 'ethereal', 'tron'], does: ['Replicated state', 'machine on a chain of', 'certified blocks']},
    {name: 'sql-state', col: 5, row: 2, needs: ['choam'], does: ['Replicated SQL', 'database']},
    {name: 'tron', col: 3, row: 3, needs: [], does: ['Finite state machines', 'defined with Java enums']},
    {name: 'delphinius', col: 5, row: 3, needs: [], does: ['Relationship-based', 'access control', '(Zanzibar model)']},
];

/** All the parts that come along with one, itself included */
export function closure(name, seen = new Set()) {
    if (!seen.has(name)) {
        seen.add(name);
        PARTS.find(p => p.name === name).needs.forEach(n => closure(n, seen));
    }
    return seen;
}

const X = [6, 196, 386, 596, 786, 976], Y = [24, 152, 280, 408];
const PAGES = {memberships: 'rings.html', stereotomy: 'stereotomy.html', fireflies: 'fireflies.html', thoth: 'thoth.html', gorgoneion: 'gorgoneion.html', ethereal: 'ethereal.html', choam: 'choam.html', 'sql-state': 'sql-state.html', delphinius: 'delphinius.html'};
const href = name => PAGES[name] ?? `https://github.com/Hellblazer/Delos/blob/main/${name}/README.md`;
const at = name => {
    const p = PARTS.find(q => q.name === name);
    return [X[p.col], Y[p.row]];
};

// The lines drawn. Where a module is needed by way of another, its own line is left out
const EDGES = [['cryptography', 'stereotomy'], ['stereotomy', 'memberships'], ['memberships', 'thoth'], ['memberships', 'gorgoneion'],
    ['gorgoneion', 'fireflies'], ['memberships', 'ethereal'], ['ethereal', 'choam'], ['choam', 'sql-state'], ['tron', 'choam']];

export function partsFigure() {
    const line = ([from, to]) => {
        const [x, y] = at(from), [u, v] = at(to), bend = u - 32;
        return `<path data-from="${from}" data-to="${to}" class="k" shape-rendering="crispEdges" d="M${x} ${y}${v === y ? '' : `H${bend}V${v}`}H${u}"></path>`;
    };
    const part = ({name, col, row, does}) => `<g data-part="${name}"><circle cx="${X[col]}" cy="${Y[row]}" r="5" style="fill:var(--ink)"></circle>`
        + `<a href="${href(name)}"><text x="${X[col] - 5}" y="${Y[row] + 27}" font-size="18" style="font-weight:700">${name}</text></a>`
        + does.map((t, i) => `<text x="${X[col] - 5}" y="${Y[row] + 46 + 17 * i}" font-size="15" class="two">${t}</text>`).join('') + '</g>';
    return `<svg class="parts" viewBox="0 0 1160 480" role="img" aria-label="Dependencies between the modules">${EDGES.map(line).join('')}${PARTS.map(part).join('')}</svg>`;
}

/** The same as a list, for a narrow screen */
export function partsList() {
    return '<dl>' + PARTS.map(({name, does}) => {
        const needs = [...closure(name)].filter(n => n !== name);
        const order = PARTS.map(p => p.name).filter(n => needs.includes(n));
        return `<dt><a href="${href(name)}">${name}</a></dt><dd>${does.join(' ')}.<br><span class="mod">${order.length ? 'depends on ' + order.join(', ') : 'no dependencies in this list'}</span></dd>`;
    }).join('') + '</dl>';
}
