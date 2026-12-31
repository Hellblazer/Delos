// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Pointing at a part leaves only what comes along with it.
import {closure} from './parts-figure.js';

const svg = document.querySelector('svg.parts');
const show = name => {
    const keep = name && closure(name);
    svg.classList.toggle('on', !!name);
    svg.querySelectorAll('[data-part]').forEach(g => g.classList.toggle('in', !!keep && keep.has(g.dataset.part)));
    svg.querySelectorAll('[data-to]').forEach(l => l.classList.toggle('in', !!keep && keep.has(l.dataset.from) && keep.has(l.dataset.to)));
};
const part = e => e.target.closest('[data-part]')?.dataset.part;
svg.addEventListener('pointerover', e => show(part(e)));
svg.addEventListener('pointerleave', () => show());
svg.addEventListener('focusin', e => show(part(e)));
svg.addEventListener('focusout', () => show());
document.documentElement.classList.add('live');
