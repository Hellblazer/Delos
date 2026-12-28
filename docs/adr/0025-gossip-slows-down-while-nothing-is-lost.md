# ADR-0025: Gossip slows down while nothing is lost

## Status

Proposed on 2026-12-28.

## Context

The members of an Ethereal committee send their units and votes to all others at once (ADR-0024). Gossip brings what is lost on the way. It went on at the rate it had when it brought everything: each member compared what it has with every other ten times a second. With 31 members that took more than half of the processor time of an idle committee.

Most of what these comparisons brought was not lost but on its way, so it came twice. And one thing did wait for gossip each time: a committee makes its first units when consensus starts, and the members were told of new units only after that.

## Decision

1. A round of gossip, in which a member compares with each of the others once, takes `ProducerParameters.gossipDuration` at first, 100 ms by default. Each round after one that found nothing takes twice as long as the one before, up to `Config.slowestGossip`, one second by default. Once a round finds something, the rest of it and the next go as fast as the first (`ChRbcGossip.gossip`). The order in a round does not change, so that each of the others has its turn in every round.
2. These count as found:
   - an exchange that this member began brought it a unit or vote it did not have, or sent the other one,
   - a unit is held for more than twice `Config.passOnAfter` without being output,
   - a message was of an epoch that is not open here yet and could not be kept (see 5), or this member has halted, or restores itself,
   - another member takes messages again after some to it have failed or were dropped.

   A call that fails, or a member that has not answered the last call yet, does not count. Otherwise one member that is down would keep all others at the full rate. When it comes back its own gossip starts with short rounds.
3. What is on its way is not offered. A member leaves out its own units and votes for half of `passOnAfter` after it sent them to all. A unit that came from its creator it leaves out for all of it, as it does with votes, where the connections prove who is at the other end (ADR-0024). This does not hold for what it made while it restored itself, as it did not send that.
4. `ChRbcGossip` listens for new units from when it is made, and not from when it starts, so the first units of a committee are sent as all others are.
5. An epoch opens once f+1 members are known to have made a unit of it. The messages before that were dropped, and the first units of up to f members waited for gossip at each new epoch. Now the first message with units from each member for the next epoch is kept until that opens, if it is no larger than 64 KB and the connection proves who sent it (`Ethereal.early`). It is then taken as if it came at that time.

There is no change to the messages. Members with and without this can be in one committee.

## Consequences

Safety does not depend on the rate of gossip, and gossip never stops. What is lost without an error is found within `passOnAfter` and two of the longest rounds, so a little more than two seconds, and what follows from it within short ones. Before, that took two rounds of 100 ms. As before, a filter can hide an item from one exchange, and a faulty member can make the sums of two others agree; then it takes more rounds.

A faulty member can keep another at the full rate, which is the rate that all had before. If it sends a unit to some members only, the others wait for that unit for up to the time above, where they waited a few tenths of a second. It can do so again each time the rounds have become long.

A member that is behind notices by the first message of an epoch that it cannot open, and then gossips at the full rate after at most one more turn, which is the longest round divided by the number of others. If the others drop an epoch that it still needs in that time, it gets the epoch from their logs, as before (ADR-0014).

## Measurements

One run each of 30 seconds with 25 ms added to each call, all members in one process on 15 cores, nothing lost. "Writing" is one client at each member.

| Members | Cores idle, before | after | Cores writing, before | after | ms per write (half, nine of ten), before | after |
|---|---|---|---|---|---|---|
| 4 | 0.2 | 0.2 | 0.4 | 0.4 | 696, 1066 | 690, 1210 |
| 7 | 0.3 | 0.3 | 0.7 | 0.6 | 748, 1410 | 743, 1208 |
| 13 | 1.0 | 0.6 | 2.2 | 1.9 | 922, 1882 | 888, 1398 |
| 31 | 7.2 | 4.0 | 12.0 | 11.3 | 1433, 2399 | 1414, 2071 |

LOSS

## Invariants

1. In every round a member begins an exchange with each of the others, except one that has not answered the last.
2. No round is longer than `slowestGossip`, or than `gossipDuration` if that is longer.
3. After something was found, the turns up to the end of the next round come at the rate of `gossipDuration`, from the one after the next at the latest.
4. A unit or vote is left out of an answer as on its way for no longer than `passOnAfter` after it came from the member that made it.

## Tests

`SlowerGossipTest` (invariants 1 to 3, and that a member that is down does not count), `ChRbcGossipRetryTest.aRoundIsATurnWithEachOfTheOthers` (1), `AdderNewsTest.whatIsSentToAllIsNotOfferedMeanwhile` (4). What counts as found: `EpochDealingsTest.tellsWhenItLacksSomething`, `AdderNewsTest.aUnitThatIsNotOutputIsOverdue`, `PushTest.failedIsNotSentAgain`. What is kept for the next epoch: `EpochDealingsTest.whatEachDealerSaidFirst...`. `LostPushesTest` runs 4 and 13 members of which one gets nothing that is sent directly, and an idle committee until all its rounds take a second.
