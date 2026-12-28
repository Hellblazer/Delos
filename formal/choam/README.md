# Is there one certified chain through changes of the committee?

[CertifiedChain.tla](CertifiedChain.tla) has four correct members and a faulty one. Three correct members and the faulty one form the committee. The last block of a view names the next committee, which seats either `c` or the newcomer `d`. The newcomer starts without state. The faulty member signs every block that anyone can think of.

**Result.** Of two correct members, what one has applied is a prefix of what the other has (OneChain). In the end every correct member that can be reached has the whole chain (AllGetIt). The model also implements [shared/Chain.tla](../shared/Chain.tla), which later models use in place of this one.

This rests on two results shown elsewhere or assumed. Seats of a view order the same things, as in [shared/Order.tla](../shared/Order.tla). A seat that starts again goes through the same order, and signs what it signed before, see [SignedNotes](../recovery/SignedNotes.tla).

| Configuration | Changed | Result |
|---|---|---|
| ChainSafe | five blocks, two changes of the committee | OneChain holds |
| ChainCrash | four blocks, one stop and start of a seat | OneChain and shared/Chain hold |
| ChainLive | four blocks | AllGetIt holds |
| ChainCutOff | five blocks, `d` is never reached and has no seat | AllGetIt holds for the others |
| ChainOneSignature | one signature makes a block valid, not T + 1 | OneChain is violated |
| ChainOneVote | the newcomer takes the word of one member, and a forged genesis block with it | OneChain is violated |
| ChainTwoOrders | seats do not share one order | OneChain is violated |
| ChainGoesOn | seats make blocks after the last one of the view, and signatures count for any view | OneChain is violated |
| ChainGoesOnOwnKeys, ChainAnyKeys | only one of those two | OneChain holds, so either rule is enough here |
| ChainWithoutMake, Take, Join | one fairness condition | AllGetIt is violated |
| ChainReachSigns | | shows that the newcomer gets a seat and signs |

Run by hand, as they take one to seven minutes each: ChainSafe with a crash as well, and AllGetIt for five blocks, once with either next committee and once with a crash. All hold. In ChainLive and in the run with a crash the next committee always seats the newcomer, in ChainCutOff never.

## What stands for what

Java at `0149f59e`, in `choam`.

| Model | Java |
|---|---|
| Add, Make | `Producer.create`, `processTransactions`, `reconfigure` and `sign` |
| Stops | `FinalBlock` |
| Valid, with Needed | `Committee.validate`, more than `toleranceLevel` signatures |
| OwnKeys | the consensus key of a seat is new in each view, and `CHOAM.validateAndAcceptBlock` compares the view in the header |
| Take | `CHOAM.validateAndAcceptBlock`, for blocks from gossip and from `MissedBlocks` |
| Join, with Votes and Certified | `AnchorElection`, `Votes` and `ChainCertifier` |
| Fairness of Make | consensus goes on, which step 1 has not shown yet |
| Fairness of Take and Join | gossip that goes on, and a member that asks until it is level |

`JoinFromCheckpointTest.ignoresFabricatedAnchorChain` fails when one holder is enough, as ChainOneVote does.

## Not in this model

A newcomer takes a block with everything below it in one step. How it elects a checkpoint, and gets blocks while others drop them, is in the model below. Neither are checkpoint blocks made by the seats, a member that lost its records or its store, the forming of the genesis block, a next committee that too few members join, and the last block of a view that only some members get. [CommitteeRestart](../recovery/CommitteeRestart.tla) and [NextCommittee](../recovery/NextCommittee.tla) cover parts of the last two. In a view the seats have one faulty member of four, and members of the committee change by one seat.

# Does a newcomer pick a block that it can join from, while the chain grows?

[Joining.tla](Joining.tla) has a member without state, three correct members that go on making blocks, each at its own pace, and a faulty one that claims what it likes. Members drop the blocks below the checkpoint before their latest one. The newcomer elects a checkpoint, climbs to the highest block that enough members hold, elects the checkpoint below that block, fetches what lies between, and then follows the chain.

**Result.** What it elects is always of the chain (OfTheChain), and what it applies has no gap (NoGap). What it is about to fetch had not been dropped by all members when they were asked (CanBeFetched). Once the chain stops growing for a while it joins (Joins), and it ends level with the others or too far behind to follow (LevelOrBehind). JoinReachBehind shows that the second does happen: members can move on by two checkpoints between the join and the next block. [ADR-0016](../../docs/adr/0016-choam-joining-and-catching-up.md) gives this as a limit for a running member.

| Configuration | Changed | Result |
|---|---|---|
| JoinSafe | six blocks, a checkpoint at every second one | OfTheChain, NoGap and CanBeFetched hold |
| JoinSafeOften | five blocks, a checkpoint at each | the same hold |
| JoinLive | three blocks | Joins and LevelOrBehind hold |
| JoinOneVote | the word of one member is enough | OfTheChain is violated |
| JoinKeepsNone | members keep only what is above their latest checkpoint | CanBeFetched is violated |
| JoinNoRevote | no new vote when the members have moved on | CanBeFetched is violated |
| JoinWithoutMine, Grow | one fairness condition | Joins, LevelOrBehind are violated |
| JoinReachBehind, JoinReachAgain | | show a newcomer left behind, and one that starts again |

Run by hand: JoinSafe with seven blocks, JoinSafeOften with six, JoinLive with four and with five (165 s). All hold. JoinKeepsNone and JoinNoRevote have six blocks and a checkpoint at each. With a checkpoint at every second one, neither shows a violation up to seven blocks.

Java at `0149f59e`: Vote is `RecoveryCoordinator.buildSyncState`, Elected is `Votes.electCheckpoint`, Claim and Climb are `AnchorElection.climb`, Base is `Bootstrapper.resolve`, Again is `CHOAM.resynchronize`, Follow is `MissedBlocks`, and Lowest is `BlockDispatcher.collectBelow`.

Assumed: the three correct members can be reached, and the newcomer tries as often as it needs. The Java stops after `maxSyncAttempts`, 10 by default. The state of a checkpoint is taken to be there as long as its block is, and certifications are left to CertifiedChain. Block 0 stands for the checkpoint that members begin with, and is dropped like any other, which the genesis block is not.

# Does a committee come to a next one?

[Assembly.tla](Assembly.tla) has a committee of four, one of them faulty. Its members propose the views they know, choose one, and pass on the joins of the members of that view. A slate closes once there are joins for a quorum of its seats. Members can learn of a second view at any time before the choice. That the committee agrees on the choice and on the slate is shown in [NextCommittee](../recovery/NextCommittee.tla), so here the ordered input is read once for all.

**Result.** With three of four members of each view joining, a view is chosen and the slate closes (Closes). When all correct members have proposed the newer view, that one is chosen (NewestIfKnown). With two of four a view is still chosen (AssemblyFewChooses), and the slate never closes (AssemblyFew). The [threat model](../../docs/SECURITY_THREAT_MODEL.md) gives that as a limit.

| Configuration | Changed | Result |
|---|---|---|
| AssemblyLive | | Closes, NewestIfKnown and EnoughKeys hold |
| AssemblyFewChooses | two members join | a view is chosen |
| AssemblyFew | two members join | Closes is violated |
| AssemblyOfferOnce | what is lost at the end of an epoch is not offered again | Closes is violated |
| AssemblyVoteOnce | one vote only | Closes is violated |
| AssemblyWithoutPropose, Relay, Rest | one fairness condition | Closes is violated |

Java at `0149f59e`: Propose and Relay are `ViewAssembly.offerAgain` and `joined`, Vote is `vote` with `newEpoch`, Choice is `mostProposed`, Taken is `relayed`, Need is `required`, and Close is `complete`.

Assumed: consensus goes on, and what is offered again and again gets ordered at some time. The waits of some epochs before the slate closes are left out, so a slate can close with a quorum of joins or with more. Joins of a faulty member are not counted. A member that restarts during the assembly is not in the model.

# Do the members sign one checkpoint?

A view can begin with a checkpoint. In [Checkpoints.tla](Checkpoints.tla) three correct members and a faulty one each make it from their own state and sign it. A member can be slower than the others, who then go on without it, and it can be killed or lose power at any step.

**Result.** A correct member signs only a checkpoint of the state after the block that began the view (RightState), and only one (SignsOne), so that no two can be certified (OneBlock). That also holds if a state that was rebuilt gives a checkpoint of other bytes. If the bytes are the same, all correct members get the checkpoint block (AllHaveIt), whether the faulty member signs or not.

| Configuration | Changed | Result |
|---|---|---|
| CheckpointSame | | RightState, SignsOne, OneBlock, NotRefused and AllHaveIt hold |
| CheckpointBytes | a rebuilt state can give other bytes | RightState, SignsOne and OneBlock hold |
| CheckpointLooksOnce | having made a checkpoint, a member does not look whether it has the block by then | RightState is violated |
| CheckpointSignsAgain | other bytes, and a member neither notes its checkpoint nor refuses to sign a second | SignsOne is violated |
| CheckpointReachGoneOn, CheckpointReachNoted | | show a member overtaken while it makes its checkpoint, and one that uses the checkpoint it noted |

Two crashes in the first two, one in the others.

Java at `0149f59e`: Look, Make and Choose are `Producer.firstCheckpoint` with `CheckpointBlockBuilder.createCheckpoint`, Sign is `ConsensusNotes.maySign`, and Send is the sync of the log before a unit leaves. No block is taken during Make because `Combine` is in CHECKPOINTING. Blocks that were being taken when it began are, see the next model.

Assumed: a member keeps the blocks it has taken, correct members have the same state after the same block, and making a checkpoint does not fail.

# Does every view get its checkpoint when they overlap?

A member makes one checkpoint at a time, and is in CHECKPOINTING meanwhile. The others can make that of the view without it, and end the view, before it is done. In [CheckpointTurns.tla](CheckpointTurns.tla) each of three views begins with a checkpoint, and the producer of the next one wants its own while the member still makes the last.

**Result.** The producer waits until the member is done. It then makes its checkpoint, or goes on with that of the others if it has come (Starts). Only one is made at a time (OneAtATime), and none for a view that is over (OnlyWanted). The member fails if an error keeps the producer from starting, and for no other reason (FailsOfAnError). Before, the exception was only logged, and the producer stayed where it was for the whole view (TurnsBefore).

| Configuration | Changed | Result |
|---|---|---|
| TurnsHold | | all four hold, with one error |
| TurnsBefore | no wait, and an error is lost | Starts is violated |
| TurnsErrorLost | only an error is lost | Starts is violated |
| TurnsNoWait | no wait, and an error fails the member | FailsOfAnError is violated: an overlap is enough |
| TurnsTwoSteps | the member can leave OPERATIONAL between looking and beginning | FailsOfAnError is violated |
| TurnsUnwanted | one that has waited does not look whether the checkpoint is still wanted | OnlyWanted is violated |
| TurnsReachMeets | | shows a producer that wants a checkpoint while another is made |

| Model | Java |
|---|---|
| member, Finish | `Combine` in OPERATIONAL, CHECKPOINTING and PROTOCOL_FAILURE, `finishCheckpoint` |
| Without, IsWanted | `Producer.firstCheckpoint` |
| Begin, Ready | `CheckpointBlockBuilder.begin` and `beginIfOperational` |
| Throws | `orFail` in `Producer`. Before it, the thread that `Producer.start` begins logged the exception and ended |
| Take, NextView | the blocks of the view, applied by `BlockConsumer`, and `ReconfigurationCoordinator.reconfigure` |

Java as of the change that added this model. Assumed: making a checkpoint takes a finite time, and the views go on without the member if they have to. If they don't, the producer still gets its turn. The checkpoint that a member makes when it applies the block of the others is not in the model, as it does not go through `Combine`.

# Do the founders agree on one join of each founder?

The founders of [ADR-0020](../../docs/adr/0020-named-founders.md) countersign each other's joins, and a join that a quorum has countersigned is fixed. In [FixedJoins.tla](FixedJoins.tla) one founder of four is faulty. It has two joins, countersigns both, and tells each founder what it likes. The correct founders ask each other over and over.

**Result.** No two correct founders fix different joins of one founder (OneFixed), and each countersigns one (OneEach). A join that is fixed for one correct founder gets fixed for all (FixedForAll), and so does one that has a quorum of countersignatures spread over the correct founders (EnoughHeld).

| Configuration | Changed | Result |
|---|---|---|
| FixHolds | | all four hold |
| FixAnyCounts | a founder counts for every join it has countersigned, not only for the first one seen | all four hold |
| FixFirstOnly | a quorum that comes with a join does not count by itself | FixedForAll is violated |
| FixSmallQuorum | two countersignatures are enough, not three | OneFixed is violated |

Java at `63722c27`: Take is `GenesisExchange.take`, and Answer is the answer of another founder to `FoundingQuery`. FixAnyCounts shows that agreement does not need the rule of the first join. The Java has it to bound the joins it holds.

Assumed: signatures cannot be forged, and correct founders reach each other in the end.

# May a founder that comes late go on from the genesis?

A member that starts from the genesis needs the block after it, and the others drop early blocks as they go on. In [LateFounder.tla](LateFounder.tla) two of three correct founders and a faulty one have made the genesis. The third comes later, asks how far the others are, and starts from the genesis or joins as a new member does.

**Result.** When it starts from the genesis, another correct founder has not dropped a block yet (NotAlone). If a founder can lag far behind the group, that one may itself lack the next block, and then both are left behind (LateBehind). ADR-0020 gives this case and what to do. If the group moves together, the late one can always go on (CanGoOn).

| Configuration | Changed | Result |
|---|---|---|
| LateFresh | | NotAlone holds |
| LateTogether | a quorum has each block before the next one is made | NotAlone and CanGoOn hold |
| LateBehind | | CanGoOn is violated |
| LateOld, LateOldNoneFaulty | answers count however old they are, also with four correct founders | NotAlone is violated |
| LateReachSeat | | shows a founder that starts from the genesis after the first checkpoint |

Java at `63722c27`: Start is `GenesisExchange.onset`, as `CHOAM` uses it, and Says is the checkpoint in `FoundingAnswer`.

Assumed: no block is made between an answer and its use (Fresh). The Java takes answers of the last 5 seconds or 10 gossip rounds, so there this is a matter of time.

# Does a member keep the key of its next seat over a crash?

A member makes a new consensus key for each view, and the block that ends a view names the key it is known by in the next. In [SeatKeys.tla](SeatKeys.tla) one member goes through three changes of view and can lose power between any two steps. Keys are on disk as soon as they are made. The block store is synced on its own.

**Result.** With the store synced before a new key is made, the member has its seat whenever the committee names a key that it offered (AlwaysSeated), and no key starts two logs (OneLog).

| Configuration | Changed | Result |
|---|---|---|
| SeatSyncFirst | | both hold, with three crashes |
| SeatNoSync | the store is not synced first, one crash | AlwaysSeated is violated |
| SeatNoSyncOneLog | the same, three crashes | OneLog holds |
| SeatKeepGiven | not synced first, but the keys offered in this view are kept on entering it | AlwaysSeated is violated |
| SeatNoCrash | not synced first, and no crash | both hold |

Java at `63722c27`: Rotate is `CHOAM.rotateViewKeys` with its `store.sync()`, Take and Enter are `ConsensusRecords` as the member is seated, and Restart is `StoredChain.restore`.

Assumed: what is synced is not lost, and the committee names only keys that were offered to it.

# Does a transaction execute once?

A transaction names the view it is submitted in ([ADR-0022](../../docs/adr/0022-a-transaction-executes-once.md)). The committee of a view puts only transactions of that view in its blocks, and each once. In [OncePerView.tla](OncePerView.tla) any transaction can be ordered in either of two views, at any time and any number of times, as a submitter offers it again and a faulty member orders what it likes. Two correct members go through what is ordered, each at its own pace, and can restart at any point.

**Result.** A transaction is in one block at most over both views (Once). The members make the same blocks (SameBlocks), and one that restarts makes the same again (OwnAgain). What was ordered in the view it names before the last block is in a block (NotLost).

| Configuration | Changed | Result |
|---|---|---|
| OnceHolds | two transactions, up to three ordered in a view | all four hold |
| OnceNotNamed | a transaction is taken in any view | Once is violated |
| OnceNotRemembered | a view does not remember what it has taken | Once is violated |
| OnceForgets | a member that restarts goes on where it was, without what it remembered | SameBlocks is violated |
| OnceReach | | shows a member with blocks in both views |

Java at `72c862cd`: Go is `Producer.processTransactions`, and Restart is the replay of the consensus log of the view.

Assumed: all correct members get the same order, and the log of the view is whole after a restart. Two valid signatures of one transaction, the time limits of the submitter and members that join are not in the model.

# When does a member say that the others have left it behind?

Members keep the blocks since their last checkpoint but one. A member that was down for longer finds the block after its head nowhere, and tells its application so. In [LeftBehind.tla](LeftBehind.tla) one member needs block 2, while the others make blocks, drop old ones, and can stop and start again. It asks a sample of them. Once one says that it dropped the block, it asks all others in one round. It tells its application if nobody asked had the block and more than t said that they dropped it.

**Result.** When it is told, a member that is up and still has the block has said in that round that it was itself behind, or did not answer (OnlyLaggards). At least one correct member has dropped the block (OneCorrect). If all correct members have dropped it and more than t of them stay up, the application is told (Comes). If one that has the block stays up, the signal is taken back (Back).

| Configuration | Changed | Result |
|---|---|---|
| LeftOnlyLate | three correct others, one stop | OnlyLaggards holds |
| LeftOnlyLateLiar | two correct others and a liar, one stop | OnlyLaggards holds |
| LeftHeld | three correct others, no stop | no member that is up has the block when it is told (NotWhileHeld) |
| LeftHeldCrash | the same, one stop | NotWhileHeld is violated: the one that has it was down when asked |
| LeftSampleOnly | the sample is enough, and all others are not asked | OnlyLaggards is violated |
| LeftOneCorrect | two correct others and a liar, one stop | OneCorrect holds |
| LeftComes, LeftComesLiar | three correct others and one stop, or two and a liar | Comes holds |
| LeftTakenBack | three correct others, one stop | Back holds |
| LeftReach | | shows that the application is told |

LeftHeldCrash is why the signal is a hint and the member goes on asking.

Java at `32ad4c34`: Ask is `MissedBlocks.adopt`, End is `MissedBlocks.nothingFound` with the choice of `everyone` in `round`, and the signal is `MissedBlocks.lowestKept`. The model was compared with the code by reading.

Not in this model: larger groups, changes of the view, whether a block is certified, the height that is given with the signal, and time.

# Do all seats get the last block of a view certified?

The seats of a view send each other their signatures on blocks directly (`BlockSignatures`), not through consensus. A message may be lost, and a member that stops and starts again has forgotten the signatures of the others. The first seat to have the last block certified leaves the view and answers no more. [DirectSignatures.tla](DirectSignatures.tla) has three correct seats and a faulty one that signs or does not, and two blocks.

**Result.** All correct members come to have the last block (AllHaveIt), even if each signature sent at once is lost. It takes both ways of asking: the other seats for signatures while they are there, and the chain of a member that has the block after that.

| Configuration | Changed | Result |
|---|---|---|
| SigsLive | no crash | AllHaveIt holds |
| SigsNotAsked | a seat does not ask for the signatures it lacks | AllHaveIt is violated |
| SigsNoChain | no block is taken from the chain of another member | AllHaveIt is violated |

With one crash (Crashes 1) it holds too, with 329,283 states. That run was done by hand on 2026-12-28 and is not part of the check, as it takes more than a minute.

Java at `25c1715f`: Arrives is `BlockSignatures.certify`, Ask is `ask` with `lacking` at the other seat, and Certify is the majority counted in `Producer`. Gone is a seat that has completed the view. Fetch stands for the ways in which `CHOAM` gets certified blocks from others. `BlockSignaturesTest` tests the exchange in Java.

Assumed: all seats make the same blocks, as consensus gives them one order, signatures cannot be forged, and what is asked again and again is answered in the end. That a signature leaves only once the log is on disk is in `SeatKeys` and `PushedVotes`, not here.
