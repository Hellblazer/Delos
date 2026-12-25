---
title: "Formalizing Delos in TLA+ with restart and recovery as the pilot"
id: RDR-005
type: Architecture
status: draft
priority: medium
author: Codex
reviewed-by:
created: 2026-12-25
accepted_date:
related_issues: [Delos-auj0, Delos-dw6r, Delos-d44, Delos-m0um, Delos-xl0d]
---

# RDR-005: Formalizing Delos in TLA+ with restart and recovery as the pilot

**Decision requested.** Adopt small, executable TLA+ specifications for Delos protocols. Start with a stopped committee whose members restart with different durable histories. Decide whether to extend the effort after the pilot reproduces a known stall and checks the repaired rule under the same conditions.

## Problem Statement

#### Gap 1: A successful restart test covers only one schedule

Suppose Alice restarts and fetches one block from Bob. Carol holds the next block but is still offline. Alice asks again and gets an empty response. If she stops asking then, Carol can return to a healthy network and Alice can remain behind forever. Commit `307bdaf6` describes this failure. A test that waits longer cannot distinguish a very slow recovery from a state in which nobody will ask again.

#### Gap 2: Recovery must preserve promises across a crash

A validator can forget its in-memory state while peers retain its messages. A test of the final chain can miss two conflicting signatures even when only one block was certified. We need a history of what escaped the process and a separate record of what survived locally.

## Relationship to Prior RDRs

This draft proposes a verification method. It changes no protocol or prior RDR. [ADR-0019](../adr/0019-restart-of-a-stopped-cluster.md) supplies candidate requirements. The [follow-up record at 21528223](https://github.com/Hellblazer/Delos/blob/21528223/docs/adr/0019-restart-of-a-stopped-cluster.md) reports provisional acceptance on 2026-12-25, with review pending. The broader Fireflies work in Delos-d44 remains separate.

## Context

A **view** assigns a committee to certify the next blocks. A **seat** authorizes a member to participate using that view's key. Ethereal orders inputs. CHOAM assembles blocks and chooses the next committee. Fireflies supplies local membership observations that can differ between machines.

TLA+ describes permitted state transitions. Its model checker, TLC, explores finite instances. Safety asks whether any step can break a promise. Liveness asks whether a permitted execution can postpone progress forever. Neither a passing bounded check nor a Java test proves that the implementation refines the specification.

## Research Findings

**Verified by source inspection at `0149f59e`.** The [existing excerpt](../../choam/docs/PROTOCOL.md#formal-verification) starts with no signatures and has no action that adds them. Its only block action requires a quorum. One shared head cannot express disagreement between replicas. No tracked TLA+ module was found.

[RestartStallTest](../../sql-state/src/test/java/com/hellblazer/delos/state/RestartStallTest.java) uses four seats and a quorum of three even with five members. Its two parameter sets distinguish immediate and delayed starts, lost stores and lost consensus records. It checks the intact members' view heights and the chains. A one-block gap alone does not exercise the second request in Gap 1.

**Documented limits.** ADR-0019 records a sparsely replicated genesis (Delos-wwke), closed epochs beyond retention (Delos-3x6h), loss of too many logs and repeated SQL handler effects. Keep these outside unconditional progress claims.

**Hypothesis.** For a recoverable log, external observations of a restarted member should be compatible with those of a slow member. First check agreement and progress separately. Full trace refinement remains open.

### Key Discoveries

- **✅ Verified** (source search, 005-research-1) — The historical rule stops on an empty round after advancement. The consumer does ask again after draining a batch. The repair keeps asking when the applied head matches the block it offered. *Source: [307bdaf6 and its parent 06834cf1](https://github.com/Hellblazer/Delos/commit/307bdaf6), MissedBlocks.next and nothingFound.*
- **✅ Verified** (spike, 005-research-2) — TLC found a fair execution that fetches block 1, receives an empty response, then sees the holder of block 2 return. The old rule stays at 1 forever. Changing only Resume eliminates this violation in the bounded model. *Source: [pilot results and replay commands](../../formal/recovery/README.md).*
- **✅ Verified** (spike, 005-research-3) — The repaired model reaches the empty-round path. Removing weak fairness of successful fetches permits indefinite starvation even after the holder returns. *Source: [state dump](../../formal/recovery/evidence/Repaired.states.txt) and [control trace](../../formal/recovery/evidence/Unfair.log.txt).*
- **✅ Verified** (source search, 005-research-4) — The survey baseline already uses a later rule. Fetching continues until a new view begins beyond the fetched blocks. With only fetched blocks, the pilot cannot distinguish this rule from the first repair. Delos-p11h tracks the handoff and full-stop cases. *Source: [MissedBlocks at 0149f59e](https://github.com/Hellblazer/Delos/blob/0149f59e/choam/src/main/java/com/hellblazer/delos/choam/support/MissedBlocks.java), viewOf and foundTo.*

## Proposed Solution

### Model boundary

Put the pilot in `formal/recovery/CrashRecovery.tla` with separate TLC configurations, a reproducible run guide and a table mapping each action to code and a test. Keep it independent of Maven. Begin with crash faults, authenticated statements, a fixed predecessor and one successor view. Treat ordering as a common sequence of inputs. Allow different replay positions, membership observations and arrival orders. Do not assume equal successor choices or successful recovery.

| State | Contents and purpose |
|---|---|
| Durable per member | Stored chain, view key availability, synced consensus records and signed block notes |
| Volatile per member | Unsynced tail, replay cursor, local peers, phase, outstanding requests and seat |
| Network | In-flight statements, requests and responses that may outlive a sender |
| Observer history | Published statements, durable evidence at publication, original chain and target height. Protocol actions cannot read this history |

Separate append, sync, send, certify, persist block and apply. Permit a crash between any two actions, including during replay. Drop volatile state on crash. Explore loss of an unsynced tail separately from damaged records and a missing store. A full stop leaves every process down before any restarts. On restart, verify the store, replay records, discover peers, request missing blocks and evaluate eligibility to rejoin. Model a refused seat separately from the ability to fetch as a client.

### Obligations and implementation correspondence

| Candidate property | Observation that would refute it | Implementation and regression anchor |
|---|---|---|
| DurableBeforeSend | A dependent message escapes before its evidence is synced | Ethereal consensus log, FileConsensusLogTest |
| NoContradiction | One member publishes two block digests at one height on the same chain across restarts | CHOAM ConsensusNotes, ConsensusNotesTest |
| SafeSeat | A member resumes its old seat with a missing or damaged log, or speaks as a validator during replay | ADR-0019, RestartFromStoreTest |
| ChainContinuity | An intact stored chain starts a new genesis or two certified prefixes conflict | StoredChainTest, RestartStallTest |
| DeterministicAssembly | Equal ordered inputs and predecessor yield different committees despite identical decision rules | ViewAssembly, ViewAssemblyRestartTest |
| CatchUp | An intact eligible laggard never applies a fixed available target under the assumptions below | MissedBlocks.resume, RestartStallTest |

Record evidence **at send time**. Later disk loss cannot retroactively invalidate a legal send. Keep published history through every crash. For assembly, compare two executions at the same input position. If the pilot abstracts away a decision rule, mark the corresponding property unchecked.

### Progress contract

Freeze a target certified height before restart. For each intact laggard check the temporal obligation `RecoveryStarted(p, h) ~> AppliedThrough(p, h)` in runs with a stable recovery suffix. The suffix requires a final restart, an online holder of the target and its predecessors, eventual peer discovery and a working path to that holder. Require fair scheduling of continuously enabled local steps and eventual delivery and service of repeatedly attempted exchanges per peer. Permit arbitrary delays before stabilization. Never require that a disabled retry fires or that a target is eventually applied as a premise.

Test renewed certification separately. It requires enough recoverable seats, available ordered input and a functioning ordering service. Fetching an existing certificate need not require a live signing quorum. A permanent partition or insufficient seats may prevent progress while safety must still hold.

## Alternatives Considered

Additional integration tests exercise real storage and scheduling but cannot systematically enumerate crash points. Keep them as correspondence checks. A single model combining gossip, ordering, SQL and key management would make counterexamples harder to isolate. Start with explicit assumptions at those interfaces and replace one abstraction at a time. Consider proof of selected unbounded invariants only after the transition rules stabilize.

## Trade-offs

A bounded model can omit the schedule that matters. A fairness condition can silently exclude a stalled process. A model can also drift from Java. Require a failing control, reachable recovery states, explicit bounds and a source revision for every report. Classify each counterexample as a model error, an assumption mismatch, an implementation candidate or an unresolved question.


## Implementation Plan

**Pilot.** First isolate the fetch loop with three processes, two missing heights and a single crash cycle. Then expand to four seats, four or five members, two candidate block values per height and up to two crash cycles. Bound the network by distinct messages, permit redelivery and record any pruning. Distinguish the production committee size from the smaller fetch-only abstraction.

**Expansion after review.** Use the following order to replace the most consequential assumptions first. Each model must specify its input promises and observable guarantees before composition.

| Area | Question to check |
|---|---|
| Ethereal, [ADR-0015](../adr/0015-ethereal-separately-signed-votes.md) and [ADR-0014](../adr/0014-ethereal-three-unit-window.md) | Do distinct votes, deferred units and epoch handover preserve compatible output and progress? |
| CHOAM, [ADR-0017](../adr/0017-member-selection.md) and [ADR-0016](../adr/0016-choam-joining-and-catching-up.md) | Do succession, checkpoint bootstrap and live catch-up preserve a certified prefix? |
| Fireflies and composition | After stabilization do accusations resolve and views converge? Can differing observations affect replay? |
| Stereotomy, [ADR-0018](../adr/0018-key-history-rules.md), Thoth and witnesses | Do recovery rotations, replica transfer and receipt replay preserve authoritative history? |
| SQL state and sessions | Does replay match uninterrupted replicated state? What may a timeout leave committed? |

Reassess admission, binding convergence, authorization revocation, subdomain shutdown and connection ownership after these results. No implementation beyond the pilot is authorized by this draft.

## Test Plan

| Run | Conditions | Expected evidence |
|---|---|---|
| Historical control | Start at height zero, fetch height one, then let the only holder of height two return. Disable fetching on the next empty round after advancement as described by `307bdaf6` | A fair infinite execution stuck at one, represented by a finite prefix and repeating cycle |
| Current rule | Same inputs, keep requesting until local consensus takes over. Prevent local certification in this fetch-only case | Every intact laggard reaches two |
| Crash control | Allow send before sync, lose the tail and offer a different candidate on restart | A short DurableBeforeSend counterexample |
| Committee restart | Delayed holder with (5, store), (4, store), (4, records). Also (5, no loss) with delay and (5, store), (4, records) without delay | Reach the Java test's stop state and check intact members and chain agreement |
| Outside progress assumptions | Permanent isolation, lost quorum, broken synced log | Reach nonparticipation or a waiting state without violating safety |

## Validation

Require the old and repaired runs to differ only in the rule under test. Check that full stop, first fetch, late return, replay and exclusion are reachable in their respective configurations. Inspect deadlocks separately from intentional terminal states. Preserve the smallest counterexample and map its steps to Java actions. Report incomplete exploration, timeouts and unreachable antecedents as inconclusive. The [minimal fetch model](../../formal/recovery/CrashRecovery.tla) starts immediately after restart. The crash, durability, full committee and handoff cases remain untested. The three roles abstract a storage distribution whose reachability in a real cluster remains open.

### Evidence retention

At each material finding, changed hypothesis, experiment or handoff, preserve a dated, versioned T2 note under `Delos` with source revision, assumptions, observations, rejected explanations and open questions. Keep lifecycle metadata at `Delos_rdr/005`. Publish the corresponding research snapshot in T3 subject `delos`, labeled with evidence status and predecessor. Read back both records and record their identifiers in the handoff. Keep the prior version when a conclusion changes.

Version the model, configurations, minimized traces and run manifest in Git. Record the tool version, command, bounds, fairness, state counts, duration, outcome and checksums or durable locations for raw data. Preserve failed attempts too. If a write fails, keep the artifact locally and record the outstanding destination before resuming. T1 scratch alone is temporary. The baseline survey is T2 `Delos/research-tla-survey-0149f59e` and T3 `research-delos-tla-survey-0149f59e`.

## Finalization Gate

Before accepting the design, review the correspondence table, the fairness assumptions and whether a second missing block is reachable under the historical rules. Before extending the program, reproduce both failing controls, complete the repaired bounded checks, reconcile any disagreement with Java tests and document what remains assumed. Track pilot validation in Delos-dw6r.

## References

[Restart fix 307bdaf6](https://github.com/Hellblazer/Delos/commit/307bdaf6) · [MissedBlocks](../../choam/src/main/java/com/hellblazer/delos/choam/support/MissedBlocks.java) · [ConsensusNotes](../../choam/src/main/java/com/hellblazer/delos/choam/ConsensusNotes.java) · [ViewAssembly](../../choam/src/main/java/com/hellblazer/delos/choam/ViewAssembly.java)

## Revision History

2026-12-25 — Initial draft based on the Delos survey at `0149f59e`. No acceptance or verification results recorded.

2026-12-25 — Reproduced the historical fetch stall and checked the repaired rule and fairness control. Draft remains open.
