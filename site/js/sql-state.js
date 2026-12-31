// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The statements, for the reader to select.
import './panel.js';
import {resultsFigure, STATEMENTS} from './statements.js';

const $ = id => document.getElementById(id);
function show(i) {
    $('results').innerHTML = resultsFigure(STATEMENTS[i]);
    $('said').textContent = STATEMENTS[i].text;
    [...$('names').children].forEach((b, n) => {
        b.className = n === i ? 'in' : '';
        b.setAttribute('aria-pressed', n === i);
    });
}
$('names').replaceChildren(...STATEMENTS.map(({label}, i) => {
    const b = document.createElement('button');
    b.type = 'button';
    b.textContent = label;
    b.addEventListener('click', () => show(i));
    return b;
}));
show(1);
document.documentElement.classList.add('live');
