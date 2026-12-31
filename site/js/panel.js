// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// What the controls of all figures share. A press always gets an answer in the line below the controls, also when it
// can't change anything, and the line is marked for a moment, because its text can be the same as before.
const said = document.getElementById('said'), still = matchMedia('(prefers-reduced-motion:reduce)');

document.getElementById('try').addEventListener('click', e => {
    if (!e.target.closest('button,[data-name],[data-unit],[data-node],[data-link]')) return;
    said.animate({backgroundColor: [getComputedStyle(said).getPropertyValue('--hair'), 'transparent']}, {duration: still.matches ? 1200 : 900, easing: still.matches ? 'steps(1,end)' : 'ease-out'});
});

/** Mark a button that can't do anything yet. Not with the attribute disabled: the button has to say why, and keep the focus */
export const off = (button, is) => button.setAttribute('aria-disabled', !!is);
export const isOff = button => button.getAttribute('aria-disabled') === 'true';
