// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Access through groups and folders, after AbstractOracle.check. check/AccessVectors.java and check/access.mjs compare the two.

/** All nodes that lead from a node, with the node each was reached from */
function above(node, mappings) {
    const from = new Map([[node, null]]);
    for (const n of from.keys()) for (const [a, b] of mappings) if (a === n && !from.has(b)) from.set(b, n);
    return from;
}
const walk = (from, node) => node === null || node === undefined ? [] : [...walk(from, from.get(node)), node];

/**
 * Whether the subject may access the object: a subject that it belongs to is granted an object that the other belongs to.
 * subjects, objects: pairs of a member and what it belongs to. grants: pairs of a subject and an object.
 * Returns the nodes on the way, or null
 */
export function check({subjects, objects, grants}, subject, object) {
    const holders = above(subject, subjects), things = above(object, objects);
    const grant = grants.find(([s, o]) => holders.has(s) && things.has(o));
    return grant ? [...walk(holders, grant[0]), ...walk(things, grant[1]).reverse()] : null;
}
