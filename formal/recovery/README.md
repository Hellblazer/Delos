# When does a restarted member stop fetching?

[CrashRecovery.tla](CrashRecovery.tla) isolates one step of [RDR-005](../../docs/rdr/RDR-005-tla-formalization.md). A has just restarted at height 0. B can serve block 1. C has block 2 and starts later. The numbers are relative heights on one valid chain. No new consensus block, peer notification or independent request restarts the fetch loop.

**Result.** A can remain behind even after C returns. The old code runs another round after applying block 1. If that round is empty, it notices that the head advanced and cancels retries. The repair keeps retrying when the head came from its own fetch.

| Step | A's head | Old request marker | Repaired marker | C online |
|---|---:|---|---|---|
| Init | 0 | 0 | 0 | No |
| Fetch | 1 | 0 | 0 | No |
| Empty | 1 | Off | 1 | No |
| Return | 1 | Off | 1 | Yes |
| Thereafter | 1 forever or 2 respectively | Off | 1 after Fetch | Yes |

The three changes before the stalled state are necessary in this model. Only Fetch advances the head, only Empty switches off requests, and Return must eventually occur. Empty requires C to be offline. If C returns earlier, both rules can succeed.

## Java correspondence

Compare [the parent](https://github.com/Hellblazer/Delos/blob/06834cf1/choam/src/main/java/com/hellblazer/delos/choam/support/MissedBlocks.java#L219-L234) with [the repair](https://github.com/Hellblazer/Delos/blob/307bdaf6/choam/src/main/java/com/hellblazer/delos/choam/support/MissedBlocks.java#L259-L287). The later survey baseline already includes the repair.

* Init combines restart and the initial request. CHOAM changed from ask to [resume](https://github.com/Hellblazer/Delos/blob/307bdaf6/choam/src/main/java/com/hellblazer/delos/choam/CHOAM.java#L1174). The configuration flag represents that choice.
* Fetch combines a successful round, MissedBlocks.next, application and the consumer draining a one-block batch. The next call starts another round. The marker tracks the height to get past. It can lag the applied head.
* Empty represents nothingFound after advancement. Off (3, outside the height range) represents Java null. All advances in this slice are fetched, so the offered hash matches. Repeated empty rounds without progress leave the abstract state unchanged.
* Return combines C's restart, discovery and ability to serve. Network delays and timer ticks can leave all variables unchanged. See [the regression test](https://github.com/Hellblazer/Delos/blob/307bdaf6/choam/src/test/java/com/hellblazer/delos/choam/support/MissedBlocksTest.java) named aResumedNodeAsksUntilABlockComesAnotherWay.

CatchUp requires eventually reaching 2. Weak fairness of Return excludes permanent absence. Weak fairness of Fetch combines scheduling and successful service when a request stays enabled and a block is available. It imposes no obligation after cancellation. This assumes progress of the underlying transport. The model explores both early and late returns. It omits empty responses from an available holder, multiple-block batches, competing chains, consensus handoff and further crashes. Explicit unchanged steps allow waiting forever, so the result concerns temporal progress and says nothing about Java deadlock freedom.

## Replay

`./mvnw -Ptla -pl formal verify` runs both configurations with TLA+ tools 1.7.4 (TLC 2.19) and gets the same results. The state counts of the two are the same as well, see [the guide](../README.md). The commands below are those of the archived runs, which used TLC 2.16.

Use a JDK and set TLA_JAR to the absolute path of tla2tools.jar. From this directory run each command separately. The historical violation is expected.

```sh
java -Xmx256m -XX:+UseParallelGC -cp "$TLA_JAR" tlc2.TLC -workers 1 -seed 5 -fp 0 -dump Historical.states -config Historical.cfg CrashRecovery
java -Xmx256m -XX:+UseParallelGC -cp "$TLA_JAR" tlc2.TLC -workers 1 -seed 5 -fp 0 -dump Repaired.states -config Repaired.cfg CrashRecovery
```

CrashWithoutReturn and CrashWithoutFetch leave out one of the two fairness conditions, and each violates CatchUp. Fairness of Return stands for a holder that comes back, and that of Fetch for the timer that asks again and a network that delivers in the end.

For the archived fairness control, copy the module and Repaired.cfg to a temporary directory. Remove only the final conjunct `/\ WF_vars(Fetch)` from Spec in that copy. Repeat the repaired command without the dump option.

| 2026-12-25 run | Exit | Generated / distinct | CatchUp |
|---|---:|---:|---|
| [Historical](evidence/Historical.log.txt) | 13 | 15 / 7 | Violated after Return |
| [Repaired](evidence/Repaired.log.txt) | 0 | 17 / 8 | Passed |
| [Repaired without fetch fairness](evidence/Unfair.log.txt) | 13 | 17 / 8 | Violated by starvation |

All three finished in under one second each as reported by TLC (00s), with empty queues. [Repaired states](evidence/Repaired.states.txt) 7, 11 and 14 show the retry path through the empty round to height 2. [Historical states](evidence/Historical.states.txt) include both success and the stall. Dumps include duplicates. The first [sandbox attempt](evidence/Sandbox.log.txt) exited 255 before exploration because Java RMI could not listen. The successful invocations used the same checker with listener access.

TLC 2.16 cdddf55, JDK 25.0.3, jar SHA-256 `d532ba31aafe17afba1130f92410d9257454ff7393d1eb2fe032f0c07f352da5`. Logs omit process IDs, local paths and trailing whitespace. State dumps omit blank lines. Verify the archived inputs and outputs with `shasum -a 256 -c evidence/SHA256`. This experiment checks a bounded abstraction. It does not establish that a full cluster reaches the initial storage distribution.

# Can a member sign two blocks for one height across a crash?

[SignedNotes.tla](SignedNotes.tla) has one member of a committee, with the key of one view, that can crash between any two steps. A crash loses its memory and any part of the end of its log that was not synced. After a restart it goes through the view again, and may be led to a different block at any height.

**Result.** It never signs two, within 3 heights, 2 candidate blocks, 2 crashes and 1 loss of synced entries. Each of three safeguards is needed: without any one of them TLC finds two signatures for one height.

| Configuration | Without | Result |
|---|---|---|
| Notes | | DurableBeforeSend and NoContradiction hold |
| NotesSendFirst, NotesSendFirstDurable | syncing the log before a reply leaves | NoContradiction and DurableBeforeSend are violated |
| NotesUnchecked | looking at the notes before signing | NoContradiction is violated |
| NotesDamageAccepted | giving up the seat when synced entries are lost | NoContradiction is violated |

Actions and Java at `0149f59e`:

* Sign is `Producer.sign` with `ConsensusNotes.maySign`.
* Compose, Sync and Send are the replies of `Ethereal.processor`, which sync the log before they return.
* Restart is the constructor of `ConsensusNotes`, which reads the notes back.
* Damage with a refused seat is `DamagedLogException`.

The loss of synced entries is assumed to be noticed. The model has no units or votes of Ethereal, no other members and no change of view, and it says nothing about progress.

# Does a committee that stopped during a change of view go on?

[CommitteeRestart.tla](CommitteeRestart.tla) stops all members, with block 1, which ends the view, signed by a quorum and held by some of them. They start again in any order. There are four seats and a quorum of three, as in [RestartStallTest](../../sql-state/src/test/java/com/hellblazer/delos/state/RestartStallTest.java).

**Result.** All members get block 1, the same one, and the new committee makes block 2.

| Configuration | Conditions | Result |
|---|---|---|
| CommitteeFour | 4 members, any of them ahead, up to 1 without its records or store | OneChain and GoesOn hold |
| CommitteeFive | 5 members, one of them ahead, up to 1 without its records or store | OneChain and GoesOn hold |
| CommitteeFiveAny | 5 members, any of them ahead, up to 1 without its records or store | OneChain holds. GoesOn is not checked here, as it takes a minute |
| CommitteeWithoutEndView, -NewView, -Start, -Fetch | as CommitteeFour, and that one step need not ever be taken | GoesOn is violated by each |
| CommitteeTwoLost | up to 2 without them, which take no seat | OneChain holds, and progress is not claimed |
| CommitteeOneReseated | 1 without them votes all the same | OneChain holds |
| CommitteeTwoReseated | 2 without them vote all the same | OneChain is violated |
| CommitteeGivesUp | a member stops asking once enough others had no block (before 0.5.2) | GoesOn is violated, two members on each side of the change |
| CommitteeNoQuorum | up to 2 without them, no condition on the start | GoesOn is violated: fewer than a quorum can sign |

GoesOn needs four steps to be taken in the end. Start is an operator or a supervisor that starts the member again. Fetch is the timer that asks again, and a network that delivers in the end. EndView and NewView are members that keep sending their signatures until a quorum has them.

GoesOn is claimed only for starts with a holder of block 1 or a quorum that can still sign it, and with a quorum of the new committee that has its records. ADR-0019 gives the same limit.

Actions and Java at `0149f59e`: Start is `CHOAM.resume`, Fetch is `MissedBlocks` with its `resume`, EndView is the certification of the last block by `Producer`, with the notes of the model above, and NewView the first block of the next one.

Assumed: members crash and do not lie, all start in the end, a member asks until it is level, and block 1 reaches a member only by asking or by ending the view. The members of the next committee are chosen freely at the start. How they are chosen is not in this model.

# Do all members choose the same next committee?

[NextCommittee.tla](NextCommittee.tla) has two members of a committee read the same ordered input: proposals of views, ends of epochs, and joins passed on by others. The second may have just restarted, and know fewer views and fewer of the members that join. There are four members, one of them faulty, a majority of three, two views and up to two proposals by each.

**Result.** Both choose the same view and close the same slate, and a forged key is never taken. SameView and SameSlate hold by construction: the rules read nothing that differs between the two, as was found by reading `ViewAssembly`. NextKnownViews and NextOwnJoins show what a rule that does read more would do. The choice of the view and the slate are checked apart, as they share only the view chosen.

| Configuration | Conditions | Result |
|---|---|---|
| NextView | the choice of the view | SameView, NewestCounts and FoundByCorrect hold |
| NextSlate | the joins after the choice | SameSlate and GenuineKeys hold |
| NextKnownViews | a member counts only views it knows itself | SameView is violated |
| NextOwnJoins | a member takes a join if it can verify it itself | SameSlate is violated |
| NextOneRelay | one member that passes a join on is enough | GenuineKeys is violated |
| NextUnnumbered | an old proposal replaces a newer one | NewestCounts is violated |
| NextTwoFaulty | two faulty members of four | GenuineKeys is violated |

Actions and Java at `5356ac14`, all in `ViewAssembly`: Propose and Repeat are proposals that reach `assemble`, Epoch is `newEpoch`, the choice is `vote`, Join is `relayed`, and Close is `complete`.

Assumed: consensus gives both the same order and the same epochs, and signatures cannot be forged. Not checked: that a view is ever chosen or a slate ever closed, a restart in the middle of an assembly, and the number of keys that `required` asks for.

# Can a member crash while it replays its log?

[LogReplay.tla](LogReplay.tla) has one member of a committee that starts again and goes through its consensus log entry by entry. It can crash at any entry, and while it finishes what the log shows to have been left halfway. A faulty member offers it two units for one height. Going through the log is one step in SignedNotes and CommitteeRestart.

**Result.** The member never makes two units for one height, and never votes for two units of another member (NoContradiction). Once it is through the log, it knows all that it has said (KnowsWhatItSaid). If it stops crashing, it goes on to its last unit (GoesOn).

| Configuration | Changed | Result |
|---|---|---|
| ReplaySafe | | NoContradiction and KnowsWhatItSaid hold |
| ReplayLive | | the same, and GoesOn |
| ReplayAnswers | it takes units and answers during the replay | NoContradiction is violated |
| ReplayLeavesUnit | it drops a unit of its own that it had begun, and makes another | NoContradiction is violated |
| ReplayRewrites | a crash during the replay can cut the log where the replay was | NoContradiction is violated |
| ReplayReachTwice, ReplayReachFinish, ReplayReachOther | | show a second replay, a unit that is finished in it, and a vote for another unit than the one first held |

Two crashes, with three heights in ReplaySafe and two in the others. Run by hand: ReplaySafe and ReplayLive with three crashes, 39 s and 16 s, and both hold.

Java at `0149f59e`: Read and Finish are `Ethereal.restore` with `Adder.restore`, Talks is `Ethereal.isSilent`, Make and Output are `Adder.produce`, Send is a reply of `Ethereal.processor`, and the end of the log that was not synced is cut off in `FileConsensusLog`.

Assumed: a loss of synced entries is noticed, as in SignedNotes. Left out: commits, epochs, the votes of the others, and the blocks the member signs, which SignedNotes has.

# Can a restarted member stop asking for blocks too early?

[ResumedFetch.tla](ResumedFetch.tla) goes on from CrashRecovery. The chain has four blocks, some of which begin a view, and an answer can bring several. After a restart A asks for the blocks after its head until it has passed a block that begins a view and that it did not ask for. Such a block can also come from the records of a member that replays its log, before enough members are there to make another.

**Result.** A comes to the last block (CatchUp), as it also asks again by itself once it has made no progress for a time. The rule for the end of asking is not enough for this alone.

| Configuration | Changed | Result |
|---|---|---|
| FetchAsBuilt | | CatchUp holds |
| FetchRecordViews | A does not ask again by itself | CatchUp is violated |
| FetchOffered | nor this, and A stops at any block that it did not ask for (`307bdaf6`) | CatchUp is violated |
| FetchOld | nor this, and A stops as soon as its head has advanced (`06834cf1`) | CatchUp is violated |
| FetchReach | | shows a run in which A stops asking |

In FetchOffered, FetchOld and FetchReach no block that begins a view comes from records.

Java at `ba2af640`: Fetch and Apply are a round of `MissedBlocks` and `next`, Empty is `nothingFound`, and Ask is `ask` and `askWhileIdle`.

Assumed: the member with the last blocks comes back in the end, and a member that asks again and again gets an answer.
