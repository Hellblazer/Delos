# ADR-0021: The vote on a timing unit takes its coin from the members' own values

## Status

Approved by the owner on 2026-12-25, with the limit under "What it does not cover".

## Context

Ethereal orders units by choosing a timing unit for each level. Whether a candidate can be chosen is settled by a vote: each unit above it has a vote that follows from the units below it, and a quorum of equal votes decides. Where the votes are split, a common vote fills in. In Aleph that is a random coin, which the members make together with a shared key.

Delos had no shared key, and used a fixed sequence of common votes. Everyone knows a fixed sequence in advance. One faulty member of four, or an unlucky order of delivery, can keep the votes split at every level: there are graphs of 74 levels above a candidate in which it was never decided. No timing unit then means no order, and the committee stops.

A shared key would need the members to generate it together for every committee, a protocol of its own that has to finish with faulty members in it. The owner preferred that each member has a random value of its own.

## Decision

### The values

A member has one value for each level of an epoch. It is the hash of its BLS signature of a seed, its process id, the epoch and the level. BLS signatures are unique: for one key and message there is exactly one that verifies. So the member cannot choose its value, and nobody else can compute it before the member shows the signature. Ed25519 signatures, with which units are signed, do not have this property.

A unit carries the signature for its level in its salt, where it had random bytes before. The hash and the signature of the unit cover it.

The signature is checked when a vote needs the value, which is rare, and not when the unit arrives. A unit whose proof is wrong stays an ordinary unit, and its member has no value on that level. The check depends on the unit and the keys alone, so all members get the same answer.

### The keys

A member makes a BLS key with each consensus key. Its join names the public key with a proof of possession, and a join without a valid one is refused. The member keeps the secret with its consensus key, so it has the same values after a restart.

The seed follows from what the committee before has drawn for the view, after the keys of all members were settled (ADR-0017). In the first view it follows from the hash of the genesis block, which covers the keys. The signed message also holds the member's process id. A member that joins with a copy of another's key can therefore not use the other's signatures.

### The vote

With d the number of levels a unit is above the candidate:

| d | Vote of the unit |
|---|---|
| 1 | popular if it is above the candidate, else unpopular |
| 2, 4 | the vote a quorum of its parents has, else none |
| 3, 5 | the vote some parent has, else popular |
| 6, 9, 12, ... | the vote a quorum of its parents has, else none |
| 7, 10, 13, ... | the vote some parent has, else none |
| 8, 11, 14, ... | the vote some parent has, else a bit of the least value among its parents |

A unit at d = 3, 5, 7, 10, 13, ... decides if a quorum of its parents has the same vote.

The old rule could not take these values. It used the common vote both to fill in votes and to say what may be decided at a level, and that is only safe if all units see the same common vote. With values that differ between units it decides both ways, which the model shows.

## Why members agree

Two quorums have an honest member in common, and reliable broadcast gives all honest members the same unit for a member and height. So on a level where a vote needs a quorum, the units never have both votes among them. If a unit decides, a quorum on the level below has the vote, so every unit of its level has a parent with it, and so has every level above. This does not depend on what the values are. Bad values cost time.

A [TLA+ model of the vote](../../formal/ethereal/LeaderVote.tla) was checked with any values, also different ones for each unit, for 4, 5 and 7 members.

A member may choose without having a candidate at all. If it has a unit three levels above the candidate's level and not the candidate, then nothing below that unit is above the candidate, so quorums of unpopular votes have decided against it. Passing over the candidate is the decision that all others come to.

## Why every level has a timing unit

If all candidates of a level were decided unpopular, the level would have no timing unit, and nothing more would be ordered in the epoch. The popular vote at d = 3 prevents that.

Let there be n members and a quorum of q. A unit at d = 1 is above at least q candidates, so it misses at most n - q. The at most n units there miss a candidate n - q times on average, so there is a candidate that at most n - q of them miss. That is less than a quorum, as two quorums have a member in common. No unit at d = 2 then has a quorum of parents against this candidate, so each votes for it or has no vote. With that all units at d = 3 are for it, and it is decided popular at d = 5 at the latest. This needs no values, and holds for a bias of 2 and of 3.

The first draft of this rule had unpopular at d = 3. With 7 members, all of them honest, an order of delivery was found in which every candidate of a level lost. A [TLA+ model of all candidates of a level together](../../formal/ethereal/LevelVotes.tla) shows both: some candidate can always win with 7 members and quorums of 5 or 4, and with 9 and 5, and none needs to win with the first draft.

## What it does not cover

**A faulty member that controls all delivery can still delay a decision.** If it decides which honest member hears which unit and when, on every level, it can look at the values that are out and pick who sees which. The owner has accepted this limit for now. The chance that a candidate is still not decided after 64 levels, at the worst choice at every step. This counts only the levels with a coin and not the fixed votes before them:

| Members | Controls all delivery | Chooses only who sees its own values |
|---|---|---|
| 4 | 0.42 % | less than 0.01 % |
| 7 | 7.9 % | less than 0.01 % |
| 13 | 55 % | less than 0.01 % |

A coin from a shared key does not have this limit.

**The last founder to join can search for a key.** This is for the first view only, whose values depend on the hash of the genesis block. The last founder sees the other keys first, and can try many of its own until the values suit it. That too costs time and not agreement.

## Consequences

- A unit is 64 bytes larger, as its salt is a signature of 96 bytes and was a hash of 32.
- Making a value takes about 0.2 ms and checking one about 0.6 ms (Apple M-series, one core). A member makes one for each of its units, and checks one for each parent on the levels with a coin, d = 8 and up. Checking a join takes one more BLS check.
- Members with the old rule and with the new one can decide differently, and do not take each other's units. All members of a committee change together.
- A `.consensus` directory from before this change has keys without a value key, and a member stops at start on one. Remove it together with the block store.
- The vote needs more levels where units have only a quorum of parents, and as many as before where they have all: 3. In graphs with as few parents as allowed, the mean went from 3.5 to 4.4 levels with 4 members and from 3.8 to 5.0 with 13.
- The Extender logs an error if all candidates of a level have lost, which the argument above rules out.
- Every member loads the native BLS library when it starts, which needs glibc and libstdc++. An image based on Alpine, with musl, does not start. A node packed into a single jar needs `Multi-Release: true` in its manifest, as the logging that the library uses does not work without it.

## Alternatives

- **A coin from a shared key**, as Aleph has. It has no limit on delivery, and needs a distributed key generation for each committee.
- **A longer or slower fixed sequence.** It moves the graphs that stall, and does not remove them.
- **A chain of hashes** that each member commits to when it joins, without BLS. Not tried.

## Tests

`VoteInRoundsTest` (graphs that stalled, random graphs, graphs that reach the coins, no values at all, a popular candidate on every level), `CommitteeSizeTest`, `BlsLevelValuesTest`, `ValueKeysTest`, `UnitOrderedOnceTest.aTimingUnitIsNotChosenWhileAnotherCanStillBe`.

Code: `UnanimousVoter`, `LevelValues`, `BlsLevelValues`, `Creator`, `Adder.wellFormed`, `choam/.../ValueKeys`, `Associate`, `ConsensusRecords`, `CHOAM.rotateViewKeys`.
