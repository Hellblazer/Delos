# Threat Model

What Delos is designed to withstand, and what it takes for granted. It describes the design. Nobody outside the project has
audited the code, and it is a hobby project that does not run in production: do not trust it with anything that matters.

## Assumptions

- Fewer than a third of the members that take part in a decision are faulty, whether they fail or lie. In a group of
  `n = 3f+1`, that is `f`: 1 of 4, 2 of 7. With more than that there is no guarantee of anything
- Nobody can forge the signatures or find collisions of the digests
- The keys of a correct member are its own. Whoever can read its files can act as that member
- The members that found a group are named beforehand, in the configuration of each ([ADR-0020](adr/0020-named-founders.md))
- Agreement does not need a limit on how long messages take. Going on does need that they arrive at some time

Not considered: attacks on the operating system or the hardware, side channels, quantum computers, faults in the
application, and a flood of traffic beyond what the rate limits hold off.

A member of a group sees all of its data. Delos protects the data against change by a few members, and not against
reading by one.

## The network

Members talk over gRPC with mutual TLS 1.3. There is no certificate authority. A member makes its certificate from its
KERI identifier, and the other side checks it against the key event log of that identifier.

The Docker demo takes the first valid log that it is shown for a node, which is less than `ProcessDomain` does. See
[its README](../examples/local-demo/README.md#keys-of-the-other-nodes).

## Identity: Stereotomy and Thoth

- An identifier is derived from its first key event, so it cannot be claimed without its keys
- Each event commits to the digest of the next keys. Whoever steals the current key alone cannot rotate it away from its
  owner
- A key that has been rotated out cannot extend the log. The rules are in [ADR-0018](adr/0018-key-history-rules.md), with
  what remains when a delegator contradicts itself
- The logs are kept by several members in the DHT of Thoth, and a read takes what a majority of them says

More is in the [threat model of Stereotomy](../stereotomy/docs/THREAT_MODEL.md).

## Admission: Gorgoneion

A new member shows its key event log and an attestation. What the attestation is, the application decides: its verifier
is what keeps strangers and mass-produced identities out. A majority of a subset of the members has to agree.

Against a credential that is sent again, each member remembers the nonces it has seen, 10,000 unless set otherwise, and
takes a credential for 30 seconds only, with 5 seconds for clocks that differ.

## Membership: Fireflies

- A member that does not answer is accused by those that watch it, and can answer the accusation in time. If it does not,
  the others stop talking to it, and a vote of the observers of the view removes it
- The observers of a view stay the same until the next view. If too many of them are lost, the view does not change any
  more, and a person has to act ([recovery](DISASTER_RECOVERY.md))
- A group that is cut in two cannot tell by itself which side is the right one

See [ADR-0003](adr/0003-bft-membership-architecture.md) and [ADR-0023](adr/0023-observers-confirm-the-votes.md).

## Consensus: Ethereal

Members sign their units. A unit counts only after a quorum has voted for it, so a member that makes two different units
for the same place gets one of them through at most. Any two quorums share a correct member. There is no leader to
attack. See [ADR-0014](adr/0014-ethereal-three-unit-window.md), [ADR-0015](adr/0015-ethereal-separately-signed-votes.md)
and [ADR-0021](adr/0021-ethereal-vote-with-member-values.md).

## Replication: CHOAM

A block counts with the signatures of a quorum of its committee.

**Votes**: a consensus vote that comes over MTLS from the member that cast it counts before its signature is checked, and
is passed on only after. See [ADR-0024](adr/0024-direct-votes-count-unchecked.md), also for the limit of this.

**Transaction authentication**: a committee member takes a transaction only from the member that is its source, and only
with that member's valid signature. It withholds its Ethereal prevote from a unit of another committee member that holds
a transaction without a valid signature of its source, so with fewer than n/3 Byzantine members no such transaction
reaches a block. The genesis transactions are not signed by a member and are not checked.

**Transaction replay**: a transaction names the view it is submitted in, under the signature of its source. The committee
of a view leaves out of its blocks what is of another view, and what is in one of its blocks already. All correct members
decide this from the same consensus output, so neither the source nor a Byzantine committee member can have a transaction
executed twice, or in another chain. `TransactionVerificationTest` shows this, and
[ADR-0022](adr/0022-a-transaction-executes-once.md) has the reasons.

### Committee seats without a key

A committee is seated with all n members of the selected view. A member whose view key has not reached consensus
when assembly ends keeps its seat without a key, and no certification of that seat is accepted. Assembly ends only when at
least n - floor((n-1)/3) seats have keys: 3 of 4, 4 of 5, 5 of 7, 6 of 8.

Safety does not change, because every quorum is counted over all n seats. Availability does. With k keyless seats the
committee tolerates only f - k further faults, f = floor((n-1)/3), for as long as it serves. At k = f one more failure
halts block production, and rotation with it, since rotation is decided by that committee. Once a
committee has formed, a selected member which never returns stays seated until a later rotation replaces it. When f+1 of
the members selected for the next committee are absent, it cannot form, and the current committee selects again after
some epochs of consensus (ADR-0017). Genesis needs all n.

Earlier releases shrank some committees which were missing members, and their thresholds with them. This one does not.

### What a joining node trusts

The genesis block and the latest checkpoint are taken on the word of more members than can be faulty. A node has no
other source for the genesis block, unless it has stored it. From genesis to the checkpoint, each view block and the
checkpoint itself must be certified by the committee of the view below, so those are not a matter of the members' word.

A gossiped block tells a joining node only that there is a chain. The joiner cannot check it yet, so it neither joins
from it, nor stores it, nor offers it to others. It asks the members for their latest checkpoint and then for the blocks
they hold above it, and joins from the highest that more members hold than can be faulty. If too few answer to tell
whether there is a higher one, it asks again, and gives the attempt up rather than join on the word of members that could
all be faulty. If more members than can be faulty have a later checkpoint than the block found, it takes the vote again,
since the blocks above that one may have been collected. A node that has applied no block yet answers such requests with
none. A member that lags, or stays silent, can make the joiner start from a lower block, never from a false one. The
joiner then depends on gossip for the blocks above, as every member does for blocks it has missed.

Blocks heard while joining wait in a queue of `maxPendingBlocks`. Anyone can fill it with made-up blocks of a view to
come. A full queue gives up its highest block for a lower one, so those do not displace the blocks needed next.

A member that is in a view checks a gossiped block before it keeps the block or passes it on. A block of that view needs
the certifications of its committee. A block of a later view cannot be checked before the member enters that view, so it is
not passed on, and such blocks get at most half of the queue. The gossip buffer and the queue are limited in bytes as well
as in number, and the member that brought the most to a full buffer gives way first.

The blocks from the checkpoint up to the block joined from are linked by hash and then certified, each by the committee
of its view, before the checkpoint is restored. A certification a member left out is asked of the others. A block nobody
can certify ends that attempt. The joiner makes the next one when it hears of a later block, or after
`synchronizationCycles` rounds without one. After `maxSyncAttempts` it completes `onFailure` and stops.

A proposal for the next committee is a vote for a view diadem only. The members and majority of the committee are those
of the view a node holds under that diadem, and a node which does not hold it takes no part.

## Execution: SQL state

All members execute the same transactions in the same order, and must get the same state. The modified H2 gives the same
value for functions such as `RANDOM` and `CURRENT_TIMESTAMP` on all members. Java code in procedures, functions and triggers
is not checked: the application has to see to it that it is deterministic.

What a sender may not do is in the [README of sql-state](../sql-state/README.md#what-a-sender-may-do).

## Detection of misbehaviour

`ByzantineIntelligenceCoordinator` can collect what the layers notice about a member into a score, and shun a member with a
high one ([ADR-0007](adr/0007-cross-layer-byzantine-detection.md)). It is optional, and a heuristic. The guarantees above
do not depend on it.

## Algorithms

The defaults are Ed25519 for signatures and BLAKE2b-256 for digests. BLS12-381 is used for the values in the votes of
Ethereal, and in the witness service. See [CRYPTOGRAPHY_ALGORITHMS.md](CRYPTOGRAPHY_ALGORITHMS.md). None of the signatures
resists a quantum computer.
