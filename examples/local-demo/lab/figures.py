#!/usr/bin/env python3
"""Figures of a run of LabNode: figures.py <directory with one directory of records for each member> [-v]"""
import csv
import datetime
import pathlib
import re
import sys


def rows(path):
    with open(path) as f:
        return list(csv.DictReader(f))


def at(values, share):
    values = sorted(values)
    return values[min(len(values) - 1, int(share * len(values)))] if values else float('nan')


def counted(nodes):
    """What each phase counted, on average for a member. Bytes are those sent, in the messages alone, without gRPC and TLS"""
    phases = {'write': [], 'rest': []}
    for node in nodes:
        if (node / 'counters.csv').exists():
            at, totals = {}, {}
            for r in rows(node / 'counters.csv'):
                at[r['phase']] = int(r['at'])
                total = totals.setdefault(r['phase'], {}).setdefault(r['name'].split('.', 1)[-1] if '.ff.' in r['name']
                                                                      else r['name'], [0, 0])
                total[0] += int(r['count'])
                total[1] += int(r['sum'])
            for before, phase in (('warmup', 'write'), ('write', 'rest')):
                if phase in at and before in at and at[phase] > at[before]:
                    seconds = (at[phase] - at[before]) / 1000
                    phases[phase].append((seconds, {n: [v - w for v, w in zip(t, totals[before].get(n, [0, 0]))]
                                                    for n, t in totals[phase].items()}))
    for phase, members in phases.items():
        if not members:
            continue

        def total(name, which=0):
            return sum(m.get(name, [0, 0])[which] for _, m in members)

        def rate(*names, which=1):
            return sum(m.get(n, [0, 0])[which] / s for s, m in members for n in names) / len(members)

        same, differs = total('ff.gossip.compared.same'), total('ff.gossip.compared.differs')
        got, twice = total('beg.message.age'), total('beg.dedup.count')
        print(f"{phase}, a member: membership digests alike {same} of {same + differs}, blocks that came again {twice} of {got}")
        print('    KB/s out: '
              + ', '.join(f"{title} {rate(*names) / 1000:.1f}" for title, names in (
                  ('membership', ['ff.gossip.outbound.bytes', 'ff.gossip.reply.outbound.bytes', 'ff.update.outbound.bytes']),
                  ('blocks, filters in the request', ['beg.gossip.outbound.bytes']),
                  ('blocks, filter and blocks in the reply', ['beg.gossip.reply.outbound.bytes']),
                  ('blocks in the update', ['beg.update.outbound.bytes']),
                  ('consensus gossip', ['ethereal.gossip.outbound.bytes', 'ethereal.gossip.reply.bytes']),
                  ('consensus units and votes', ['ethereal.update.outbound.bytes'])))
              + f" | a second: block exchanges {rate('beg.gossip.outbound.bytes', which=0):.1f}, "
              + f"consensus sends {rate('ethereal.update.outbound.bytes', which=0):.1f}")


def changes(node, first):
    """When the node got or lost its seat, by its log: committees can change more often than the samples are taken"""
    found = []
    if not (node / 'log.txt').exists():
        return found
    for line in (node / 'log.txt').open(errors='replace'):
        said = re.match(r'(\S+ \S+) .*Reconfigured to view: \S+ committee: (\w+)', line)
        if said:
            at = datetime.datetime.fromisoformat(said[1]).replace(tzinfo=datetime.timezone.utc).timestamp() * 1000
            found.append((int(at), 'false' if said[2] == 'Client' else 'true'))
    # The log has the time of the zone of the machine
    off = round((first - found[0][0]) / 1_800_000) * 1_800_000 if found else 0
    return [(at + off, seat) for at, seat in found]


nodes = sorted(p for p in pathlib.Path(sys.argv[1]).iterdir() if (p / 'samples.csv').exists())
hashes, everything, wrong, rate, of_committee = {}, [], False, 0, []
by_seat = {'true': [], 'false': []}
print('phase write: ms of a write, longest ms without a block, share of the machine; cores and KB/s for each phase')
for node in nodes:
    samples = rows(node / 'samples.csv')
    phases = {}
    for s in samples:
        phases.setdefault(s['phase'], []).append(s)
    begin, end = (int(phases['write'][i]['at']) for i in (0, -1))
    writes = [w for w in rows(node / 'writes.csv') if begin <= int(w['submitted']) < end]
    good = [int(w['ms']) for w in writes if w['ok'] == 'true']
    everything += good
    rate += len(good) * 1000 / (end - begin)
    moves = changes(node, int(samples[0]['at']))
    of_committee += [sum(begin <= t < end for t, _ in moves)]
    # Whether the node had a seat, for the writes during which that did not change
    seats = moves or [(int(s['at']), s['seat']) for s in samples]
    for w in writes:
        if w['ok'] == 'true':
            start, stop = int(w['submitted']), int(w['submitted']) + int(w['ms'])
            before = [s for t, s in seats if t <= start]
            during = {s for t, s in seats if start <= t <= stop} | set(before[-1:])
            if before and len(during) == 1:
                by_seat[during.pop()].append(int(w['ms']))
    blocks = rows(node / 'blocks.csv')
    for b in blocks:
        if hashes.setdefault(b['height'], b['hash']) != b['hash']:
            wrong = True
    times = [begin] + [int(b['at']) for b in blocks if begin <= int(b['at']) < end] + [end]
    gap = max(b - a for a, b in zip(times, times[1:]))
    line = f"{node.name}: writes {len(good)} failed {len(writes) - len(good)} p50 {at(good, .5)} p95 {at(good, .95)} " \
           f"p99 {at(good, .99)} max {max(good, default=0)} | gap {gap}"
    for name, of in phases.items():
        if name == 'warmup' or len(of) < 2:
            continue
        a, b = of[0], of[-1]
        d = {k: int(b[k]) - int(a[k]) for k in ('at', 'process_cpu_ms', 'machine_busy', 'machine_steal', 'machine_total',
                                                'tx_bytes', 'lo_bytes')}
        line += f" | {name}: cores {d['process_cpu_ms'] / d['at']:.2f} machine {d['machine_busy'] / d['machine_total']:.0%} " \
                f"steal {d['machine_steal'] / d['machine_total']:.1%} out {d['tx_bytes'] / d['at']:.0f} lo {d['lo_bytes'] / d['at']:.0f}"
    last = samples[-1]
    line += f" | view changes {last['view_changes']} members {min(int(s['view_members']) for s in samples)} to " \
            f"{max(int(s['view_members']) for s in samples)} committee {','.join(sorted({s['committee'] for s in samples}))} " \
            f"rss {int(last['rss_kb']) // 1024} MB height {last['height']}"
    print(line)
    # Of the write phase: when this node had no seat in the committee, and when it had no block for more than a second
    seatless, since = [], None
    for s in phases['write']:
        if s['seat'] == 'false' and since is None:
            since = int(s['at'])
        elif s['seat'] == 'true' and since is not None:
            seatless.append((since, int(s['at'])))
            since = None
    if since is not None:
        seatless.append((since, end))
    waits = [(a, b) for a, b in zip(times, times[1:]) if b - a > 1000]
    for title, of in (('no seat', seatless), ('no block', waits)):
        if '-v' in sys.argv and of:
            print(f"    {title}, s after the start of the phase:",
                  ', '.join(f"{(a - begin) / 1000:.1f} to {(b - begin) / 1000:.1f}" for a, b in of))
print(f"all: writes {len(everything)} p50 {at(everything, .5)} p95 {at(everything, .95)} p99 {at(everything, .99)} "
      f"max {max(everything, default=0)} | {rate:.1f} writes/s")
for seat, title in (('true', 'with a seat'), ('false', 'without a seat')):
    of = by_seat[seat]
    print(f"{title}: writes {len(of)} p50 {at(of, .5)} p95 {at(of, .95)} p99 {at(of, .99)} max {max(of, default=0)}")
counted(nodes)
print(f"committees while writing: {max(of_committee, default=0)}")
print('CHAINS DIFFER' if wrong else f'the chains agree at all {len(hashes)} heights')
