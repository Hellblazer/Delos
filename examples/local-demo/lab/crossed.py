#!/usr/bin/env python3
"""
How many changes of the committee each write lived through, and how long it took: crossed.py RECORDS...
Each of RECORDS is the directory of one run, with one directory per member as for figures.py. Needs writes.csv, samples.csv and
log.txt of each. The first 10 s of the writes are left out, in which the group gets up to speed, and the last 3.
"""
import bisect
import datetime
import pathlib
import re
import sys


def millis(line):
    return int(datetime.datetime.fromisoformat(line[:23]).replace(tzinfo=datetime.timezone.utc).timestamp() * 1000)


def at(values, share):
    return values[int(share * len(values))] if values else 0


for run in map(pathlib.Path, sys.argv[1:]):
    taken, slow = {}, {}
    for member in sorted(f.parent for f in run.glob('*/writes.csv')):
        phase = [int(s.split(',')[0]) for s in (member / 'samples.csv').read_text().splitlines() if ',write,' in s]
        changes = [millis(s) for s in (member / 'log.txt').read_text(errors='replace').splitlines()
                   if 'Reconfigured to view' in s and re.match(r'\d{4}-', s)]
        for line in (member / 'writes.csv').read_text().splitlines()[1:]:
            begun, ms, _ = line.split(',')
            begun, ms = int(begun), int(ms)
            if phase[0] + 10_000 <= begun <= phase[-1] - 3_000:
                crossed = bisect.bisect(changes, begun + ms) - bisect.bisect(changes, begun)
                taken.setdefault(min(crossed, 3), []).append(ms)
                slow.setdefault(member.name, []).append(ms)
    every = sorted(ms for each in taken.values() for ms in each)
    print(f"{run}: {len(every)} writes, ms p50 {at(every, .5)} p95 {at(every, .95)} p99 {at(every, .99)} "
          f"p99.9 {at(every, .999)} max {every[-1] if every else 0}")
    for crossed, each in sorted(taken.items()):
        each.sort()
        print(f"    {crossed}{' or more' if crossed == 3 else ''} changes: {100 * len(each) / len(every):.2f}% of the writes, "
              f"p50 {at(each, .5)} max {each[-1]}")
    print('    p50 and p99 by member: '
          + ', '.join(f"{name} {at(sorted(each), .5)}/{at(sorted(each), .99)}" for name, each in slow.items()))
