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

Each round of the order has a leader (the timing unit). [LeaderVote.tla](LeaderVote.tla) takes one candidate. The units on the levels above it vote on it, and a member decides from the units it has.

**Result.** No two units lead to different decisions (OneDecision). A member passes over a candidate it does not have, and nobody makes that candidate the leader once the member is far enough to look for one (NoneWithoutIt). Members try the candidates of a level in the same order and stop at the first one undecided. Two members that choose a leader for the same round after the same rounds therefore choose the same one. This last step is an argument, not something TLC checks.

| Configuration | Changed | Result |
|---|---|---|
| LeaderSafe, LeaderSafeFive | committees of four and of five, f = 1 | both hold, up to 14 levels above the candidate |
| LeaderSmallQuorum | two parents and two votes are enough, not three | OneDecision is violated |
| LeaderOneVote | one vote is enough | OneDecision is violated |
| LeaderFewParents | two parents on the level below are enough | NoneWithoutIt is violated |
| LeaderEarly | a member looks for a leader two levels up, not three | NoneWithoutIt is violated |
| LeaderReachYes, LeaderReachNo | | show that a candidate is accepted, and that one is refused |

Java at `0149f59e`:

* Make is a unit as `Adder.validateParents` accepts it: a quorum of parents on the level below, one of them by the same creator. Any member may choose any such parents, so nothing here depends on who is faulty.
* Vote and Decides are `voteUsing` and `decide` of [UnanimousVoter.java](../../ethereal/src/main/java/com/hellblazer/delos/ethereal/linear/UnanimousVoter.java), and Common is its `commonVote`.
* FirstLevel is `FIRST_DECIDED_ROUND` of [Extender.java](../../ethereal/src/main/java/com/hellblazer/delos/ethereal/linear/Extender.java), and `absent` its step over a creator that has no unit on the level.

`ExtenderTest` and `ExtenderDeterminismTest` test the choice in Java, on fixed graphs.

The model covers agreement only. Progress, the order of the units below a leader, and the change of epoch are not in it.
