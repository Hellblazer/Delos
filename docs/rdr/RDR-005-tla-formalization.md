---
title: "Formalizing Delos in TLA+ with restart and recovery as the pilot"
id: RDR-005
type: Architecture
status: accepted
priority: medium
author: Codex
reviewed-by: self
created: 2026-12-25
accepted_date: 2026-12-25
related_issues: [Delos-auj0, Delos-dw6r, Delos-d44, Delos-m0um, Delos-xl0d, Delos-p11h]
---

# RDR-005: Formalizing Delos in TLA+ with restart and recovery as the pilot

**Decision requested.** Adopt small, executable TLA+ specifications for Delos protocols, checked by an optional step of the build. TLA+ is a language for describing how a system may move from state to state, and TLC is the program that tries all such moves within set bounds. The pilot modelled the restart of a stopped committee, the group of members that certifies blocks. It reproduced a known stall and showed that the repaired rule does not have it. This record asks to continue with the other protocols, in the order given under Implementation Plan.

## Problem Statement

#### Gap 1: A successful restart test covers only one schedule

Suppose Alice restarts and fetches one block from Bob. Carol holds the next block but is still offline. Alice asks again and gets an empty response. If she stops asking then, Carol can return to a healthy network and Alice can remain behind forever. Commit `307bdaf6` describes this failure. A test that waits longer cannot distinguish a very slow recovery from a state in which nobody will ask again.

#### Gap 2: Recovery must preserve promises across a crash

A validator can forget its in-memory state while peers retain its messages. A test of the final chain can miss two conflicting signatures even when only one block was certified. We need a history of what escaped the process and a separate record of what survived locally.

## Relationship to Prior RDRs

This record proposes a verification method. It changes no protocol or prior RDR. [ADR-0019](../adr/0019-restart-of-a-stopped-cluster.md) supplies candidate requirements. The [follow-up record at 21528223](https://github.com/Hellblazer/Delos/blob/21528223/docs/adr/0019-restart-of-a-stopped-cluster.md) reports provisional acceptance on 2026-12-25, with review pending. The broader Fireflies work in Delos-d44 remains separate.

## Context

### Background

A **view** assigns a committee to certify the next blocks. A **seat** authorizes a member to participate using that view's key. Ethereal orders inputs. CHOAM assembles blocks and chooses the next committee. Fireflies supplies local membership observations that can differ between machines.

| Term | Meaning here |
|---|---|
| f, quorum | f is the number of faulty members a committee of n tolerates. A quorum is n - f of them, 3 of 4 |
| Certify | Members of the committee sign a block. It is published with the signatures of a quorum, and a member accepts it with more than f |
| Faulty, Byzantine | A member that may do anything except forge a signature. A crash fault only stops, and may lose memory or what it had on disk. A member that crashes and restarts still counts as correct |
| Epoch | A stretch of Ethereal's work. At most two are held at once, and the change between them is the handover |
| Store, records | The blocks a member keeps on disk, its view keys, and its notes of what it signed and received in consensus |
| Replay | Going through the records again after a restart |
| Genesis | The first block of a chain |
| Checkpoint | A copy of the state at one block, from which a new member can start |
| Accusation | A Fireflies statement that another member seems to have failed, which that member can rebut |
| Configuration | One case of a model: its bounds, the rule left out if any, and what to check |
| Reach run | A run that is expected to fail because it claims that an interesting state is never reached |
| Fairness | The assumption that a step that stays possible is taken in the end |

### Technical Environment

The models are in `formal`, by subsystem. `./mvnw -Ptla -pl formal verify` checks them, and a build without `-Ptla` leaves them out. The checker is TLA+ tools 1.7.4, fetched once and verified by its checksum. All 33 configurations take about half a minute on a laptop with 16 cores, and about a minute one at a time.

Safety asks whether any step can break a promise. Liveness asks whether a permitted execution can postpone progress forever. Neither a passing bounded check nor a Java test proves that the implementation refines the specification.

## Research Findings

### Investigation

**Verified by source inspection at `0149f59e`.** The [existing excerpt](../../choam/docs/PROTOCOL.md#formal-verification) starts with no signatures and has no action that adds them. Its only block action requires a quorum. One shared head cannot express disagreement between replicas. No tracked TLA+ module was found.

[RestartStallTest](../../sql-state/src/test/java/com/hellblazer/delos/state/RestartStallTest.java) uses four seats and a quorum of three even with five members. Its two parameter sets distinguish immediate and delayed starts, lost stores and lost consensus records. It checks the intact members' view heights and the chains. A one-block gap alone does not exercise the second request in Gap 1.

**Documented limits.** ADR-0019 records a sparsely replicated genesis (Delos-wwke), closed epochs beyond retention (Delos-3x6h), loss of too many logs and repeated SQL handler effects. Keep these outside unconditional progress claims.

**Hypothesis, not tested.** For a recoverable log, external observations of a restarted member should be compatible with those of a slow member. First check agreement and progress separately. Full trace refinement remains open.

### Key Discoveries

- **✅ Verified** (source search, 005-research-1) — The historical rule stops on an empty round after advancement. The consumer does ask again after draining a batch. The repair keeps asking when the applied head matches the block it offered. *Source: [307bdaf6 and its parent 06834cf1](https://github.com/Hellblazer/Delos/commit/307bdaf6), MissedBlocks.next and nothingFound.*
- **✅ Verified** (spike, 005-research-2) — TLC found a fair execution that fetches block 1, receives an empty response, then sees the holder of block 2 return. The old rule stays at 1 forever, if nothing else makes the member ask again. Changing only Resume eliminates this violation in the bounded model. *Source: [pilot results and replay commands](../../formal/recovery/README.md).*
- **✅ Verified** (spike, 005-research-3) — The repaired model reaches the empty-round path. Removing weak fairness of successful fetches permits indefinite starvation even after the holder returns. *Source: [state dump](../../formal/recovery/evidence/Repaired.states.txt) and [control trace](../../formal/recovery/evidence/Unfair.log.txt).*
- **✅ Verified** (source search, 005-research-4) — The survey baseline already uses a later rule. Fetching continues until a new view begins beyond the fetched blocks. With only fetched blocks, the pilot cannot distinguish this rule from the first repair. Delos-p11h tracks the handoff and full-stop cases. *Source: [MissedBlocks at 0149f59e](https://github.com/Hellblazer/Delos/blob/0149f59e/choam/src/main/java/com/hellblazer/delos/choam/support/MissedBlocks.java), viewOf and foundTo.*
- **✅ Verified** (spike, 005-research-7) — One member that crashes between any two steps never signs two blocks for one height, within 3 heights, 2 blocks, 2 crashes and 1 loss of synced entries, if such a loss is always noticed. Leaving out any one of three safeguards breaks this. *Source: [SignedNotes](../../formal/recovery/README.md).*
- **✅ Verified** (spike, 005-research-8, 005-research-10) — A committee of four seats stops once during a change of view, and at most one member loses its data. No member gets a second version of the last block of the view, and all go on. This holds with four members whoever holds that block. With five it was checked for any holders that there is no second version, and for one holder that all go on. It assumes that members crash but do not lie, that all start in the end, that each asks until it is level, and that all have the same next committee. With four members, if two lose their data and take no seat, the committee can stop but has no second version. If those two vote all the same, it can have one. *Source: [CommitteeRestart](../../formal/recovery/README.md).*
- **✅ Verified** (spike, 005-research-9, 005-research-10) — In the choice of the next committee, with four members of which one is faulty, a forged key is not taken, an old proposal does not replace a newer one, and the view chosen is known to a correct member. That two members make the same choice from the same ordered input holds in the model because its rules read nothing else. The evidence for that is the reading of `ViewAssembly`, and the model shows what goes wrong if a rule does read more. That a choice is always reached was not checked. *Source: [NextCommittee](../../formal/recovery/README.md).*

For the entries marked as a spike, "Verified" means that TLC explored every state of the bounded model, or stopped at the violation that was expected. For a source search it means that the code was read. Neither is a statement that the Java does what the model does.

## Proposed Solution

### Approach

Write one small model for one question. State what it assumes of its neighbours, and replace one assumption at a time. Each model comes with controls: the same model without the rule under test, which has to fail. For a property that says two members agree, name what differs between them that the rule reads. If it reads nothing that differs, the property holds by construction, and the guide says so.

### Technical Design

#### Model boundary

Keep the models in `formal`, with one TLC configuration for each case and a guide that maps each action to code. `formal/models.txt` lists every configuration with its expected result, except those of a directory with a `models.txt` of its own. The build fails if a result differs, if a control stops failing, or if a configuration is not listed. The step is optional so that a normal build needs neither the checker nor the time.

The pilot has members that crash, and one that lies in the model of the next committee (two in one control). Signatures cannot be forged. It takes ordering as a common sequence of inputs, which is why Ethereal comes next. In the model of a committee all members have the same next committee, and replay is one step.

The table is the full state a model of recovery may need. Each pilot model holds the part its question needs.

| State | Contents and purpose |
|---|---|
| Durable per member | Stored chain, view key availability, synced consensus records and signed block notes |
| Volatile per member | Unsynced tail, replay cursor, local peers, phase, outstanding requests and seat |
| Network | In-flight statements, requests and responses that may outlive a sender |
| Observer history | Published statements, durable evidence at publication, original chain and target height. Protocol actions cannot read this history |

Separate append, sync, send, certify, persist block and apply. Permit a crash between any two actions, including during replay. Drop volatile state on crash. Explore loss of an unsynced tail separately from damaged records and a missing store. A full stop leaves every process down before any restarts. On restart, verify the store, replay records, discover peers, request missing blocks and evaluate eligibility to rejoin. Model a refused seat separately from the ability to fetch as a client.

#### Obligations and implementation correspondence

| Candidate property | Observation that would refute it | Implementation and regression anchor |
|---|---|---|
| DurableBeforeSend | A dependent message escapes before its evidence is synced | Ethereal consensus log, FileConsensusLogTest |
| NoContradiction | One member publishes two block digests at one height on the same chain across restarts | CHOAM ConsensusNotes, ConsensusNotesTest |
| SafeSeat | A member resumes its old seat with a missing or damaged log, or speaks as a validator during replay | ADR-0019, RestartFromStoreTest |
| ChainContinuity | An intact stored chain starts a new genesis or two certified prefixes conflict | StoredChainTest, RestartStallTest |
| DeterministicAssembly | Equal ordered inputs and predecessor yield different committees despite identical decision rules | ViewAssembly, ViewAssemblyRestartTest |
| CatchUp | An intact eligible laggard never applies a fixed available target under the assumptions below | MissedBlocks.resume, RestartStallTest |

Record evidence **at send time**. Later disk loss cannot retroactively invalidate a legal send. Keep published history through every crash. For assembly, compare two executions at the same input position. If the pilot abstracts away a decision rule, mark the corresponding property unchecked.

| Property | State after the pilot |
|---|---|
| DurableBeforeSend, NoContradiction | Checked for one member, with a crash between any two steps, if a loss of synced entries is noticed. Each has a control |
| SafeSeat | Partly. A seat is refused after a loss. Replay is one step, so a crash or a message during replay is not checked |
| ChainContinuity | Partly. No second version of the last block of the view. A new genesis is not modelled |
| DeterministicAssembly | By construction for the choice, see 005-research-10. Unchecked for the number of keys needed, which is not modelled. Whether a choice is always reached is not checked |
| CatchUp | Checked for the fetch loop alone, and for a committee whose members keep asking until all are level. The rule for when a member may stop asking is an assumption there |

#### Progress contract

Freeze a target certified height before restart. For each intact laggard check the temporal obligation `RecoveryStarted(p, h) ~> AppliedThrough(p, h)` in runs with a stable recovery suffix. The suffix requires a final restart, an online holder of the target and its predecessors, eventual peer discovery and a working path to that holder. Require fair scheduling of continuously enabled local steps and eventual delivery and service of repeatedly attempted exchanges per peer. Permit arbitrary delays before stabilization. Never require that a disabled retry fires or that a target is eventually applied as a premise.

Test renewed certification separately. It requires enough recoverable seats, available ordered input and a functioning ordering service. Fetching an existing certificate need not require a live signing quorum. A permanent partition or insufficient seats may prevent progress while safety must still hold.

## Alternatives Considered

**More integration tests only.** Pros: they run the real code, storage and scheduling. Cons: they cannot go through all crash points, and a long wait cannot be told from a stall. Rejected as the only means. They stay, since the models do not run the Java.

**One model of the whole system.** Pros: no assumptions between the parts. Cons: gossip, ordering, SQL and keys together have too many states to explore, and a counterexample is hard to place. Rejected.

**Proofs without bounds.** Pros: they hold for any number of members and crashes. Cons: they take much more work, and are lost when a rule changes. Deferred until the rules are stable, and then for selected invariants.

## Trade-offs

### Consequences

- Every model listed in `formal/models.txt` is checked again, with its controls, whenever someone runs the step. Run it before a push that changes `formal`, and the check of `formal/slow` before one that changes `formal/slow`, `formal/shared` or `CheckModels.java`. The workflow `formal.yml` runs the step on GitHub after such a push. It does not check `formal/slow`.
- The step takes about half a minute now. If it would take more than two minutes, slow models move to `formal/slow`, with a `models.txt` of their own. The step leaves such a directory out, and `java formal/CheckModels.java formal/slow` checks it. Bounds are not made smaller to stay within that time.
- The runner stops a model after 10 minutes and gives it 1 GB of memory. Raise both in `CheckModels.java` when a model needs it.
- Someone has to update a model when the Java rule it stands for changes. Nothing detects that by itself.

### Risks

- The bounds may leave out the schedule that matters. Every guide states its bounds.
- A fairness condition, which says that a step that stays possible is taken in the end, can hide a stalled process. Each fairness condition that a progress property uses has a control that leaves out that condition alone and fails. A control without any fairness is not enough, since it fails whatever the model does.
- A model that passes may do nothing. Require a failing control and a run that shows that the interesting states are reached.
- A model can drift from the Java. Name the source revision in every guide. Classify each counterexample as a model error, an assumption that does not match, a candidate defect or an open question.
- A published model could show a weakness before it is fixed. See Evidence retention.

## Implementation Plan

### Phase 1: Pilot (done)

The fetch loop has three processes and two missing heights. The models of a signer, a committee and the choice of the next committee followed. The pilot was judged good enough to continue, with these gaps recorded as open:

1. Whether every member that is behind catches up after a full stop, with the rule for when it may stop asking. Delos-p11h tracks the handoff and full-stop cases.
2. A crash, or a message, while a member replays its records.
3. Whether a next committee is always chosen, also with a restart in the middle of an assembly, and with the number of keys it needs.
4. A new genesis over a stored chain.
5. A member that stays cut off for good. It should wait and break nothing.
6. Whether the Java does what the models do. The actions were matched to code by reading, and no trace was compared with a test.

### Phase 2: The other protocols

Take the steps in this order. The pilot assumes that all members see one order of inputs, and Ethereal has to provide it, so it comes first.

| Step | Area | Question to check |
|---|---|---|
| 1 | Ethereal, [ADR-0015](../adr/0015-ethereal-separately-signed-votes.md) and [ADR-0014](../adr/0014-ethereal-three-unit-window.md) | Is the output of one correct member always a prefix of that of another, through the handover from one epoch to the next, and do those that have not halted go on? |
| 2 | CHOAM, [ADR-0017](../adr/0017-member-selection.md) and [ADR-0016](../adr/0016-choam-joining-and-catching-up.md) | Is there one certified chain through changes of the committee, for members that join from a checkpoint or catch up as well? What happens when too few join? On `main` the assembly waits and never completes, and the present committee stays. If pull request 142 is merged by then, is another committee chosen? Then gaps 1 to 5 of the pilot |
| 3 | Fireflies, and with it the steps before | Once the network is stable, do members come to one membership view, and is a correct member that was accused let back in? Can members that see different membership views replay differently? |
| 4 | Key management: Stereotomy, [ADR-0018](../adr/0018-key-history-rules.md), Thoth and witnesses | Do replicas of a key log end with the keys the controller last rotated to, after conflicting events, a copy between replicas and a crash? Can a receipt of a witness be used twice, or for another event? |
| 5 | SQL state and sessions | Does executing the stored blocks again give the same state as a run without a stop? What may a client's timeout leave committed? |

Each step starts from this contract. "Correct" members are those that are not faulty, and t is the number of faulty members tolerated among those asked or watching. The bounds have not been tried. If TLC does not finish at them, split the model as NextCommittee was, or record the smaller bounds and what they leave out, and let the owner decide whether they are enough.

| Step | Faults and network | What it owes the others | Who goes on, and when | Smallest bounds |
|---|---|---|---|---|
| 1 | Up to f of n do anything but forge a signature, for example two units at one height, votes for both of them, votes to some only, silence, or dealings of far epochs. A correct member may stop and start again from its records. Messages take any time and any order | Of two correct members, what one has output is a prefix of what the other has, with the same ends of epochs. This holds for halted members and across a restart too | Correct members that have not halted, while the faulty and the halted together are at most f, if messages between correct members arrive in the end. ADR-0014 lets a member that is too far behind halt until the next view, and no progress is owed to it before that. The model states for which orders of messages a leader is decided, and the owner accepts that condition | n = 4, f = 1, three epochs, five heights so that the window of three is passed, one restart. The halt on dealings of a far epoch gets a model of its own, with n = 4, f = 1 and four epochs, and only the first unit of each member in each epoch |
| 2 | Up to f of the committee lie. Correct members may crash and restart, and one may lose its records or its store | One certified chain. A member that joins takes only a prefix of it. All correct members have the same next committee | Messages between correct members that are not cut off arrive in the end, ordering goes on as step 1 promises, and the limits of ADR-0019 listed under Investigation are left out. A next committee, if a quorum of its correct members can be reached. The chain, if a correct member that can be reached has the last block of the view or a quorum of correct seats can still sign it, and a quorum of correct seats of the next committee has its keys, is up and has not halted. A member that is cut off for good is owed no progress. A running member that is behind, if a correct member that has the blocks can be reached. A member that joins, if more than t correct members that hold the chain can be reached before it has used up its attempts | 4 seats, 5 members, two changes of view, one checkpoint, one member that joins from it, one stop of all members and then one crash during replay, one member cut off for good |
| 3 | Up to t of the 2t + 1 members that watch another lie, and show different things to different members. A correct member may restart | Once the network is stable, correct members that stay connected end in the same view, and one that was wrongly accused is in it. What a member replays from its records does not depend on the membership view it sees | Correct members, once messages between them arrive in bounded time | 5 members, t = 1, one that joins and one that leaves at the same time, one restart |
| 4 | Up to t of 2t + 1 replicas lie, and one witness. The current key may be stolen, the next one not. The controller may crash | A replica that has a rotation never takes the keys before it as current again. The receipt of a witness counts once, and only for the event it was given for | Correct replicas that keep hearing from each other. The controller, after a restart | 3 replicas, one that lies, 3 witnesses with a threshold of 2, a key log of five events, one crash |
| 5 | A crash between any two steps. Blocks come from step 2 | The same blocks give the same database, also after a crash, so each entry of the chain is applied to it once. A transaction is executed once at most. Content that is submitted again, as another transaction, is executed again. Side effects of handlers may repeat | A member that has the blocks | 2 members, three blocks, one crash, one client that times out and submits again |

**How models are combined.** What a step owes, and who goes on under which conditions, is written as a small specification of its own, for example `Order` for step 1. The model of that step is checked to implement it, which TLC does by taking the small specification as a property. Later models use the same small specification in place of their assumption. These small specifications go into `formal/shared`, where every model finds them. A result that rests on one which has not been shown yet is conditional, and its guide says so. The first use is to put `Order` into the pilot's NextCommittee. No model of the pilot shows that a restarted member gets the same order again, so `Order` includes that.

**What a step can result in.** A step ends when it holds or is dropped:

- *It holds.* Each property holds at the bounds above or larger, or at smaller ones that the owner accepted, each rule has a control that fails, each fairness condition has a control that leaves out that one alone, the guide says what in the Java or the network provides it, each agreement property names what differs between the members, and reach runs show the interesting states. The guide names a Java test that takes the path of at least one control or reach run, or says that there is none.
- *A candidate defect.* It gets a bead, and its details stay private, see Evidence retention. The step stays open until it is fixed or shown not to be one. The next step may start.
- *Dropped.* The owner accepts the reason, which is recorded here, or in T2 if it shows a weakness.

**Which code.** A step models `main` as it is when the step starts, and its guide names the revision. When a change to a modelled rule is merged, its model is compared again, and changed or marked as out of date in its guide. [Pull request 142](https://github.com/Hellblazer/Delos/pull/142), open now, changes how the next committee is chosen, and also parts of Ethereal and Fireflies. If it is merged, compare NextCommittee and CommitteeRestart again.

After these steps, decide whether other parts are worth a model: how new members are admitted, access control, and the start and stop of subdomains. This record covers models and their checks. A change to the Java that a model suggests is decided on its own.

## Test Plan

These are the runs first planned for the pilot. The last column says what was seen. [models.txt](../../formal/models.txt) lists all 33 configurations, and the [guide](../../formal/recovery/README.md) explains the models.

| Run | Conditions | Expected evidence | Result |
|---|---|---|---|
| Historical control | Start at height zero, fetch height one, then let the only holder of height two return. Disable fetching on the next empty round after advancement as described by `307bdaf6` | A fair infinite execution stuck at one, represented by a finite prefix and repeating cycle | As expected |
| Repaired rule of `307bdaf6` | Same inputs, keep requesting until local consensus takes over. Prevent local certification in this fetch-only case | Every intact laggard reaches two | As expected |
| Crash control | Allow send before sync, lose the tail and offer a different candidate on restart | A short DurableBeforeSend counterexample | As expected, and with it a second signature for one height |
| Committee restart | Delayed holder with (5, store), (4, store), (4, records). Also (5, no loss) with delay and (5, store), (4, records) without delay | Reach the Java test's stop state and check intact members and chain agreement | The model goes on with at most one member without its store or records. Not replayed step by step against the Java test |
| Outside progress assumptions | Permanent isolation, lost quorum, broken synced log | Reach nonparticipation or a waiting state without violating safety | Lost quorum and lost records only. Permanent isolation was not run |

## Validation

Done in the pilot: the old and the repaired run differ only in the rule under test. The list of states of CrashRecovery shows an empty answer. Reach runs show a refusal to sign, a reply after a crash, a full slate, a split vote, and a committee that goes on without the member that was ahead. Every configuration was explored to the end or to its expected violation.

Not done: SignedNotes goes through a view again after a restart, but no model reads the records of consensus back step by step. Deadlocks were not looked for. In a model with progress, one before the goal shows as a violation of that property. No counterexample was run against the Java.

For later steps: keep the smallest counterexample and map its steps to Java. Report a run that did not finish as inconclusive.

The first model, [CrashRecovery](../../formal/recovery/CrashRecovery.tla), starts immediately after restart. Whether a real cluster can reach its starting state remains open.

### Evidence retention

Git holds the models, their configurations and the expected results. The build reproduces the runs, so logs of runs that pass are not kept. The archived logs of the first model stay as they are.

Each model has one dated note in T2, the project's working memory: source revision, assumptions, bounds, results, and what failed on the way if it matters. T3, the permanent knowledge store, gets final conclusions only. The cost is a thinner record of failed attempts.

**The repository is public.** A model, a trace or a text that shows a weakness which is not fixed stays in T2. It is published after the fix, with the weakness as its control. To run such a model, put it in `formal/private` with a `models.txt` of its own. Git ignores that directory, and the build leaves it out. The copy in T2 is the durable one.

## Finalization Gate

**Contradictions.** The first draft kept the models out of Maven, and asked for more copies of evidence than was useful. Both are changed here. I found no contradiction with ADR-0014 to ADR-0019. They are provisionally approved, with their review pending. The files on this branch still say "not yet accepted". ADR-0019 gives the same limit for lost records as the committee model.

**Assumptions.** Checked by running: the results of the pilot, within their bounds. Checked by reading only: that each action does what the Java does. Assumed by the pilot: signatures cannot be forged, members in the models of a signer and a committee do not lie, all members see one order of inputs and have the same next committee, replay is one step in the model of a committee, a loss of synced records is noticed, members start in the end and ask until they are level, a step that stays possible is taken in the end, nothing else restarts a fetch, and the last block of a view reaches a member only by asking or by ending the view. Not checked: the hypothesis about slow and restarted members, and the gaps listed under Phase 1.

**Scope.** Models and an optional step of the build. No protocol changes.

**Cross-cutting concerns.** The normal build and its dependencies do not change. The checker is a fixed version with a checksum. Weaknesses that are not fixed are kept out of the public repository. Nothing runs in CI yet, and whether it should is a separate choice.

**Proportionality.** The pilot has four small models. Each later step has bounds to aim for and a defined end, and the order can change on its result.

## References

[Restart fix 307bdaf6](https://github.com/Hellblazer/Delos/commit/307bdaf6) · [MissedBlocks](../../choam/src/main/java/com/hellblazer/delos/choam/support/MissedBlocks.java) · [ConsensusNotes](../../choam/src/main/java/com/hellblazer/delos/choam/ConsensusNotes.java) · [ViewAssembly](../../choam/src/main/java/com/hellblazer/delos/choam/ViewAssembly.java)

## Revision History

2026-12-25 — Initial draft based on the Delos survey at `0149f59e`. No acceptance or verification results recorded.

2026-12-25 — Reproduced the historical fetch stall and checked the repaired rule and fairness control. Draft remains open.

2026-12-25 — Added the results of the signer, committee and next-committee models. Recorded the owner's decisions: continue past the pilot with its gaps open, keep the order, check the models in the build, keep less evidence, and keep models of unfixed weaknesses private. Status is still draft.

- 2026-12-25: Gate round 1 — BLOCKED (1 Critical, 7 Significant, 1 ship-blocker(s)); blob `f3ec752a0626`; critique `Delos_rdr/005-gate-critique-2026-12-25-r1`.
- 2026-12-25: Gate round 2 — PASSED (0 Critical, 1 Significant, 0 ship-blocker(s)); blob `f75881b75053`; critique `Delos_rdr/005-gate-critique-2026-12-25-r2`.
- 2026-12-25: Accepted by the owner, with the corrections from the reviews included.
