# Do correct members accept the same unit from a member that shows two?

[UnitVotes.tla](UnitVotes.tla) is the first model of step 1 of [RDR-005](../../docs/rdr/RDR-005-tla-formalization.md). One faulty member of a committee of four makes two units, x and y, for one height, and shows either to anyone. Its votes may come to one member and not to another. The three correct members prevote, commit and output as `Adder` does. One of them may stop between any two steps and start again from its log, which has lost any part of what was not synced.

**Result.** No two outputs differ, those a crash took back included (OneUnit). No member shows prevotes for both units (OnePrevote), and no two show commits for different ones (OneCommit). Once one member has an output on disk, all get there (AllOutput).

| Configuration | Changed | Result |
|---|---|---|
| VotesSafe | | OneUnit, OnePrevote and OneCommit hold, with one crash |
| VotesLive | | AllOutput holds, without a crash |
| VotesTwoFaulty | two faulty members of four | OneUnit is violated |
| VotesSmallQuorum | two prevotes are enough to commit, not three | OneCommit is violated |
| VotesNoLog | a member that starts again does not read its log | OneUnit is violated |
| VotesOneKind | a prevote also counts as a commit | OneUnit is violated |
| VotesKeepFirst | a unit held does not give way to the one the others committed | AllOutput is violated |
| VotesNoCatchUp | more than f commits do not lead a member to commit | AllOutput is violated |
| VotesWithoutSync, Get, Commit, Output | one fairness condition | AllOutput is violated |
| VotesReachGaveWay, VotesReachTakenBack | | show that a unit does give way, and that a crash does take an output back |

Two larger runs were done by hand on 2026-12-25 and are not part of the check, as they take about a minute or more: VotesSafe with two crashes, and VotesLive with one. Both hold.

## Java correspondence

Read at `0149f59e`, in [Adder.java](../../ethereal/src/main/java/com/hellblazer/delos/ethereal/Adder.java).

* First and Second are `propose`, with `prevoteThenCatchUp` and `giveWay`. The creator of a second unit is blacklisted, and its units are then taken only when more than f members have committed them.
* Commit is `linkThenCommit` and `commit(Waiting)`, reached from `prevote(Digest, short)` with n - f prevotes or from `commit(Digest, short)` with more than f commits.
* Output is `output`, with n - f commits. `given` is not in the Java. It remembers every output, so that a different one after a crash is noticed.
* Sync is `journal.sync()` in `Ethereal`, which comes before a message leaves.
* Crash is a stop and `restore`. A unit without a vote of this member is dropped.
* KindsApart is the separate signing prefix of prevotes and commits, ADR-0015.

The Java tests of the same rules are `HostileMessageTest` (giving way, more commits than can be faulty, a prevote sent back as a commit), `AdderWakeTest` (commits that come early) and `EtherealRestartTest` (the log).

## What it assumes

* Signatures cannot be forged. The faulty member votes for anything, at any time.
* The parents of both units are output already, and the round has come. The waiting states of `Adder`, the vouching for data, and the limits on units and votes held are left out.
* For AllOutput: Get stands for gossip, by which a correct member that holds a unit offers it until the others have it. Sync stands for a log that can be written. Commit and Output stand for the votes of correct members arriving in the end. The votes of the faulty member are not counted on.

It covers one unit of one creator. The next model takes from it that a creator has one unit at a height, the same for all.

# Do correct members choose the same leader unit?

Each round of the order has a leader (the timing unit). [LeaderVote.tla](LeaderVote.tla) takes one candidate. The units on the levels above it vote on it, and a member decides from the units it has. The rule is the one of [ADR-0021](../../docs/adr/0021-ethereal-vote-with-member-values.md). Where it takes a coin from the members' values, the model lets each unit have either, also different ones on one level.

**Result.** No two units lead to different decisions (OneDecision). A member passes over a candidate it does not have, and nobody makes that candidate the leader once the member is far enough to look for one (NoneWithoutIt). Members try the candidates of a level in the same order and stop at the first one undecided. Two members that choose a leader for the same round after the same rounds therefore choose the same one. This last step is an argument, not something TLC checks.

| Configuration | Changed | Result |
|---|---|---|
| LeaderSafe, LeaderSafeFive | committees of four and of five, f = 1 | both hold, up to 11 levels above the candidate |
| LeaderSmallQuorum | two parents and two votes are enough, not three | OneDecision is violated |
| LeaderOneVote | one vote is enough | OneDecision is violated |
| LeaderFewParents | two parents on the level below are enough | NoneWithoutIt is violated |
| LeaderEarly | a member looks for a leader two levels up, not three | NoneWithoutIt is violated |
| LeaderOldRule | the rule before ADR-0021, with these coins | OneDecision is violated |
| LeaderReachYes, LeaderReachNo | | show that a candidate is accepted, and that one is refused |

A committee of seven, with two faulty members and up to 10 levels, was checked by hand on 2026-12-25 and is not part of the check, as it takes minutes. Both hold.

Java, as of ADR-0021:

* Make is a unit as `Adder.validateParents` accepts it: a quorum of parents on the level below, one of them by the same creator. Any member may choose any such parents, so nothing here depends on who is faulty.
* InRounds is the vote and the decision of [UnanimousVoter.java](../../ethereal/src/main/java/com/hellblazer/delos/ethereal/linear/UnanimousVoter.java), and a coin is a bit of the least value among the parents, from `LevelValues`.
* FirstLevel is `FIRST_DECIDED_ROUND` of [Extender.java](../../ethereal/src/main/java/com/hellblazer/delos/ethereal/linear/Extender.java), and `absent` its step over a creator that has no unit on the level.

`VoteInRoundsTest`, `CommitteeSizeTest`, `ExtenderTest` and `ExtenderDeterminismTest` test the choice in Java.

The model covers agreement only. When a decision comes, and the order of the units below a leader, are not in it. The change of epoch has a model of its own, below.

# Does every level have a leader?

[LevelVotes.tla](LevelVotes.tla) takes all candidates of a level together. If all of them lost, the level would have no leader, and nothing more would be ordered in the epoch. The model counts how many units of the next level miss each candidate.

**Result.** There is always a candidate that less than a quorum of them miss (SomeCannotLose). No unit two levels up can then have a quorum of parents against it. With "popular" as the vote of the units that are open on the third level, all are for it there. The step from the count to the decision is the argument in ADR-0021, not something TLC checks.

| Configuration | Changed | Result |
|---|---|---|
| LevelFour, LevelFive, LevelSeven | committees of 4, 5 and 7, with quorums of 3, 4 and 5 | SomeCannotLose holds |
| LevelSevenHalf, LevelNineHalf | committees of 7 and 9, with quorums of 4 and 5 | SomeCannotLose holds |
| LevelSevenLoses | "unpopular" as the vote of the open units on the third level | SomeWins is violated: all candidates can lose |

`VoteInRoundsTest.everyLevelHasAPopularCandidate` tests it in Java.

# Does the order survive the change of epoch and a restart?

[Epochs.tla](Epochs.tla) takes three correct members and a faulty one through three epochs of two rounds each. A member holds two epochs at most. It may fall behind, be pulled into the next epoch by the others, and stop once and start again from its log. [Order.tla](../shared/Order.tla) states what Ethereal owes to CHOAM: every member gets the rounds in one order, and one that starts again gets them from the start.

**Result.** Of two members, one's output is always a prefix of the other's, also for a halted member and after a restart. A round names its epoch, so the ends of the epochs agree too.

| Configuration | Changed | Result |
|---|---|---|
| EpochsSafe | | Agree holds, with one crash |
| EpochsOrder | | every step is a step of Order, with one crash |
| EpochsNoHold | rounds of an epoch do not wait for the end of the one before | Agree is violated |
| EpochsNoHalt | a member goes on after an epoch that closed before all of it was ordered | Agree is violated |
| EpochsReachHalted, EpochsReachHeld, EpochsReachDone | | show that a member halts, that rounds are held back, and that all members get all rounds |

Java at `0149f59e`:

* Round and Release are `Extender.chooseNextTimingUnits` with `EpochOrder.offer` and `release`.
* Share, Deal and Pulled are the share in `Creator.getData`, `Creator.newEpoch` with `Ethereal.insert`, and `Ethereal.epochFor`.
* Open is `Ethereal.newEpoch`, which drops the epoch before the last, with `EpochOrder.closed`.
* Crash is `Ethereal.restore`. What the log had not synced may be lost, but nothing that a statement to others depends on.

`EpochOrderTest`, `EpochDealingsTest`, `EpochKeptLiveTest` and `EtherealRestartTest` test the same rules in Java.

It assumes that the rounds of an epoch are the same for all, which the two models above are about, and lets a member order a round of an epoch it holds at any time. A faulty member's shares for another end of an epoch and progress are not in it. The window of three heights and the signal that a member is three epochs behind have models of their own, below.

# Do all members get out of an epoch?

A member that has ordered an epoch puts its share of the end in its next unit, and a quorum of shares opens the next epoch. The last round is decided by units above the last level, and with the vote of [ADR-0021](../../docs/adr/0021-ethereal-vote-with-member-values.md) nobody knows how far above. In [EpochEnd.tla](EpochEnd.tla) it is any level up to Late. Three correct members get no help from the faulty one, which can bring one of them ahead of the others.

**Result.** All correct members order the epoch and get into the next one (AllGoOn), if a member goes on making units after its share, and if units of the epoch before are still handed on.

| Configuration | Changed | Result |
|---|---|---|
| EndHolds, EndLater | decided up to two levels above the last, and up to four | AllGoOn holds |
| EndNoExtra | a member stops at the unit with its share | AllGoOn is violated |
| EndFromLast | the extra levels are counted from the last level, not from the share | AllGoOn is violated |
| EndNotPassed | a member hands on nothing of an epoch it has left | AllGoOn is violated |
| EndReachAhead | | shows a member in the next epoch before it has ordered this one |

Java at `9ff1aea9`: Extra is `Creator.LEVELS_PAST_SHARE`, 64 there, counted in `Creator.ready` from the level of the share, which `getData` makes. Leave is `Creator.newEpoch`, and Passes is that `Ethereal` holds two epochs.

Assumed: the last round is decided at some level, what a correct member has reaches the others, and a member that waits makes at most one level (Slow) more than it needs to order the epoch. The chance that the vote takes long is in the ADR.

# Does a member that lags get every unit, holding only three of each creator?

[Window.tla](Window.tla) has one member that starts with nothing, while the others have five heights of units from each of three creators. One creator is faulty and may push its own units in any order.

**Result.** At most three units of a creator wait (FewWait), the next one lacking always has room (NextHasRoom), the window never moves back (NeverBack), and the member gets every unit in the end (GetsAll).

| Configuration | Changed | Result |
|---|---|---|
| WindowHolds | | all four hold |
| WindowByCount, WindowByCountStuck | any three units of a creator are taken, not the next three heights | NextHasRoom and GetsAll are violated |
| WindowRefuseForGood | a unit refused once is not taken later | GetsAll is violated |
| WindowHighestFirst | a partner sends the three highest heights lacking, not the lowest, with six heights | GetsAll is violated |
| WindowWithoutOffer, Output, Make | one fairness condition | GetsAll is violated |

WindowByCountStuck, WindowRefuseForGood and WindowHighestFirst have two other creators in place of three, to keep them short.

Java at `0149f59e`: Room is `Adder.beyondWindow`, Offered is `Adder.missing`, Output is `Adder.output` with the round of `advance`, and Make is the member's own unit from `Creator`. Fairness of Offer is gossip that goes on, that of Output is the votes of others arriving, and that of Make is a member that keeps making units. A partner that has every unit is assumed to stay reachable. `WaitingPerCreatorTest` and `HostileMessageTest.onlyTheHeightsThePartnerCanTakeAreSent` test the rules in Java.

# When is a member told that it is too far behind?

[FarBehind.tla](FarBehind.tla) has three correct members and a faulty one over four epochs, with only the first unit of each member in an epoch.

**Result.** A member is told only when a correct member is three epochs ahead of it (ByACorrectOne). One that stays three epochs behind all other correct members is told (IsTold).

| Configuration | Changed | Result |
|---|---|---|
| FarHolds | | both hold |
| FarOneDealer | the first unit of one member is enough, not of f + 1 | ByACorrectOne is violated |
| FarTwoAhead | two epochs ahead count | ByACorrectOne is violated |
| FarFourAhead | only four epochs ahead count | IsTold is violated |
| FarWithoutTell | without fairness of Tell | IsTold is violated |
| FarReachTold | | shows that a member is told |

Java at `0149f59e`, in `Ethereal`: Tell is `countFarDealers`, Pulled is `epochFor`, and Holds is `newEpoch`, which drops the epoch before the last. Fairness of Tell is gossip that names the far epoch and brings its first units. `EpochDealingsTest.aMemberLeftTooFarBehindIsToldOnceOnTheWordOfFPlusOne` is the Java test. What a member can do after it was told is in [LostEpochs.tla](LostEpochs.tla), below.

# May a member rest while there is nothing to order?

[Resting.tla](Resting.tla) has three correct members and a faulty one, epochs with an end, and writes that come at any time. A member that could make a unit makes it only if it has a write to send, if it has a unit with a write that is not ordered yet, if any other member is on a higher level, or if its last unit is old. The first unit of an epoch is never held back.

**Result.** Wherever the members come to a stop, every write is ordered at every correct member (NoStop). Without the slowest pace they do stop once there is nothing left to order.

| Configuration | Changed | Result |
|---|---|---|
| RestHolds | two writes, the faulty member is silent | NoStop holds |
| RestDeeper | a write is ordered two levels up, not one | NoStop holds |
| RestAgain | one write misses the order of its epoch and is sent again | NoStop holds |
| RestPace | two units are made only because the last one is old | NoStop holds |
| RestLiar | the faulty member makes only the first unit of each epoch | NoStop holds |
| RestOwn | a member makes units only for writes of its own | NoStop is violated |
| RestSeen | it also does so while a write it has is not ordered, but does not follow a member that is ahead | NoStop is violated |
| RestMany | it follows only if more than f members are ahead | NoStop is violated |
| RestReachNext | | shows a member in the next epoch |

A faulty member that makes units on two levels of every epoch (LiarUnits and LiarLater 2) was checked once by hand: NoStop holds, with 10,264,880 states. That run is too long for the build.

Java at `1210decf`: Wants is the opposite of `Creator.mayRest`, whose reasons are `DataSource.hasData`, the units in `Ethereal.carrying`, a candidate above the own level, and `Config.slowestPaceMs` (Tick). Leave is `Creator.update` with `newEpoch`, and Again is `Ethereal.whenLost`. `RestingCreatorTest` and `RestingCommitteeTest` test the rule in Java.

Assumed: every step possible at a correct member is taken in the end, and what one correct member has output the others get. Not in the model: the leader vote, so a write is ordered a fixed number of levels up; epochs that are dropped or that a member may not enter yet; restarts; more than four members; and how long anything takes.

# Does a member that lost whole epochs come back?

A member drops an epoch when it opens a later one, `Config.epochsHeld` further on. One that was away for longer has halted: the units it lacks are not to be had any more. It asks the others for what they ordered, epoch by epoch, and then makes units again. [Handover.tla](Handover.tla) is about what it takes from them, and [LostEpochs.tla](LostEpochs.tla) about where it goes on. Both have three correct members and a faulty one, and hold three epochs.

**Result.** What f + 1 members say alike is right, and there are always as many that can say it, as long as they keep what they ordered for the whole view. The member then goes on in the first epoch that is not lost, once all before it are ordered here. With that the group never comes to a stop before the last epoch of the model (NeverStuck). It holds as well that each lost epoch is in the logs of more than f correct members (StillThere), that no correct member makes units of an epoch before the one before it has ended (UnitsAfterEnd), and that none has an epoch open whose predecessor cannot be ordered yet (OpenInTime).

| Configuration | Changed | Result |
|---|---|---|
| GiveHolds | nine epochs | all hold |
| GiveOne | the word of one member is enough | NoneWrong is violated |
| GiveThree | f + 2 have to agree | GoesOn is violated |
| GiveKeepThree | members keep only what they ordered in the last three epochs | GoesOn is violated |
| LostHolds | seven epochs | all hold |
| LostOwnUnits | a member cannot order an epoch that it makes no units in | all hold |
| LostFirst | it goes on in the first epoch that it has not ordered | NeverStuck is violated |
| LostNewest | it goes on in the newest epoch that it may enter | NeverStuck is violated |
| LostNext | it only ever goes to the epoch after its last | NeverStuck is violated |
| LostReachHalt, LostReachOrdered | | show that a member halts, and that it may go on in an epoch it has ordered already |

In LostFirst the member has ordered the newest epoch, but that one has not ended, as one share is missing: the one that this member would give. The epoch after it cannot begin, and nobody asks the member for its share.

With seven members, two of them faulty, both models were checked once by hand: Handover with seven epochs (12,354 states), and LostEpochs with four (9,927,944 states, and 5,531,677 as in LostOwnUnits). These runs are not in the build, the second as it is too long.

Java at `cd735731`: in `Ethereal`, Open is `epochFor` with `newEpoch`, MayEnter is `mayEnter`, and Past is `countFarDealers` with `lost`, which also hears the oldest epoch that a partner says it holds. Regain is `LostEpochs`, where `enough` is f + 1, and `OrderedEpochs` reads the answers from the log. Leap is `Creator.update` with `EpochOrder.reachable`.

Assumed: what a member has ordered is in its log before it counts as ordered (`Ethereal.record`), the log keeps all epochs of the view, and a unit can be had while another correct member that is up holds its epoch. Not in the models: the votes on units inside an epoch, an epoch that is taken only in part, damaged logs, the change of view, and how long anything takes.
