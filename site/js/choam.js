// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The chain, for the reader to extend.
import {change, GROUP, newChain, signers, submit, toggle, works} from './chain.js';
import {chainFigure} from './chain-figure.js';
import './panel.js';

const $ = id => document.getElementById(id);
let chain, width = 0, said, no;
const list = ms => ms.map(m => m.name).join(', ').replace(/, (\w+)$/, ' and $1');
const lacking = () => `${signers(chain).length ? `Only ${signers(chain).length}` : 'None'} of the 4 committee members ${signers(chain).length === 1 ? 'is' : 'are'} running, and 3 are required. No blocks can be created until one of the others restarts.`;

function draw() {
    $('chain').innerHTML = chainFigure(chain, width);
    $('names').replaceChildren(...GROUP.map(m => {
        const b = document.createElement('button'), down = chain.stopped.has(m);
        b.type = 'button';
        b.textContent = b.dataset.name = m.name;
        b.className = down ? 'out' : chain.committee.includes(m) ? 'in' : '';
        b.setAttribute('aria-pressed', down);
        b.setAttribute('aria-label', `Stop ${m.name}${chain.committee.includes(m) ? ', in the committee' : ''}`);
        return b;
    }));
    $('said').textContent = said;
}
function tell(text, bad = false) {
    said = text;
    no = bad;
    draw();
}
function click(e) {
    const m = GROUP.find(x => x.name === e.target.dataset.name);
    if (!m) return;
    const button = e.target.tagName === 'BUTTON', seat = chain.committee.includes(m);
    toggle(chain, m);
    if (!chain.stopped.has(m)) tell(`${m.name} is running again and has obtained the missing blocks from other members.`);
    else if (!works(chain)) tell(lacking(), true);
    else tell(`${m.name} is stopped. ${seat ? 'The other three committee members can continue.' : `${m.name} is not in the committee, so the chain is not affected.`}`);
    if (button) $('names').querySelector(`[data-name="${m.name}"]`)?.focus();
}
$('names').addEventListener('click', click);
$('chain').addEventListener('click', click);
$('submit').addEventListener('click', () => submit(chain) ? tell(`Block ${chain.blocks.length - 1} contains the transaction. ${list(signers(chain))} have signed it, and all running members execute it.`) : tell(lacking(), true));
$('change').addEventListener('click', () => {
    if (!works(chain)) return tell(lacking(), true);
    if (!change(chain)) return tell('Too few members are running to form a committee of four.', true);
    tell(`${list(chain.committee)} are the new committee. The block before was signed by the previous committee and contains the keys of the new one.`);
});
const reset = () => {
    chain = newChain();
    submit(chain);
    submit(chain);
    change(chain);
    submit(chain);
    said = `${list(chain.committee)} are the current committee.`;
    no = false;
};
$('again').addEventListener('click', () => { reset(); draw(); });
reset();
new ResizeObserver(([{contentRect}]) => {
    const w = Math.min(900, Math.round(contentRect.width));
    if (w && w !== width) { width = w; draw(); }
}).observe($('chain'));
document.documentElement.classList.add('live');
