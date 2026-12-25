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

Run by hand, as they take one to two minutes each: ChainSafe with a crash as well, AllGetIt for five blocks, and AllGetIt for four blocks with a crash. All hold. In the runs for progress the next committee always seats the newcomer, except in ChainCutOff.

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

A newcomer takes a block with everything below it in one step. How it elects a checkpoint, and gets blocks while others drop them, is not in it. Neither are checkpoint blocks made by the seats, a member that lost its records or its store, the forming of the genesis block, a next committee that too few members join, and the last block of a view that only some members get. [CommitteeRestart](../recovery/CommitteeRestart.tla) and [NextCommittee](../recovery/NextCommittee.tla) cover parts of the last two. In a view the seats have one faulty member of four, and members of the committee change by one seat.
