#!/usr/bin/env python3
"""
Whether slow writes go with a member having a seat in the committee, and whether they come together: seated.py MS RECORDS...
A write is slow if it took more than MS. Each of RECORDS is the directory of one run, as for figures.py. Needs writes.csv,
samples.csv, blocks.csv and log.txt of each member, and clocks that agree to some 20 ms. Leaves out the same writes as crossed.py.
"""
import bisect
import collections
import datetime
import pathlib
import re
import sys


def millis(line):
    return int(datetime.datetime.fromisoformat(line[:23]).replace(tzinfo=datetime.timezone.utc).timestamp() * 1000)


def share(part, whole):
    return f"{100 * part / whole:.2f}%" if whole else '-'


limit = int(sys.argv[1])
for run in map(pathlib.Path, sys.argv[2:]):
    members = sorted(f.parent for f in run.glob('*/writes.csv'))
    logs = {m.name: (m / 'log.txt').read_text(errors='replace') for m in members}
    names = {collections.Counter(re.findall(r' on: \[([0-9a-f]{12})\]', log)).most_common(1)[0][0]: n for n, log in logs.items()}
    writes = []  # when begun, ms, seats then, changes lived through, by whom
    terms = []
    for m in members:
        phase = [int(s.split(',')[0]) for s in (m / 'samples.csv').read_text().splitlines() if ',write,' in s]
        changes = [(millis(s), frozenset(names.get(i, i) for i in re.findall(r'id: \[([0-9a-f]{12})\]', s)))
                   for s in logs[m.name].splitlines() if 'Reconfigured to view' in s and re.match(r'\d{4}-', s)]
        times = [t for t, _ in changes]
        first, last = phase[0] + 10_000, phase[-1] - 3_000
        if m == members[0]:
            terms = sorted(b - a for a, b in zip(times, times[1:]) if first <= a <= last)
        for line in (m / 'writes.csv').read_text().splitlines()[1:]:
            begun, ms, _ = line.split(',')
            begun, ms = int(begun), int(ms)
            i = bisect.bisect(times, begun)
            if first <= begun <= last and i:
                writes.append((begun, ms, changes[i - 1][1], bisect.bisect(times, begun + ms) - i, m.name))
    slow = [w for w in writes if w[1] > limit]
    print(f"{run}: {len(slow)} of {len(writes)} writes took over {limit} ms, {share(len(slow), len(writes))}; "
          f"{len(terms)} terms, p50 {terms[len(terms) // 2]} p95 {terms[int(.95 * len(terms))]} longest {terms[-1]} ms")
    print('    of these by changes lived through:', dict(sorted(collections.Counter(w[3] for w in slow).items())),
          'by sender:', dict(sorted(collections.Counter(w[4] for w in slow).items())))
    print('    share of slow ones, begun while a member had a seat / had none: ' + ', '.join(
        f"{n} {share(sum(n in w[2] for w in slow), sum(n in w[2] for w in writes))} / "
        f"{share(sum(n not in w[2] for w in slow), sum(n not in w[2] for w in writes))}" for n in sorted(names.values())))
    ends = collections.Counter((w[0] + w[1]) // 1000 for w in slow)
    print(f"    they ended in {len(ends)} different seconds, half of them in "
          f"{next((i + 1 for i in range(len(ends)) if sum(c for _, c in ends.most_common(i + 1)) * 2 >= len(slow)), 0)}")
    first, late = {}, {}
    applied = {m.name: {int(h): int(a) for a, h, _ in (s.split(',') for s in (m / 'blocks.csv').read_text().splitlines()[1:])}
               for m in members}
    for blocks in applied.values():
        for height, when in blocks.items():
            first[height] = min(when, first.get(height, when))
    for n, blocks in applied.items():
        behind = sorted(a - first[h] for h, a in blocks.items() if writes and writes[0][0] <= a <= writes[-1][0])
        late[n] = f"{behind[len(behind) // 2]}/{behind[int(.99 * len(behind))]}/{behind[-1]}" if behind else '-'
    print('    ms behind the first member to have a block, p50/p99/longest: ' + ', '.join(f"{n} {b}" for n, b in late.items()))
