// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Results of check/SqlExample.java: each statement on four separate databases, and on four members of a chain.
export const STATEMENTS = [
    {label: '100 - 10', sql: 'insert into results values (1, 100 - 10)', separate: ['90'], group: '90',
        text: 'A calculation has the same result everywhere. Ordering the statements is sufficient here.'},
    {label: 'rand()', sql: 'insert into results values (2, rand())', separate: ['0.8105195217604277', '0.23613014994507386', '0.5100259270187807', '0.1478910200769501'],
        group: '0.3242071924718911', text: 'Each separate database has its own random numbers. In a group, the digest of the block determines them.'},
    {label: 'random_uuid()', sql: 'insert into results values (3, random_uuid())',
        separate: ['c6f04ce8-8832-4e91-9d27-1475dc0ebab8', '7dd2c8a4-93f1-4518-b9bd-481226d9e653', 'c529d944-3d15-4050-84e0-22f70fc62ca2', '5c4a0592-a101-427f-8b00-5bbafc2f2bfb'],
        group: 'abeedf5a-bea9-4f46-93cf-02b702ef7057', text: 'Generated identifiers are random numbers too, and are determined by the block.'},
    {label: 'current_timestamp', sql: 'insert into results values (4, current_timestamp)',
        separate: ['2026-12-31 01:01:45.381514', '2026-12-31 01:01:45.382405', '2026-12-31 01:01:45.382768', '2026-12-31 01:01:45.383131'],
        group: '1970-01-01 00:00:13.000001', text: 'Separate databases read the clock of their computer. In a group, the time is computed from the number of the block, so it is not the time of day.'},
    {label: 'memory_used()', sql: 'insert into results values (5, memory_used())', separate: ['53435', '54115', '53443', '53446'], group: null,
        text: 'The memory in use is different on every computer. By default, a group refuses the statement, on all members.'},
    {label: '20 million rows', sql: 'insert into results select 6, count(*) from system_range(1, 20000000) where mod(x, 7) = 0', separate: ['2857142'], group: null,
        text: 'The result is the same, but the statement could occupy all members for a long time. In a group, the work of a transaction is limited to ten million steps by default. All members count the same steps, so all stop at the same point.'}];
const NAMES = ['Ada', 'Ben', 'Cleo', 'Dan'];

export function resultsFigure({sql, separate, group}) {
    const cell = value => `<td${value === null ? ' class="no"' : ''}>${value ?? 'refused'}</td>`;
    const table = (head, value) => `<table><thead><tr><th colspan="2">${head}</th></tr></thead><tbody>`
        + NAMES.map((n, i) => `<tr><td>${n}</td>${cell(value(i))}</tr>`).join('') + '</tbody></table>';
    return `<pre><code>${sql}</code></pre><div class="pair">${table(`Separate H2 databases: ${separate.length > 1 ? 'four different results' : 'equal results'}`, i => separate[i] ?? separate[0])}`
        + `${table(`Members of a group: ${group === null ? 'refused by all' : 'equal results'}`, () => group)}</div>`;
}
