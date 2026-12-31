// Reads what SelectionVectors.java prints and compares it with js/selection.js.
import {readFileSync} from 'node:fs';
import {bftSubset, digestOf, ringsFor, ringsOf} from '../js/selection.js';

let n = 0, bad = 0, last = '', rings, members, context;
for (const line of readFileSync(process.argv[2] ?? 0, 'utf8').split('\n').filter(l => /^\d/.test(l))) {
    const [size, count, c, k, want] = line.split(' ');
    if (last !== size + ' ' + c) {
        last = size + ' ' + c;
        members = Array.from({length: +size}, (_, i) => ({i, id: digestOf('member ' + i)}));
        context = digestOf('context ' + c);
        rings = ringsOf(context, members, ringsFor(+size));
    }
    const key = k % 4 === 3 ? members[k % size].id : digestOf('key ' + k);
    const got = bftSubset(context, rings, key).filter(s => s.chosen).map(s => s.chosen.i).join(',');
    n++;
    if (rings.length !== +count || got !== want) { bad++; console.log('differs:', line, '|', rings.length, got); }
}
console.log(`${n} selections compared, ${bad} differ`);
process.exit(bad || !n ? 1 : 0);
