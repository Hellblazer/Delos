// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The members of the examples, the same on every page.
import {digestOf} from './selection.js';

export const CONTEXT = digestOf('delos');
export const MEMBERS = ('Ada Ben Cleo Dan Eve Finn Gus Hana Ivo June Kim Lea Max Nora Otto Pia Quin Rosa Sam Tess Uma Vic Wren '
    + 'Yara Zoe Abe Bea Cam Dot Eli Fay Gil Hope Ines Jack Kai Lou Moe Nell Ruth').split(' ')
    .map(name => ({name, id: digestOf(name)}));
