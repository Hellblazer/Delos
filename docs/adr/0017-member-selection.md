# ADR-0017: Member selection on the rings

## Status

Implemented; provisionally accepted by the owner on 2026-12-25, review to come. The rule for seats without a consensus key was decided by the owner on 2026-12-23 (PR 119 decision 1): the committee keeps every seat, and it forms when the keyed seats reach quorum. That part is accepted as built. Choosing the next committee again was added after the provisional acceptance, and is not part of it. The owner decided its principle on 2026-12-25: the majority decides who is too slow, by the progress of consensus. The numbers of epochs, and which membership a later choice is made from, were not decided by the owner.

## Context

Delos members sit on a set of rings. Each member has a position on each ring, derived from its id, and the members of a ring are ordered by those positions. A digest that is used as a point on the rings selects members: the successor of the point on each ring is a member, and the set of those successors is a committee, a sample, or a set of holders, depending on the caller.

Two kinds of context are used. A `DynamicContextImpl` tracks live membership and is what a running node or a joiner sees. A `StaticContext` holds a fixed set of members, and is what a committee is built on. A committee formed by one node and checked by another must come out the same from both, so the two kinds must choose the same members for any point. Selection also decides which members hold keys and state, and a reconfiguration can name a seat whose member has published no consensus key.

This ADR records how the members for a point are picked, which parts of the system use that choice, how seats without a consensus key count, and how a joined node takes its seat. Sources are `memberships/src/main` and `choam/src/main`.

## Decision

### Positions on the rings

The position of a member on ring `r` is `Context.hashFor(ctxId, r, id)`: the digest of the context id, the ring number and the member's id (`Digest.prefix(id, ring)`). `StaticContext` computes these once per member (`hashesFor`), and `DynamicContextImpl` keeps them with each tracked member. Members are kept in order of their positions on each ring.

A point is hashed to its ring position before any search, by `StaticRing.hashFor(d)` in the static context and by `Ring.hash(location)` in the dynamic one. A member id used as a point therefore lands on that member's own position, and the search starts after it. The successor of a point is the first member clockwise from it that passes the predicate. `predecessor`, `successors` and `predecessors` are the same search in the other direction or over all members.

### Choosing a committee: bftSubset

`Context.bftSubset(d)` and `bftSubset(d, filter)` call `uniqueSuccessors`. On each ring, in ring order, the first successor of `d` that passes the filter and is not already chosen is added to the set. The set therefore has at most as many members as there are rings. A member is never chosen twice, so the set is smaller than the number of rings when no unchosen member is left on a ring. The members come out in ring order, and that order is the seat order of a committee.

`Context.getMember(i, r)` returns the member at index `i` of ring `r`, with `i` taken modulo the number of members. The bootstrap sampling uses it: `Bootstrapper.sample` takes the first member to ask from `getMember(sampleIndex, random ring)`, then takes the cut from `bftSubset` of that member's id.

### Static and dynamic contexts choose the same members

For any point and any membership, a static context and a dynamic context must agree on `bftSubset`, `successor`, `predecessor`, `successors`, `predecessors`, `rank`, `betweenSuccessor`, `betweenPredecessors` and `getMember(i, r)`. `SampleSpreadTest.staticAsDynamic` compares them for member ids and for random points, on every ring. `Committee.viewFor(hash, base)` builds a `StaticContext` from `bftSubset(hash)` of the base context, so the seats of a committee are fixed once the view's hash is known.

### Which picks depend on it

The genesis committee is the founders, who are named and not picked (ADR-0020). A pending view's committee is the `bftSubset` of the next view id on the pending context (`PendingView.getView` and `ImmutablePendingViews.getView`). `ViewAssembly.select` takes the committee and its majority from the view that wins the vote, which consensus has ordered, so that every node has the same seats (ADR-0019).

The validators of a reconfiguration are the joins it names, the keyed ones among them (`Committee.validatorsOf`).

In Leyden, the holders of a key are the `bftSubset` of the digest of the key: `LeydenJar.bind`, `unbind` and `holds` use it.

Thoth's `KerlDHT` takes the slice for an identifier from `bftSubset(identifier)`, and `Maat` takes `bftSubset` of a digest of the identifier. Gorgoneion's endorsements and the witness committees take `bftSubset` of a digest of the identifier or the event.

Gossip does not use `bftSubset`: `BoundedEpidemicGossip` and `DhtReconciliationService` use `successors` for their own rounds.

### Seats without a consensus key

A reconfiguration names every seat of its committee, and the committee keeps all of them. A seat whose member published no consensus key has no verifier: `Committee.validatorsOf` leaves it out of the validators, and `ViewContext.verifiersByPid` gives it a verifier that accepts nothing. Such a seat still counts in every threshold.

The quorum of keys is `Committee.quorumOf(n) = n - (n - 1) / 3`, which is 3 of 4, 4 of 5, 5 of 7 and 6 of 8. `validatorsOf` throws when the keyed seats are fewer than that quorum, so no committee is formed. A view's assembly needs `max(majority, quorumOf(size))` keys, with the majority named in the chosen view (`ViewAssembly.required`). A block is accepted only if more certifications verify than the tolerance level of the node's context (`Committee.validate`).

With `k` seats without keys, the committee tolerates `f - k` further faults. At `k = f`, one more failure halts production, and rotation with it, since rotation needs the committee. A selected member that does not return keeps its seat until a later rotation. Only a next committee that cannot form, because too few of it have joined, is chosen again (see below). Genesis needs all `n` founders. This margin is written into the javadoc of `quorumOf`, and the owner accepted it as built.

Once a quorum of the seats has keys, the assembly waits for the others for 12 epochs (`ViewAssembly.KEYS_WAIT`) and then 4 more, and ends at once when it has them all. The present committee goes on with transactions meanwhile. A selected member outside of the present committee hears of the choice by gossip of the blocks, up to a second or two later, and one that was cut off for a moment has to get the blocks it missed first. Until December 2026 the first of the two waits was 2 epochs. Members that had come back, and now and then others that were never away, were then seated without a key, and the next loss of a member stopped the group until that one was back. The members of a committee have to wait equally long, so all of them run the same version.

### Choosing the next committee again

The next committee is picked by a cut of the rings, and any of its picks can be dead. With fewer keys than a quorum of its seats there is no next view, and the assembly would wait for good. So the current committee chooses again.

- When: 8 epochs of consensus after a choice that still lacks keys. Each later wait is twice as long, up to 64 epochs. An epoch ends only when a quorum has moved consensus on, so no clock is involved, and every member counts the same epochs.
- What: the members propose the views they know by then, and vote as they did the first time. The first choice cuts the rings at the next view id. Choice `k` cuts them at the digest of `"<next view id>:k"`. A proposal names its attempt. A view is chosen from those that a majority proposes in this attempt. It is enough as well that more members propose it in this attempt than can be faulty, if a majority has shown that it knows the view, in whatever attempt: a member whose proposals are always ordered after the vote would otherwise hold up a newer view for good. The committee and its majority are part of the view, so a correct member has found the ones chosen in this attempt.
- Meanwhile the committee chosen last can still complete. Joins stay valid for a member that is chosen again.
- Each new committee is published in an `ASSEMBLE` block of its own, from which its members learn that they are to join. A node that restarts replays all of them.

This needs a live quorum of the current committee, and enough live members in the group for a quorum of seats. A group whose committee seats every member has nobody else to choose. The length of an epoch has not been measured, so 8 and 64 are estimates.

### When a joined node takes its seat

A joiner sends a `Join` that carries its view member and its consensus key. The next committee is assembled from the joins that more members of the present committee than can be faulty have passed on (`ViewAssembly.relayed`), each after verifying it, and the joins it names are the seats of the `Reconfigure` block that the view change produces.

When that reconfiguration executes, `ReconfigurationCoordinator` makes the node an `Associate` if it is among the validators and the joins pass `Dag.validate`. A node that is not a validator becomes a `Client`. A validator whose number of joins fails `Dag.validate` fails and stops. The node therefore takes its seat as soon as the reconfiguration that names it executes, and not before.

A node restored from a checkpoint takes part in assembling the next committee. `CHOAM.restoredCommitteeOf` passes the `Assemble` messages to a `Client` through `CommitteeSynchronizer.assemble`. Before that, such a node ignored the assembly until a reconfiguration had passed, so two restored seats could leave a committee without a quorum of keys (commit `b9148cd1`).

A seat whose member a node does not know keeps its seat, since the seats are those listed in the chosen view and not those the node can look up.

A reconfiguration executes whatever the state of the heap. A member used to refuse a block when more than 85 percent of its heap was in use, and then could not execute any later block. The pressure is now only logged (commit `c921367e`).

## Consequences

### Positive

A committee's members can be checked by any node from the membership it holds, and a dynamic node and a static one agree. A seat without a key costs one fault of margin and no safety, since every quorum is counted over all seats.

### Negative

A seat without a key is not filled again once its committee has formed, so a committee can run with less margin for as long as that seat stays empty. An operator sees that margin only through the number of keyed seats.

### Invariants a change must not break

1. Static and dynamic contexts choose the same members for any point, and `getMember(i, r)` uses ring `r`. `SampleSpreadTest.staticAsDynamic` covers both. In a review run, reverting the static search or the dynamic successor made this test fail.
2. A point is hashed to its ring position before any search, in both kinds of context. A change that searches from the raw point breaks the agreement of invariant 1 and the spread that `SampleSpreadTest.dynamicContext` checks.
3. Quorums of keys are counted over all seats, with `quorumOf(n) = n - (n - 1) / 3`. `CommitteeValidationTest.testQuorumOfCommitteeSizes` pins the sizes, `testValidatorsOf_oneSeatWithoutKeyIsTolerated` covers one keyless seat, and `testValidatorsOf_throwsWhenExclusionDropsBelowBft` covers the refusal below the quorum.
4. An assembly waits for a quorum of keys. `ViewAssemblyQuorumTest.waitsForAQuorumOfKeys` and `waitsForAQuorumOfKeysWhenTheMajorityIsLess` cover it, and `seatsAMemberWhichHasLeftTheLatestView` covers the placeholder seat.
5. Every member chooses again at the same point of what consensus has ordered, and comes to the same committee. `ViewAssemblyReselectionTest` covers the choice, and `DeadPicksReconfigurationTest` a group in which more picks are dead than the committee tolerates. That test stops at the third pick when the choice is not made again.
6. A split vote has a deterministic result. `ViewAssemblyQuorumTest.takesTheLowestDiademOfASplitVote` and `takesTheMostProposedViewOfASplitVote` cover it.
7. A joined node takes its seat, and a restored node takes part in the next assembly. `DynamicTest.joinersTakeTheirSeats` fails when `restoredCommitteeOf` is reverted, as a review run recorded.
8. A reconfiguration executes whatever the heap holds. `DynamicTest.aFullHeapDoesNotStopAReconfiguration` fails when the heap rejection is restored.

No test was checked for the placement of key holders in Leyden or of slices in Thoth. Those rely on invariant 1 through `bftSubset`.

### Upgrade effect

Commit `2ad7dc6a` changed the choice for every point that is not a member's id, in both kinds of context. Before it, the static search began at the start of the ring for such a point, and the dynamic successor searched from the raw digest. A build from before that commit therefore picks different members from the same digest than a build after it. Committees, key holders and DHT slices built by the two kinds of build can then disagree (inferred from the diff; not tested across builds). Members of one group have to change over together, as `docs/UPGRADE_PROCEDURES.md` says.

Commit `58aba876` changed `getMember(i, r)`. Earlier builds took the ring from the member index and failed when that index was not a ring number (inferred from the diff). Only the sampling of joiners uses it, so this change affects joins, not committees.

The keyless-seat rule has no format change.

## Alternatives considered

Searching the static rings from the start for a point that is not a member's id. Rejected, and changed in `2ad7dc6a`. Every such point got the same successors, so joiners asked the same few members in every round, committees did not rotate, and all keys of the DHT were held by the same members.

Taking the ring from the member index in `getMember`. Rejected, and changed in `58aba876`. It picked the wrong ring, and failed for indices beyond the ring count.

Forming a committee from the keyed seats only. Rejected by the owner on 2026-12-23 (PR 119 decision 1). The committee keeps all seats, so that every quorum is counted over the same `n` and the fault bound is the one the seats name (inferred from the javadoc of `quorumOf`).

Re-selecting the seat of a member that does not return. Considered and deferred. A selected member that does not return keeps its seat until a later rotation, as long as its committee has a quorum of keys.

Choosing again by a timer of each member. Rejected. Members would decide at different times, and a clock says nothing about whether the majority has moved on.

Choosing again from the membership of the first choice. Not taken. By then Fireflies has often removed the dead members, so a choice from the membership known by then avoids them.

Assembling the next committee from the current members of the context instead of the members of the chosen view. Rejected. The members of another view are not the members the committee was chosen from, so the slate of a node would differ from the others'.

## References

- `memberships/src/main/java/com/hellblazer/delos/context/Context.java` (`hashFor`, `bftSubset`, `uniqueSuccessors`, `getMember`)
- `memberships/src/main/java/com/hellblazer/delos/context/StaticContext.java` (`StaticRing`, `hashFor`, `getMember`, `uniqueSuccessors`)
- `memberships/src/main/java/com/hellblazer/delos/context/DynamicContextImpl.java` (`Ring`, `successor`, `getMember`, `uniqueSuccessors`)
- `choam/src/main/java/com/hellblazer/delos/choam/Committee.java` (`quorumOf`, `validatorsOf`, `viewFor`, `validate`)
- `choam/src/main/java/com/hellblazer/delos/choam/Associate.java` (`seatsOf`)
- `choam/src/main/java/com/hellblazer/delos/choam/ViewAssembly.java` (`required`, `select`, `assemblyOf`)
- `choam/src/main/java/com/hellblazer/delos/choam/support/ReconfigurationCoordinator.java`
- `choam/src/main/java/com/hellblazer/delos/choam/support/CommitteeSynchronizer.java`
- `choam/src/main/java/com/hellblazer/delos/choam/support/Bootstrapper.java` (`sample`)
- `choam/src/main/java/com/hellblazer/delos/choam/PendingViews.java`, `support/ImmutablePendingViews.java`
- `leyden/src/main/java/com/hellblazer/delos/leyden/LeydenJar.java`, `thoth/src/main/java/com/hellblazer/delos/thoth/KerlDHT.java`, `thoth/src/main/java/com/hellblazer/delos/thoth/Maat.java`
- Tests: `memberships/src/test/java/com/hellblazer/delos/context/SampleSpreadTest.java`, `StaticRingTest.java`; `choam/src/test/java/com/hellblazer/delos/choam/CommitteeValidationTest.java`, `CommitteeTest.java`, `DynamicTest.java`, `ViewAssemblyQuorumTest.java`, `ViewAssemblyReselectionTest.java`, `DeadPicksReconfigurationTest.java`
- Commits on this branch: `2ad7dc6a` (search the rings of a static context from the point asked for), `58aba876` (sample every ring of a live context), `b9148cd1` (let a node that has just joined take its seat), `c921367e` (execute an agreed reconfiguration whatever the state of the heap).
- ADR-0004 (consensus design), ADR-0016 (joining and catching up).

## Measurements

These figures come from the review notes for this work, made on the conditions named, and were not all rerun for this ADR. Dynamic and static contexts were compared on 1.2 million checks of `bftSubset`, `successors`, `predecessors`, per ring, with filters, between points, rank, and with offline and removed members. No check differed.

With the seat fix reverted, `DynamicTest.joinersTakeTheirSeats` and `aFullHeapDoesNotStopAReconfiguration` both failed.
