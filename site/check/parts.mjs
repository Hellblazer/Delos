// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Compares what the figure of the parts says a module needs with the poms.
//   node check/parts.mjs ../
import {readFileSync} from 'node:fs';
import {PARTS, closure} from '../js/parts-figure.js';

const root = process.argv[2] ?? '..', names = new Set(PARTS.map(p => p.name)), seen = new Map();
function brings(module) {
    if (!seen.has(module)) {
        const all = new Set();
        seen.set(module, all);
        const pom = readFileSync(`${root}/${module}/pom.xml`, 'utf8').replace(/<!--[^]*?-->/g, '').replace(/<(dependencyManagement|build|profiles)>[^]*?<\/\1>/g, '');
        for (const [, d] of pom.matchAll(/<dependency>([^]*?)<\/dependency>/g)) {
            if (!/hellblazer|project\.groupId/.test(d) || /<scope>test/.test(d)) continue;
            const a = d.match(/<artifactId>(.*?)</)[1];
            all.add(a);
            brings(a).forEach(b => all.add(b));
        }
    }
    return seen.get(module);
}
let bad = 0;
for (const {name} of PARTS) {
    const pom = [...brings(name)].filter(n => names.has(n) && n !== name).sort().join(), here = [...closure(name)].filter(n => n !== name).sort().join();
    if (pom !== here) bad++, console.log(`${name}: pom ${pom}, figure ${here}`);
}
console.log(`${PARTS.length} modules, ${bad} differ`);
process.exit(bad ? 1 : 0);
