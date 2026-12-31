// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// A chain of blocks and the committees that sign them, after Producer, ViewAssembly and Committee of CHOAM.
import {bftSubset, digestOf, ringsOf} from './selection.js';
import {CONTEXT, MEMBERS} from './members.js';
import {quorum, RINGS} from './replicas.js';

export const GROUP = MEMBERS.slice(0, 10);
const committeeOf = (view, running) => bftSubset(CONTEXT, ringsOf(CONTEXT, running, RINGS), digestOf(`view ${view}`)).map(p => p.chosen).filter(Boolean);

/** The first block is signed by its founders, the first four members */
export function newChain() {
    const chain = {view: 1, stopped: new Set(), blocks: [], committee: GROUP.slice(0, 4), next: null};
    make(chain, 'genesis');
    choose(chain);
    return chain;
}
export const signers = chain => chain.committee.filter(m => !chain.stopped.has(m));
export const works = chain => signers(chain).length >= quorum(chain.committee.length);

function make(chain, kind) {
    chain.blocks.push({kind, height: chain.blocks.length, committee: chain.committee, signed: new Set(signers(chain)),
        have: new Set(GROUP.filter(m => !chain.stopped.has(m)))});
}
/** The committee selects the next one early in its view, and announces it in a block */
function choose(chain) {
    chain.next = committeeOf(chain.view + 1, GROUP.filter(m => !chain.stopped.has(m)));
    make(chain, 'next');
}
export function submit(chain) {
    if (works(chain)) make(chain, 'data');
    return works(chain);
}
/** The next committee takes over once a quorum of it has given its keys. If too few of it run, another is selected */
export function change(chain) {
    if (!works(chain)) return false;
    if (chain.next.filter(m => !chain.stopped.has(m)).length < quorum(chain.next.length)) choose(chain);
    if (chain.next.length < 4) return false;
    make(chain, 'change');
    chain.view++;
    chain.committee = chain.next;
    choose(chain);
    return true;
}
/** A member that runs again gets the blocks that it lacks from the others */
export function toggle(chain, member) {
    if (!chain.stopped.delete(member)) return void chain.stopped.add(member);
    chain.blocks.forEach(b => b.have.add(member));
}
