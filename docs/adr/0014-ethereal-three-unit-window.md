# ADR-0014: Ethereal Three-Unit Window and Epoch Hand-Over

## Status

Implemented; provisionally accepted by the owner on 2026-12-25, review to come.

The owner decided the epoch rules in the Decision section on 2026-12-24: opening the next epoch on f+1 members' dealings, keeping an epoch live after a member has finished it, and what a halted member does. On 2026-12-28 the owner decided that a member which was told that it is too far behind, and has caught up, takes transactions again before the view changes. The owner asked for the three-height window to be built. The records do not show a separate acceptance of its final form.

## Context

Ethereal (`ethereal/src/main/java/com/hellblazer/delos/ethereal/`) is the asynchronous BFT consensus under CHOAM. Members produce units in epochs. A unit names its parents, and a receiver holds a unit until those parents are output.

Three problems led to this design.

A receiver accepted every unit of a creator whose signature verified, up to a per-epoch collection bound of 100,000 units. A creator can send units at heights far beyond what the receiver's DAG holds, and those units then occupy the waiting set for the rest of the epoch.

The time-based drop of waiting units (after `unitTimeoutMillis`) is gone. Commit 8bc9a097 keeps a waiting unit until its epoch closes, so memory is bounded only by how much a creator can hold. The window below is what bounds it.

Epoch opening was too loose. A bare epoch number in gossip used to open the next epoch, so any one member could move a receiver on. Now a bare number opens nothing except epoch 0.

A member that has published its share of an epoch's end must keep making units of that epoch. Otherwise a member still ordering the epoch may be left without a quorum of parents.

## Decision

### Window of three heights per creator and epoch

`Adder` accepts a unit of creator `c` in epoch `e` only if its height is below `firstMissing[c] + WINDOW`, with `WINDOW = 3` (`Adder.beyondWindow`). `firstMissing[c]` is the lowest height of `c` that the epoch's `Dag` does not hold. It advances as the DAG gains that height, and never moves back.

A unit beyond the window is not stored, not voted on, and not marked failed. It is deferred. Because the `Have` answer does not name it, gossip offers it again later. A unit inside the window whose round is not yet reached waits in `WAITING_ON_ROUND`, as before.

At most three units per creator wait in an epoch's `Adder`, and the unit a creator is waiting for always has room, whatever else the creator sends and in whatever order.

### Catch-up of a lagging member

A lagging member catches up by three routes.

The partner sends, for each creator, only the three lowest heights the receiver lacks (`Adder.missing`). Units further on are offered again on a later exchange.

Votes about a unit the member does not hold are stored and counted. When the unit arrives, `Adder.prevoteThenCatchUp` acts on the commits recorded before it. More than f commits are enough to link and commit the unit, so a lagging member can be brought forward by commits it already has, without waiting for a fresh quorum of prevotes.

A member which hears a peer name a later epoch asks for the next epoch with nothing of it held (`Ethereal.isOvertaken`, `nothingOf`). The peer then sends the dealings that open it.

### Epochs kept live

A member keeps epoch `e`, with its `Adder` and `Dag`, while it holds `e`. That is until it opens `e + epochsHeld`: `Ethereal.newEpoch` removes epoch `e - epochsHeld` when it opens `e`. `Config.epochsHeld` is 5 unless set otherwise, CHOAM sets 50, and it is to be the same for all members.

So a member that lags by fewer epochs than that can get all it lacks from the others, and catches up. In its gossip a member names the two newest epochs and the first it has not wholly ordered (`Ethereal.isNamed`), so a message does not grow with the epochs held. It answers for any epoch it holds.

A member can get units of an epoch before it makes units of that epoch itself. Its `Creator` ignores them then, and is given them again when it gets there (`Ethereal.insert`, `giveAgain`).

The share goes in a unit above `lastLevel()`, as no share at that level counts: a member that orders `e` before it makes its own unit there leaves that one empty. Once its share of the end of `e` is published (`Creator.epochDone`), a member keeps making units of `e` for up to `Creator.LEVELS_PAST_SHARE = 64` levels past the unit with the share. The count starts at the share because a member can order `e` long after `lastLevel()`, and the others need its units after that as well. These units carry no data. A member still ordering `e` needs a quorum of parents to publish its own share, and this is how it gets them.

A member which has left `e` has a round that follows the height that f+1 members have reached in the DAG (`Adder.follow`). A single member therefore moves the round at most one step past the honest members.

Preblocks of epoch `e+1` are held until every preblock of `e` has been delivered (`EpochOrder`). An epoch closed before all of its preblocks are ordered stops every epoch after it.

### Opening the next epoch

A member opens epoch `e+1` in one of two ways.

It deals its own first unit of `e+1`, which it makes after finishing `e` (`Ethereal.insert`, `retrieveEpoch(PreUnit)`).

Or more than f distinct members have sent a verified first unit of `e+1` (`Ethereal.epochFor`, `dealerOf`), where f is `Config.toleranceLevel()`. Each dealing must verify under its creator's key, come from a creator not already counted and not blacklisted, and be a height-0 unit of `e+1` carrying an epoch proof. Signatures are checked only until the count is reached.

A bare epoch number opens nothing except epoch 0 (`Ethereal.retreiveEpoch`). An epoch out of reach, `epochsHeld` or more after the first that is not wholly ordered here, is also counted separately (see halting below).

The rule rests on the number of distinct members, one of which is honest, and not on the epoch proof.

### Making units of the next epoch

To hold an epoch and to make units of it are not the same. A member makes units of epoch `e` only once it has wholly ordered epoch `e - epochsHeld + 1` (`Ethereal.mayEnter`). Until then it stays in the epoch it is in, where it goes on as before. Of a later epoch it takes and gossips the units, and votes on the first two of each creator only, as its round there does not move. It keeps the proof that lets it into them (`Creator.enter`). When it has ordered enough it goes on with the newest it may enter (`Creator.resume`). A member that halted because an epoch closed orders nothing more, so it goes no further than the epochs it could enter by then. One that is only told that others are too far on may still get what it lacks, order it, and enter epochs again.

An epoch ends by a quorum of members that have made units of it. By this rule none of those halts when the epoch after it opens. So no more than f members which keep to the rules lose an epoch, and with it their preblocks, in one view, however long the others are away. This needs a threshold key for which the shares of a quorum are necessary, as the default one is. Without the rule a halted member still helped to end epochs. With its help the others could go on until another member that was away had halted too. Too few were then left to certify a block, also the one that begins the next view, and a restart of all members did not help.

The price is that a group waits. With four members and one of them halted by a closed epoch, the other three are the quorum. While one of them is away nothing more is ordered. The group goes on when that member is back.

### Halted members

A member is halted when either of these happens:

An epoch closes before all of its preblocks were ordered here (`EpochOrder.closed`).

Or more than f members' first units of an epoch arrive which is `epochsHeld` or more after the first that is not wholly ordered here (`Ethereal.countFarDealers`). One of those members is honest, and has dropped the epoch this member lacks. Another may still hold it, so the member goes on asking for it until it drops the epoch itself.

On halting, `Ethereal` calls the action set by `whenHalted`, once for an epoch, with the epoch the member does not get past. While `Ethereal.isHalted` says so the member:

logs an error (`HaltWatch`, in `choam`). If an epoch closed before it was ordered here, no preblock of it or of a later epoch is produced. In the other case the member may still get what it lacks from a member that is less far on. Once it has ordered that epoch it has not halted any more, and takes transactions again;

answers new transactions with `UNAVAILABLE` (`Producer.submit`), so the session of the submitter offers the transaction to another member, or its content in the next view;

keeps taking part in gossip, and in the epochs it had entered in voting. In a later one it makes no units and votes on the first two of each creator only, until it may enter it.

The next view builds a new `Producer` and a new `Ethereal`, which take the member back. Resynchronisation inside a view is not built, and the member gets the blocks it lacks some other way.

### Memory bounds

Per epoch, the window holds at most three waiting units per creator, so the waiting set from the window is at most `3 * nProc`. The collection bound `MAX_COLLECTION_SIZE = 100,000` still applies to waiting units and to recorded heights, as a backstop.

A unit beyond the window is not allocated at all.

At most `epochsHeld` epochs are held. Their vote maps are bounded as described in ADR-0015.

The bounds above are read from the code. Resident memory was not measured. By calculation the units of one epoch take up to about 70 MB with full batches of 2 MB, four members and eleven levels.

## Invariants

A change must keep these true.

1. A unit at or beyond `firstMissing[c] + WINDOW` is not stored, not voted on, and not marked failed.
2. `firstMissing[c]` never decreases within an epoch.
3. At most `epochsHeld` epochs are held: the current one and those just before it.
4. A member opens `e+1` only by its own first unit after finishing `e`, or by more than f verified first units of `e+1` from distinct, non-blacklisted creators.
5. Preblocks of epoch `e` are delivered before any preblock of `e+1`.
6. A halted member signals once for an epoch. After an epoch that closed unordered it produces no preblock of that epoch or of a later one.
7. A member which has left an epoch moves its round only to the (f+1)th highest height in the DAG.
8. A member makes no unit of epoch `e` before it has wholly ordered epoch `e - epochsHeld + 1`.

## Tests that would fail if an invariant broke

The mapping below is by test name and body. No mutant was run for this ADR.

Invariant 1: `WaitingPerCreatorTest` (`eachCreatorAdvancesOnlyOnItsOwnOutput`, `votesAndMissingParentsDoNotSlideTheWindow`, `aHeightOutputOutOfSequenceDoesNotSlideTheWindow`, `futureHeightsLeaveRoomForTheMissingPredecessor`, `twoMembersOfSevenCannotFillTheRoomAnHonestUnitWaitsIn`). The partner's send bound is `HostileMessageTest.onlyTheHeightsThePartnerCanTakeAreSent`.

Invariant 2: `WaitingPerCreatorTest.aHeightOutputOutOfSequenceDoesNotSlideTheWindow`.

Invariant 3: `EpochKeptLiveTest.tellsItsCallerWhenAnEpochIsDroppedUnfinished`.

Invariant 4: `EpochDealingsTest.fMembersDealingsOpenNothingAndOneMoreOpensTheEpoch`, `aBareAnnouncementOpensNoEpoch`, `oneMembersDealingWithAForgedProofOpensNoEpoch`, `theDealersOfOneEpochAreNotCountedForTheNext`, `aMemberWhichFinishesAnEpochOpensTheNextAlone`.

Invariant 5: `EpochOrderTest.roundsOfTheNextEpochAreHeldUntilTheLastOfThisOne`, `anEpochClosedUnfinishedStopsAllThatFollows`.

Invariant 6: `EpochOrderTest.signalsTheEpochWhichHaltedItAndNoOther`, `EpochDealingsTest.aMemberLeftTooFarBehindIsToldOnceOnTheWordOfFPlusOne`, `EpochKeptLiveTest.aMemberToldTooEarlyThatItHaltedGoesOn`, and the choam test `HaltedMemberTest`, which shows the refusal and its end at a view change.

Invariant 7: `EpochLeftRoundTest.oneMemberAloneMovesItNoFurtherThanOnePastTheOthers`, `followsTheOthersOnceItMakesNoMore`.

Invariant 8: `EpochKeptLiveTest.aMemberMakesNoUnitsWhereItWouldHaltNext` and `theOthersWaitForAMemberRatherThanHaltASecond`, which fail without the rule, and in `sql-state`, with a committee in processes of its own, `RestartFromStoreTest.aCommitteeWithAHaltedMemberWaitsForAnotherThatIsAway`.

Catch-up: `WaitingPerCreatorTest.aDeferredUnitUsesCommitsReceivedBeforeItsParents`, `EpochDealingsTest.aLaggingMemberPullsTheDealingsAndLosesNoUnit`.

## Measurements

These came from a measurement harness that is not in the repository, run on 2026-12-24 on a laptop under heavy load. Seeds do not replay exactly. A stall is a live member that had not entered epoch e+1 after 60 full-mesh rounds. The counts are over 1,200 schedules in each of three modes (first, crash, Byzantine), n = 4, so 3,600 in all.

| Variant (commit) | Stalls out of 3,600 |
|---|---|
| Previous head (55545233) | 6 |
| Next epoch opened on f+1 dealings alone (6c50c45c) | 46 |
| Keep-live with the share fix (5f8be14c) | 0 |

Late laggards (one member receiving all of `e+1` and none of `e`), 200 schedules, n = 4: with keep-live and the share fix, all 200 completed `e` and none delivered `e` after `e+1`. Without keep-live, the head left a hole in 200 of 200.

A member cut off until others reached epoch 2, 3 or 4, 100 cases each: the member caught up in 63, 6 and 0 cases, and the halt signal fired in 37, 94 and 100 cases.

Window: on the branch before commit a486fcbe, 12 of 19 focused tests failed without the window and 1 failed without the catch-up. These were measured before the commit and were not re-run for this ADR.

## Consequences

A member holds at most three units per creator per epoch, so the window replaces the per-creator waiting share that an earlier commit (852d4f33) introduced. The DAG output of a creator sets how far its units may run ahead.

A member whose DAG has a gap at some creator's height does not take that creator's units beyond the window until the gap fills. A creator's later units therefore wait on its earlier ones.

Under the f+1 rule, a member that is alone at the end of an epoch waits for its own unit of the next epoch, or for f+1 dealings from others. The owner chose this rule over a threshold key.

Keeping epochs live means a member does more work for `e` after it has finished `e`, up to 64 levels past the last level, and keeps `epochsHeld` epochs in memory.

Upgrade effect. No `.proto` file changes in the commits listed below, so the wire format is the same. The rules do change which units a member accepts and which it sends, so members of one committee should be upgraded together. An old member that opens an epoch from a bare number, or sends units beyond the window, can run ahead of upgraded members (inferred; not tested in a mixed committee).

## Alternatives considered

Real threshold key for epoch proofs, as Aleph uses. Rejected for now. It needs key generation, redistribution of shares at each view change, and a new proof format. The owner did not rule it out for later.

Opening the next epoch on one valid dealing after the member has published its share. Rejected. Opening on one dealing makes the member a voter, not a dealer, so an unpublished member sees only one dealer. One Byzantine dealing sent to a published member, before any honest member has dealt, stranded an unpublished one in the harness.

f+1 opening without keep-live. Rejected, because the harness stalled in 46 of 3,600 schedules against 0.

Keep an epoch until every dealing of the next is seen. Rejected. A dealing does not show that its sender has ordered `e`, so this is not sound under f+1.

Keep an epoch live up to any height a peer names. Rejected. A lone Byzantine chain would make the bound unlimited. The bound used is the (f+1)th highest height.

Per-creator waiting share of the collection bound (852d4f33). Replaced by the window. No reason is written down. Inferred: a share does not tie what a creator may hold to what the DAG can use yet.

The value 3 follows the `Extender`, which decides a round at the earliest three levels above it (`FIRST_DECIDED_ROUND`). It is not a proof that a peer never lags further. Before the window was built, the lag was sampled in local runs with five members: over 24,485 comparisons the 95th percentile was 2, the 99th was 3 and the maximum 15. A unit further ahead is deferred and offered again, so a larger lag costs time and no unit.

Time-based drop of waiting units after five seconds. Removed on the owner's decision, following Aleph. In every measured run zero units were dropped by time. The time limit is no longer enforced, and `unitTimeoutMillis` is deprecated and has no effect.

Halting options. The owner chose: stop and log, and refuse new transactions until the view changes. Since 2026-12-28 this holds for a member that lacks an epoch for good. One that was told so by others, and orders the epoch after all, takes transactions again from then on. Rejected: stop and log only, which leaves clients with no signal; carry on with a gap, which the harness showed as holes in the output; keep an epoch until all members finish it, which needs every member's progress.

A halted member that goes on making units. Replaced on the owner's decision of 2026-12-27 by the rule under "Making units of the next epoch". Stopping only the members which have halted already was not enough: a second member could still halt in the epoch that the first had helped to end.

Accepting a bare epoch number from gossip, as before. Rejected: any one member can move a receiver on with it.

## References

Commits on this branch, oldest first:

- `a486fcbe` three heights of each creator beyond the DAG (window)
- `852d4f33` limit on what one creator holds waiting (superseded by the window)
- `8bc9a097` keep a waiting unit until its epoch closes (time-based drop removed)
- `d6a9257d` partner sends only the three lowest heights per creator (with the vote changes in ADR-0015)
- `97624e82` cap on levels a member makes after publishing its share
- `8999a8bb` keep an epoch live after this member is done with it
- `5f8be14c` keep making units after publishing the share of an epoch's end
- `ff008b38` preblocks of epochs produced in epoch order
- `1940fe6b` epoch begins told through `EpochOrder`
- `f351d70a` verify only the dealings still needed to open an epoch
- `6c50c45c` open the next epoch only on f+1 members' dealings
- `d7cf3ffd` ask for a far epoch only of the peer which named it
- `603eaa89` tell a member three epochs behind that it has halted
- `8d936b47` `Ethereal.whenHalted` signal
- `357ea0da` `Producer` decides the final preblock on its own queue
- `d2b051c6` halted member's producer answers `UNAVAILABLE`

Code: `Adder.java` (`WINDOW`, `beyondWindow`, `missing`, `prevoteThenCatchUp`, `follow`), `Ethereal.java` (`newEpoch`, `epochFor`, `dealerOf`, `countFarDealers`, `retreiveEpoch`, `mayEnter`), `EpochOrder.java`, `Creator.java` (`epochDone`, `enter`, `resume`, `LEVELS_PAST_SHARE`), `choam/.../Producer.java` (`submit`), `choam/.../HaltWatch.java`.

Related: ADR-0004 (CHOAM consensus design), ADR-0013 (Thoth BFT integration, format reference).
