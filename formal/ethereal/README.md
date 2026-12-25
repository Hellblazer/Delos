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

It covers one unit of one creator. The order of units and the change of epoch are the next models.
