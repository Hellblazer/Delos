# ADR-0025: Gossip slows down while nothing is lost

## Status

Proposed on 2026-12-28.

## Context

The members of an Ethereal committee send their units and votes to all others at once (ADR-0024). Gossip brings what is lost on the way. It went on at the rate it had when it brought everything: each member compared what it has with every other ten times a second. With 31 members that took more than half of the processor time of an idle committee.

Most of what these comparisons brought was not lost but on its way, so it came twice. And one thing did wait for gossip each time: a committee makes its first units when consensus starts, and the members were told of new units only after that.

## Decision

1. A round of gossip, in which a member compares with each of the others once, takes `ProducerParameters.gossipDuration` while something is lacking, 250 ms by default. Each round after one that found nothing takes twice as long as the one before, up to `Config.slowestGossip`, one second by default. When consensus starts, rounds take less: 20 ms for the first and at most twice as long for each one after it, as the members do not start at the same moment. Once a round finds something, the rest of it and the next take `gossipDuration` again (`ChRbcGossip.gossip`). The order in a round does not change, so that each of the others has its turn in every round.
2. These count as found:
   - an exchange that this member began brought it a unit or vote it did not have, or sent the other one,
   - a unit is held for more than twice `Config.passOnAfter` without being output,
   - a message was of an epoch that is not open here yet and could not be kept (see 5), or this member has halted, restores itself, or has seen that others are in a later epoch,
   - another member takes messages again after some to it have failed or were dropped.

   A call that fails, or a member that has not answered the last call yet, does not count. Otherwise one member that is down would keep all others at the full rate. When it comes back its own gossip starts with short rounds.
3. A member offers all units that it holds, and its own votes, also those that it has just sent to all. At first it left them out for a while, as they are on their way. That made writes and the pause between two views longer, see below. The votes of others that came from them directly are still passed on only after `passOnAfter` (ADR-0024).
4. `ChRbcGossip` listens for new units from when it is made, and not from when it starts, so the first units of a committee are sent as all others are.
5. An epoch opens once f+1 members are known to have made a unit of it. The messages before that were dropped, and the first units of up to f members waited for gossip at each new epoch. Now each member's own first unit for the next epoch, its vote for it and its commit to it are kept from its first message that has them until that epoch opens, if the connection proves who sent it (`Ethereal.early`). The commit matters when f members are down, as each unit then needs the commits of all others. At first it was not kept, see below. So at most one unit and two votes of each of f members are kept, for one epoch, and of a limited size. They are then taken as if they came at that time. No more is kept, as the thread that opens the epoch checks it, and that may be the one that makes this member's own units. A unit that cannot be read is dropped then, and keeps neither the others nor this member's own out.
6. A member that is far behind does not wait for its next turn. An answer brings at most the next three units of each creator (ADR-0014), and says how much the partner has output. If that is three units or more past what this member has output itself, for any creator, the partner is ahead, and this member begins further exchanges at once (`ChRbcGossip.catchUp`):
   - It asks those that are ahead one after the other. Outputting a unit takes the commits of a quorum. A member keeps its own votes while the epoch is open, but those of others only while there is room (`replayCacheSize`) and not over a restart, so one alone may not have enough of them for units of long ago.
   - One that it has asked is asked again 5, 15 and 45 ms later, as others may be fetching the same units and vote on them, and then not until this member has output three more units since it began to ask. The turns of the ordinary round go on meanwhile, and an answer in a turn does not change this.
   - At most f+1 are asked at a time, so that f which are slow to answer cannot hold it up.

There is no change to the messages. Members with and without this can be in one committee.

## Consequences

Safety does not depend on the rate of gossip, and gossip never stops. What is lost without an error is found within `passOnAfter` and two of the longest rounds, so after about 2.25 seconds and the time that the calls take, and so is what is made of it if that is lost as well, as a member that waits for it gossips at the full rate. Before, that took two rounds of 100 ms. The larger part of the time is spent in long rounds, so an idle committee has the longest wait. As before, a filter can hide an item from one exchange, and a faulty member can make the sums of two others agree; then it takes more rounds.

A faulty member can keep another at the full rate, which is the rate that all had before. It can also say that it is ahead, and is then asked up to four more times for each three units that the other outputs, whoever brought them. If it sends a unit to some members only, the others wait for that unit for up to the time above, where they waited a few tenths of a second. It can do so again each time the rounds have become long.

A member that is behind notices by the first message of an epoch that it cannot open, and then gossips at the full rate after at most one more turn, which is the longest round divided by the number of others. If the others drop an epoch that it still needs in that time, it gets the epoch from their logs, as before (ADR-0014).

## Measurements

### As first built

With `gossipDuration` 100 ms, and with what is on its way left out. One run each of 30 seconds, with 25 ms added to each call and all members in one process on a machine of 15 cores, before and after this change. "Writing" is one client at each member, and the times are those of half and of nine in ten of the writes.

Nothing lost:

| Members | Cores idle, before | after | Cores writing, before | after | ms per write, before | after |
|---|---|---|---|---|---|---|
| 4 | 0.2 | 0.2 | 0.4 | 0.4 | 677, 1205 | 687, 1283 |
| 7 | 0.2 | 0.2 | 0.7 | 0.6 | 786, 1426 | 810, 1410 |
| 13 | 0.8 | 0.5 | 2.2 | 1.9 | 932, 1351 | 966, 1552 |
| 31 | 6.5 | 3.4 | 12.4 | 11.6 | 1431, 2158 | 1282, 2014 |

One of 50 direct messages lost without an error:

| Members | Cores idle, before | after | Cores writing, before | after | ms per write, before | after |
|---|---|---|---|---|---|---|
| 4 | 0.2 | 0.2 | 0.4 | 0.4 | 679, 1039 | 658, 1046 |
| 7 | 0.3 | 0.2 | 0.7 | 0.7 | 820, 1290 | 910, 1320 |
| 13 | 0.8 | 0.9 | 2.2 | 2.3 | 852, 1423 | 875, 1485 |
| 31 | 7.2 | 7.3 | 12.5 | 13.2 | 1358, 2195 | 1622, 2093 |

So it saves up to half of the work of an idle committee, and little of one that writes. Where messages are lost all the time it saves nothing, as gossip then goes at the full rate most of the time. With 31 members half of the writes then took about a fifth longer than before, in both of two such runs. The other differences in the times are no larger than those between two runs of the same code.

### With the defaults now

Five members in one process on a machine of 4 cores, 2 ms added to each message, three clients at each member that write 1,000 bytes, two runs each. Traffic is that of gossip for each member. "Lost" is 2% of the messages, without an error. All with short first rounds and with nothing in the last message of an exchange that is not read.

| | 250 ms, not slowing down | 100 ms, slowing down, what is on its way left out | 250 ms, slowing down, nothing left out |
|---|---|---|---|
| Idle, KB/s | 57 | 14 to 18 | 14 to 16 |
| Writing, KB/s | 59 to 60 | 36 | 57 |
| Pause at a change of the view, median, ms | 280 to 285 | 396 to 435 | 254 to 287 |
| Write, median, ms | 332 to 348 | 339 to 354 | 344 |
| Write when messages are lost, median, ms | 320 to 325 | 373 to 400 | 344 to 354 |
| Writes in 25 s when messages are lost | 658 to 662 | 579 to 603 | 667 to 678 |

What this costs is time to repair a loss in an idle committee. A unit reached one of four members and its creator stopped. In 120 tries the others had it after 0.4 s at the median and 1.0 s at most, or 0.6 and 1.2 s if all direct messages about it were lost as well. Without slowing down that was 0.1 and 0.3 s, and 0.3 and 0.5 s.

### With one of four members down

At first a commit that came before its epoch was open was dropped, and came again with gossip, which is slower since this decision. Four members in one process on a machine of 4 cores, one of them down, one client, runs of 15 seconds, the average time of an epoch in ms:

| | Commit dropped | Commit kept |
|---|---|---|
| 100 ms, not slowing down | 251 | |
| 100 ms, slowing down, what is on its way left out | 518 | 209 |
| 250 ms, slowing down, nothing left out | 417 to 435 | 206 |

With the commit kept, 90% of the writes were done in 105 and 106 ms.

## Invariants

1. In every round a member begins an exchange with each of the others, except one that has not answered the last.
2. No round is longer than `slowestGossip`, or than `gossipDuration` if that is longer.
3. After something was found, the turns up to the end of the next round come at the rate of `gossipDuration`, from the one after the next at the latest.
4. For each three units that a member outputs it begins no more than four exchanges out of turn with each of the others. So one that merely says it is ahead costs it exchanges only while units are output, and up to f of them fewer than there are votes for these units.
5. What a member has made is in its next answer to one that lacks it, as far as there is room.

## Tests

`SlowerGossipTest` (invariants 1 to 3, and that a member that is down does not count), `ChRbcGossipRetryTest.aRoundIsATurnWithEachOfTheOthers` (1), `SlowerGossipTest.givesUpWithoutProgress` (4), `goesOnWithOneThatIsAhead`, `takesTurnsWithThoseThatAreAhead`, `aSlowOneDoesNotHoldItUp` and `goesOnWhileOneDoesNotAnswer`, `LaggingValidatorTest` (who is ahead), `AdderNewsTest.whatIsSentToAllIsOfferedToo` (5). What counts as found: `EpochDealingsTest.tellsWhenItLacksSomething`, `AdderNewsTest.aUnitThatIsNotOutputIsOverdue`, `PushTest.failedIsNotSentAgain`. What is kept for the next epoch: `EpochDealingsTest.whatEachDealerSaidFirst...`, `withAMemberDownFirstUnitsThatCameEarlyWaitForNoGossip`, `aLiarsEarlyVotesAreBoundedAndCountOnce` and `anOversizedEarlyCommitIsNotKept`. `LostPushesTest` runs 4 and 13 members of which one gets nothing that is sent directly, and an idle committee until all its rounds take a second.
