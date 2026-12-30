# ADR-0016: Joining a CHOAM chain and catching up

## Status

Implemented; provisionally accepted by the owner on 2026-12-25, review to come. Two points below were decided by the owner on 2026-12-23 (PR 119 decisions 2 and 4). They are marked where they appear.

The section on forming a genesis was replaced by ADR-0020 on 2026-12-25.

## Context

A CHOAM chain is a linear log of blocks. Each block is certified by the committee of its view, and the certifications sign the header of the block. A node that starts with no state has to find the chain, establish which blocks the members hold, check every certification back to genesis, and only then apply anything. A node that has state and has missed blocks has to get them from the members.

Gossip is not enough for either. Members gossip a block for a bounded number of rounds, and a full pending queue refuses blocks, so a missed block does not come again by itself. Gossip can also bring a node forged blocks, of any height if it is not yet in a view, and of later views if it is. A joining node has no committee to check them against when it first hears them, so it cannot tell a forged block from a genuine one, or a genuine block that is long past from the head.

This ADR records how the code handles four things: what the header of a block commits to, how a node without state joins, how a running node fetches what it missed, and when a genesis block is formed. Sources are `choam/src/main` and the tests named below.

## Decision

### What the header of a block commits to

A block is identified by the digest of all of its bytes, its hash. The header names the body in a field called `bodyHash`. That field is the digest of the whole block with its header cleared, so it covers the field number of the body as well as the body's bytes. The kind of body is therefore part of what is certified.

Certifications sign the bytes of the header only (`Committee.validate` passes `block.getHeader()` to the verifier). The check that the body is the one the header names is made separately, by `HashedBlock.hasOwnBody`. It requires that a body is set and that its hash equals `bodyHash`. The acceptance paths reach this check or compare whole block hashes: gossip (`CHOAM.hasOwnBody`), `Committee.validate`, and the join, which compares the block hashes the members vote on.

The reason for the change is that the bytes of one kind of body can parse as another. An `Executions` body parses as a `Checkpoint`, and a `Reconfigure` as an `Assemble`. Before the change, the header named only the digest of the body's bytes, so a faulty member could take a certified block, re-type its body, and have it accepted under the same header. Unknown fields are covered as well: an unknown field in a block changes the hash, and an unknown field in a header fails the signature check.

Genesis blocks follow the same rule. The `initialize` transactions and the `foundation` of a `Genesis` body are inside the body, so they are inside `bodyHash`. A genesis block is accepted only if a quorum of its founders has certified it, checked by `Committee.isCertifiedGenesis`.

Block hashes of blocks created before this change do not change, since they are the hashes of their own bytes. What changes is the `bodyHash` in every header created after it.

### How a node without state joins

A block heard is no reason yet to join from a checkpoint, as the group may still be at its first one. So before it first joins, the node asks all other members for the chain (`CHOAM.askForChain`), and goes on from the genesis if that is enough (see "Forming a genesis"). It asks them one after another, and stops as soon as the answers settle this (`ChainReports.isSettled`). If they do not say that the group is at its start, it joins as follows.

A node with no state enters RECOVERING when `CombinerFSM` finds a block heard by gossip. `CHOAM.recover` requires that the node has no head (`requireRecoverable`), starts a `JoinAttempt`, and records the heard block in `lastHeard`. The join then runs in four steps.

1. Election of the anchor (`AnchorElection`). After one gossip duration, the node asks a sample of members (`bftSubset` of a random point, without itself) for their latest checkpoint, with a request for height `ULong.MAX`. Each answer carries the genesis block, the latest checkpoint and its view, when the member has them. `Votes` counts them. A genesis is elected when more than `t` answers name it, where `t` is the tolerance level of the context. A checkpoint is elected when more than `t` answers name it or the block before it, since a checkpoint names its predecessor by hash. A checkpoint offered with a view that its header does not name is not counted. If some answer carries a checkpoint and none is elected, the vote is taken again, up to 10 attempts (`MAX_ATTEMPTS`). The owner's PR 119 decision 4 (2026-12-23) asked for more than `f` matching votes for the checkpoint and its view; the code's threshold is more than `t`, the tolerance level, which is the same number of faults.

2. Climbing above the checkpoint (`AnchorElection.climb`). From the elected checkpoint, the node asks members for the blocks in the window of 100 heights above it (`WINDOW`), with a Bloom filter that holds nothing, and their latest checkpoint in the same round. A block counts as held when more than `t` members hold it. The anchor is the highest block held that way. If the highest is the top of the window, the climb starts again from it. If more than `t` members have a checkpoint above the anchor, the members have moved on and the vote is taken again. The node asks the same window again until at least `2t + 1` members have answered, for up to 10 rounds (`MAX_ROUNDS`). After that it elects the anchor if more than `t` members answered, and fails otherwise.

3. Synchronizing (`Bootstrapper`). From the anchor, the node samples members again for their state at the anchor height. It resolves the genesis by the same more-than-`t` rule, elects the checkpoint, fetches the blocks between the checkpoint and the anchor, and fetches the view chain from the checkpoint's view down to genesis. Retry limits are 5 attempts for the anchor and the view chain, and 10 for sampling. A node with a stored genesis block takes that genesis as the chain and refuses any other.

4. Certification (`ChainCertifier`). Before anything is applied, every block from the checkpoint (or from height 1, without one) to the anchor is checked against the committee of its view. Genesis is checked with `Committee.isCertifiedGenesis`. Each later block is checked with `validate`, and a reconfiguration changes the committee for the blocks after it. The view chain is checked from each view to the one before it, down to genesis. Blocks without enough certifications are asked for from the members, in ranges of up to 99 heights. A certification is kept only for the same block hash. After 5 rounds in which no member adds one, the join fails. Genesis is elected by votes and every later block is linked to it by hash, so no block is applied on the word of one member. This is the certification of the view chain down to a known genesis that PR 119 decision 4 asked for before a release.

When a join fails, `CHOAM.resynchronize` discards what the attempt stored above the applied head, keeps only the newest block heard, and returns the node to RECOVERING. If no later block is heard within `synchronizationCycles` rounds, the node tries again from the last block it heard, so that it also joins a chain that makes no blocks. When the number of attempts reaches `maxSyncAttempts` (default 10), the node fails: `onFailure` is completed and it stops. This is the owner's decision of 2026-12-23 (PR 119, decision 2), which keeps the rule that a failed bootstrap stops the node.

A heard block that is later than the anchor is queued as a pending block. It is applied only after synchronizing and certification. A node never joins from a block it has only heard of.

### Forming a genesis

The founders form it, who are named in the configuration of the group, and no other member does. See ADR-0020. A member that hears no block asks the others for the chain, and joins it once a quorum of the founders has certified the genesis that they report, or more than `t` of them report the same one, and once they have made a checkpoint. While the founders are at the first one, which is the block after the genesis, the member goes on from the genesis instead. It waits and asks again if there is neither.

The genesis data is deterministic: `BlockBuilders.toGenesisData` derives each signature from the nonce, the content and the index, and `Mutator.resourcesFrom` writes a fixed entry time.

### How a running node fetches the blocks it missed

A node with state can miss blocks: a block dropped by gossip, or one refused by a full queue. `CHOAM.handleStallDetected` asks the `MissedBlocks` component to fetch them when the node has an applied head. A joining node that is short of a block does the same from `failUnlessAdvanced`, and it does not fail the join until the members asked have had a chance to answer (`cameUpEmpty`).

`MissedBlocks` asks a random sample of members, without itself, for the blocks from the head plus the window, down to the head plus one. The window starts at 100. It is halved after an empty round, and doubled after a reply that is taken. Rounds back off from the gossip duration up to 10 seconds. There is no new message type: the request is the existing `fetchBlocks`.

A member that was cut off and comes back hears later blocks by gossip within a second. It does not wait then for a stall, nor for a round begun while it was cut off, whose calls can each take up to their 10 seconds not to be answered: while only later blocks are pending, `BlockProcessorImpl` tells so about twice a second, and `MissedBlocks.askInContact` drops the round under way and asks all members of a new sample at once. If none has the block it does so again after 1, 2, 4 and more seconds, as anybody can send a block for which there are none below. What still comes of a round that was replaced does not count. The time matters as this member may have a seat in the next committee, and joins it only once it has the block that begins its choice. Until December 2026 it often missed it, and the committee then had a seat without a key (ADR-0017).

A reply is taken only if its first block follows the head by height and by previous hash, has its own body, and is certified by the committee at hand. Later blocks in the reply need only follow each other and have their own body. The consumer validates each block with the committee of the view it is then in. Found blocks are kept in their own queue, not in the pending queue, which others can fill. Before the first of them is applied, those after it that the committee at hand certifies, up to the next checkpoint or view, are stored with it, by one commit and a sync: each commit waits for the disk twice, which was most of the time a node took to catch up. A node that stops in between executes them from its store when it starts again. Blocks that are in the store when their turn comes, as after a join, are not written again. A block the consumer refuses is dropped with the rest of its reply, and the members are asked again after 500 ms. The consumer remembers a refused block by its whole content and not by its block hash, because a copy without its certifications has the same block hash as the certified one.

A member answers `fetchBlocks` and `fetchViewChain` only when it has applied a head of its own. A joining node that has stored blocks but applied none does not serve them to others.

### Limits an operator needs

A member answers a block request with at most 100 blocks, the `max` that `CHOAM.fetchBlocks` passes to the store. A running node asks for 100 heights per request, and the joiner's election also asks for 100 heights per round.

A node with state catches up by `MissedBlocks` only from blocks that members still keep. Members keep the blocks since their last checkpoint but one (`OldBlocks`, through `BlockStore.gcFrom`), or more if they lack its state (ADR-0019). The older ones are removed on a thread of its own, so for some seconds after a checkpoint a part of them can still be there. The blocks since the last checkpoint but one are those of 171 to 342 views at the default `checkpointBlockDelta` of 170. A view ends after a number of rounds of the ordering, also in an idle group. With the defaults it takes about 7 seconds in a busy group, so the blocks of 20 to 40 minutes are kept, and about a minute in an idle one. Until December 2026 the default was 10, and a view took more than a minute, as the ordering had a gossip duration of one second. A group whose members may be away for longer needs a larger `checkpointBlockDelta`, which is part of its founding. A node further behind than that does not catch up by this path.

It says so: a member that is asked for a block it has dropped answers with the lowest one it keeps. When a node hears of this and none of its sample has the block, it asks all others in one round, for this block only. If nobody has the block and more than `t` have dropped it, `CHOAM.behindTheStores()` is not empty, and the node logs `Cannot go on from the store`. It goes on asking, since a member that is down may still have the block, and the signal ends when the head advances. That can be for one block only, as members keep all blocks that begin a view. The height in the signal is a hint, since a faulty member may have named it. Nothing is done to the store.

The default gossip duration is one second, which is also that of the broadcast of blocks. The ordering has its own, `ProducerParameters.gossipDuration`, of 250 ms while something is lacking (ADR-0025). The election waits at least one gossip duration per round.

Members of a committee rest while there is nothing to order, and then make a unit once a second (`Config.Builder.setSlowestPace`, zero for members that do not rest). An idle group of four uses a third less processor time so, and writes do not wait for it: the median was 1.4 to 1.6 s, and 2.2 to 2.4 s in groups that did not rest, measured in one JVM with pauses of up to 4 seconds between the writes. The next view of an idle group comes later, as a view ends after a number of epochs. While the next committee is chosen and in the last epoch, members do not rest. They then make a unit every 10 milliseconds (`Config.Builder.setFastestPace`), or sooner if more others are ahead than may be faulty, if messages arrive as fast, as they do while there is something to order. There is one exception: when the committees of six new attempts have had too few members (`ViewAssembly.isWaitingLong`, after 312 epochs or more), or no committee could be chosen in 448 epochs, all that is left is to wait for members to come. Everything written in these epochs is kept until the next view is entered. Measured in a group of four in one JVM, that was 40 KB for each member and epoch with 11 levels, and 95 KB with 33: over 20 GB a day without a rest, and 0.2 GB at rest, where an epoch takes 14 s and 37 s. The rest ends at once when the join of a member comes, and there is none while the committee chosen last has enough keys. A member that learns of another view of the membership makes haste for six more attempts, as those who came may have no seat in the committees chosen first. So a group whose membership keeps changing does not rest. A member that is started again does not know what was news to it, and may rest while the others make haste, which wakes it. What is delayed is a change for which members come back without a change of the membership, or for which none of these attempts seats enough of those present. Each further attempt then comes after 64 epochs at rest: about 15 minutes with epochs of 11 levels, 40 minutes with 33. There can be several such periods, as the next committee may again have too few of those who came back. What waits for the next view of an idle group waits longer:

- A member that joins from a checkpoint. `active()` is false until the next view, which takes about 7 seconds with the defaults in a busy group, and about a minute in an idle one. The time grows with the pace, `numberOfEpochs` and `epochLength`.
- A change of the committee after a member has left or been removed, and a member whose consensus has halted. The next committee is chosen at the beginning of a view, so one that is lost after that keeps its seat in the next view too: up to two views, or two minutes in an idle group and 14 seconds in a busy one. For that long a committee of four cannot lose another member and go on.
- The keys that the members of a committee sign with, which are new in each view.
- The next checkpoint, so the blocks that are kept are those of a longer time.

Any write wakes the members until it is ordered, so the views of a group are not longer while its writes follow each other without a pause. With pauses between them they are longer, up to those of an idle group.

## Consequences

### Positive

A joiner builds its state only from blocks that more than `t` members hold, and certifies them down to genesis before it applies them. A faulty member cannot make a joiner apply a block of its choosing. A running node that missed blocks catches up without a restart, and it never overwrites its own state with a checkpoint.

The header certifies the kind of body, so a re-typed body fails the same check on every path. Genesis is covered by that check, so it needs no separate rule.

### Negative

A joiner needs more than `t` members that hold the chain, and it waits while the chain grows. A joiner that does not join within the attempt limit stops, and an operator has to start it again.

### Invariants a change must not break

1. A block's `bodyHash` is the digest of the whole block without its header, and `hasOwnBody` refuses a block with no body. Reverting `HashedBlock.java` to its parent makes these tests fail: `JoinFromCheckpointTest.headerNamesTheKindOfTheBody`, `JoinFromCheckpointTest.aBlockHasABody`, `JoinFromCheckpointTest.aBlockHasNothingButItsHeaderAndBody`, `BlockGossipTest.dropsABlockOfAnotherKind`, `JoinerResynchronizationTest.aRunningNodeRefusesABlockOfAnotherKind`, and `JoinerResynchronizationTest.aRunningNodeRefusesABlockWithAnUnknownField`.
2. A genesis block whose body is re-typed is refused. `JoinFromCheckpointTest.initialViewMadeOfAGenesisBodyIsRefused` pins the case where the bytes of a genesis body are offered as a reconfiguration. `JoinerResynchronizationTest.joinsDespiteBlocksOfAnotherKind` and `joinsDespiteUnknownFieldsInHeaders` pass with or without the change, because the join already compares whole-block hashes. They guard against regressions only.
3. A joiner takes its anchor only from a block that more than `t` members hold. `JoinFromCheckpointTest.ignoresFabricatedAnchorChain` fails when one holder is enough. `JoinerResynchronizationTest.joinsAtTheHeadWhenAForgedLowBlockIsGossiped` covers a forged low block.
4. Every block a joiner replays is certified by the committee of its view. `ChainCertifier.check` covers each height from the checkpoint, or from genesis, to the anchor. `JoinFromCheckpointTest.asksAnotherMemberForMissingCertifications`, `asksMembersForCertificationsOfTheAnchor`, `asksMembersForCertificationsOfGenesis` and `JoinerResynchronizationTest.oneMemberThatStripsCertificationsDoesNotStopTheJoiner` cover the fetching of certifications.
5. A node with state does not synchronize over its state. `requireRecoverable` throws, and `JoinFromCheckpointTest.stallOfLiveMemberIsNotReportedAsRecovered` covers it. `aStalledNodeWithStateIsNotSynchronizedAgain` covers that a stall starts no recovery.
6. A block found by `MissedBlocks` advances the head and is validated before it is applied. `JoinerResynchronizationTest.aRunningNodeGetsTheBlocksItMissed`, `aRunningNodeAsksUntilItGetsTheBlocksItMissed` and `aRunningNodeGetsTheCertifiedCopyOfABlockItRefused` cover it, and `choam/src/test/java/com/hellblazer/delos/choam/support/MissedBlocksTest.java` covers the window, the refusals and a member that is back in contact.
7. A node that has applied no head serves no blocks. `JoinerResynchronizationTest.servesNoBlocksBeforeItHasAppliedAny` fails when the guard in `CHOAM.fetchBlocks` is removed.
8. A forged flood does not stop a joiner. `JoinerResynchronizationTest.aFloodOfForgedBlocksDoesNotStopTheJoiner`, `appliesMoreBlocksThanTheQueueHolds` and `aFloodAtOneHeightDoesNotStopTheJoiner` cover it.
9. The genesis data depends on its content only: `GenesisDataTest`. What else holds for a genesis is in ADR-0020.

### Upgrade effect

The `bodyHash` change is not compatible with earlier builds on an existing chain. Every block created after it has a different `bodyHash`. Builds from `main` never compare a body with the header's hash, so they accept blocks of this build and cannot refuse a re-typed body. `docs/UPGRADE_PROCEDURES.md` says that a chain made by an earlier build cannot go on with this build. A new chain starts from an empty block store on every member, and every founder runs the same build with the same genesis data. Members of earlier builds that are not founders must be upgraded too, since they accept blocks they should refuse.

The join and catch-up changes do not change any block or certification format. Whether a joiner of this build can join a chain of earlier members was not tested. Gossip knows blocks by their present hash only (`CHOAM.gossipAdapter`).

## Alternatives considered

Taking the anchor from the first block heard by gossip. Rejected. Gossip carries no author and no certification that a joiner can check, so the first block can be forged or long past. `AnchorElection` takes nothing from gossip except the fact that a chain exists.

Joining from the latest checkpoint that members report, with no climb. Rejected for a chain that grows during the join. The climb is kept and bounded: at most 100 heights per round and 10 rounds. An earlier climb that repeated without a bound starved a joiner on a busy chain in the test harness.

Putting fetched blocks in the pending queue. Rejected. Forged blocks can fill the queue and keep a genuine block out, so found blocks have their own queue.

Sharing the pending queue by sender. Rejected. Gossiped blocks name no author, so one sender's blocks cannot be kept apart from another's. The gossip buffer does share its room by the member that brought a message.

Letting a node with state synchronize from a checkpoint. Rejected. Synchronizing overwrites the state, so a node with state would lose what it applied.

Hashing only the initial view as the genesis body hash. Rejected and removed. That form did not cover `initialize`, so the transactions of a genesis could be swapped under valid certifications. Its tests were dropped with it, since no chain needs an upgrade path (the owner's statement). The whole-block hash replaces it.

A separate header field for the kind of body. Rejected. It is a protocol change for something the body hash can cover without one: the hash already includes the field number of the body.

Forming a genesis when the members report no chain. This was the rule until ADR-0020. No answer of the members shows that there is no chain, so who forms one is no longer left to it.

Re-selecting the seat of a member that has no consensus key. Considered and deferred. The owner accepted the rule as built on 2026-12-23, and filling such a seat again is a separate design. Only a next committee that cannot form is selected again. See ADR-0017.

## References

- `choam/src/main/java/com/hellblazer/delos/choam/support/AnchorElection.java`
- `choam/src/main/java/com/hellblazer/delos/choam/support/Votes.java`
- `choam/src/main/java/com/hellblazer/delos/choam/support/JoinAttempt.java`
- `choam/src/main/java/com/hellblazer/delos/choam/support/Bootstrapper.java`
- `choam/src/main/java/com/hellblazer/delos/choam/support/ChainCertifier.java`
- `choam/src/main/java/com/hellblazer/delos/choam/support/MissedBlocks.java`
- `choam/src/main/java/com/hellblazer/delos/choam/support/HashedBlock.java`
- `choam/src/main/java/com/hellblazer/delos/choam/support/CombinerFSM.java`
- `choam/src/main/java/com/hellblazer/delos/choam/Committee.java`
- `choam/src/main/java/com/hellblazer/delos/choam/GenesisExchange.java`
- `choam/src/main/java/com/hellblazer/delos/choam/support/BlockBuilders.java`
- `sql-state/src/main/java/com/hellblazer/delos/state/Mutator.java`
- Tests under `choam/src/test/java/com/hellblazer/delos/choam/`: `support/JoinerResynchronizationTest.java`, `JoinFromCheckpointTest.java`, `BlockGossipTest.java`, `GenesisDataTest.java`, `support/MissedBlocksTest.java`, `support/CombinerFSMResynchronizationTest.java`
- Commits on this branch: `4a754d83` (refuse a block whose body is not the one its header names), `5e7d65e5` (the header's body hash covers the kind of body), `28484795` (upgrade notes for the body hash), `a9c213d2` (a running node fetches the blocks it missed), `d70bd23a` (join from what the members hold), `62d61f4d` (count only members that hold the chain when electing), `02887dc4` (one faulty member cannot stop a join), `fdc5d2f9` (join while the chain grows and under a flood), `58aba876` (ask again when an attempt fails, and sample every ring), `af2669ed` (a malformed checkpoint does not stop the election).
- `docs/UPGRADE_PROCEDURES.md`, section on forming a new chain.
- ADR-0004 (consensus design), ADR-0017 (member selection) and ADR-0020 (the founders).

## Measurements

These figures come from the design and review notes for this work, made on the conditions named. They are test-harness figures, not production figures, and they were not all rerun for this ADR.

A joiner joined a chain in which a block was made every 10 ms and gossiped every 5 ms. `JoinerResynchronizationTest.joinsWhileTheChainGrows` and `joinsWhileTheChainGrowsAndIsCollected` pass with this, and both fail when the climb is restored to its earlier unbounded form.

A flood of 2000 forged blocks from one member did not stop a joiner (`aFloodOfForgedBlocksDoesNotStopTheJoiner`).

Reverting `HashedBlock.java` to its parent made six of the tests named in invariant 1 fail, and the joins-despite tests passed both ways.

The choam module suite was run on the branch at `a9c213d2`: 929 tests ran, and one failed, `VersionCompatibilityMetadataTest.testVersionRollback`. Repeated 10 times, that test failed 1 time with the change and 2 times without it. It did not submit again what a view change had cancelled. With that corrected (`e82b2eda`), the suite passed at `3bf60589`: 929 tests, none failed, 5 skipped.
