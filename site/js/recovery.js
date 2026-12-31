// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The recovery of a member, for the reader to select where it stopped.
import {HEAD, recover, recoveryFigure} from './recovery-figure.js';
import './panel.js';

const $ = id => document.getElementById(id);
let empty = false, width = 0;
const TEXT = {
    checkpoint: () => `The member has no blocks. It obtains the genesis block and the last block of each view and verifies with them the committees up to the current one. It then loads the state of checkpoint 24 and executes the blocks from there.`,
    blocks: last => last === HEAD ? 'The member has all blocks and continues immediately.' : `The member obtains ${HEAD - last === 1 ? `block ${HEAD}` : `blocks ${last + 1} to ${HEAD}`} and executes ${HEAD - last === 1 ? 'it' : 'them'}. It keeps its own state.`,
    stuck: last => `${recover(last).missing > last + 1 ? `The member obtains block ${last + 1}. ` : ''}Block ${recover(last).missing} is required next, but the other members have deleted it. The member reports this and does not continue. It has to be started again without its files.`,
};
function draw() {
    const last = empty ? null : +$('last').value;
    $('lastv').textContent = empty ? 'none' : last;
    $('recovery').innerHTML = recoveryFigure(last, width);
    $('said').textContent = TEXT[recover(last).way](last);
    $('empty').setAttribute('aria-pressed', empty);
    $('last').style.opacity = empty ? .4 : 1;
    $('last').setAttribute('aria-valuetext', empty ? 'none' : `block ${last}`);
}
$('last').addEventListener('input', () => { empty = false; draw(); });
$('empty').addEventListener('click', () => { empty = !empty; draw(); });
$('last').max = HEAD;
new ResizeObserver(([{contentRect}]) => {
    const w = Math.min(860, Math.round(contentRect.width));
    if (w && w !== width) { width = w; draw(); }
}).observe($('recovery'));
document.documentElement.classList.add('live');
