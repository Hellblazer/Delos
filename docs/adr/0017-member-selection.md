# ADR-0017: Member selection on the rings

## Status

Implemented; provisionally accepted by the owner on 2026-12-25, review to come. The rule for seats without a consensus key was decided by the owner on 2026-12-23 (PR 119 decision 1): the committee keeps every seat, and it forms when the keyed seats reach quorum. That part is accepted as built. Choosing the next committee again was added after the provisional acceptance, and is not part of it. The owner decided its principle on 2026-12-25: the majority decides who is too slow, by the progress of consensus. The numbers of epochs, and which membership a later choice is made from, were not decided by the owner.

The draw that picks a committee and the early end of a term were added in December 2026.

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

The genesis committee is the founders, who are named and not picked (ADR-0020). A pending view's committee is the `bftSubset` of the cut on the pending context, and the cut follows from a draw (see below) (`PendingView.getView` and `ImmutablePendingViews.getView`). `ViewAssembly.select` takes the committee and its majority from the view that wins the vote, which consensus has ordered, so that every node has the same seats (ADR-0019).

The validators of a reconfiguration are the joins it names, the keyed ones among them (`Committee.validatorsOf`).

In Leyden, the holders of a key are the `bftSubset` of the digest of the key: `LeydenJar.bind`, `unbind` and `holds` use it.

Thoth's `KerlDHT` takes the slice for an identifier from `bftSubset(identifier)`, and `Maat` takes `bftSubset` of a digest of the identifier. Gorgoneion's endorsements and the witness committees take `bftSubset` of a digest of the identifier or the event.

Gossip does not use `bftSubset`: `BoundedEpidemicGossip` and `DhtReconciliationService` use `successors` for their own rounds.

### The draw

The present committee draws a random number at the end of its term, and that decides where the rings are cut to pick the committee after the next one. Each view has a draw of its own, so the committee changes with every view.

- What: in each epoch, a digest of the values of all members whose first unit was ordered in it (`Ethereal.whenDrawn`). The values are those of ADR-0021: nobody can choose one, and all can check it. There is a draw only if there are more values than there may be faulty members. So the value of a correct member is always part of it.
- When: the draw of the epoch before the last one of the view counts, and that epoch must have begun after the keys of the next committee were settled (`NextDraw`). If they are settled later the view goes on for one more epoch than that. A correct member shows its value for an epoch only once a quorum has ordered the one before. So nobody knows the draw while a key can still be made for it, not even a member that knows its own values from the beginning of the view.
- Where: the `Reconfigure` block has it, so that the members certify it, and one that joins or restarts reads it there. The cut is a digest of it, and so is the seed of the next committee's own values (`CommitteeDraw`). The genesis has no draw, and its hash stands in.

Before, the hash of the block that began the view was the cut. It covers the keys and, through the block before, the transactions. Whoever added the last of either could try one after the other until the committee suited it. The seed of the values had to change too, as it covered the keys in the same way.

What this does not cover:

- Faulty members can wait until they have seen the values of the correct ones, and then keep back their own or not. With m of them in the committee that is a choice among 2^m draws, 16 at most in a committee of 13. Each correct member that lags or is cut off, so that its first unit is ordered only if others take it in, doubles that. Someone who controls all delivery can do so for as many members as may be missing, which makes 4,096 draws in a committee of 13. That is enough to get a committee to its liking if a tenth of 100 members are faulty. Only a coin from a shared key has no such choice.
- A choice that fails is made again with another draw. Faulty members chosen can make it fail by keeping back their keys, if together with dead ones they are too many for the committee. Until the next vote they can still give them, and so choose between the two.
- A committee can have too many faulty members by chance. How likely that is depends on its size, and so on `epsilon`.
- The cut is known from the last epochs of a view until the vote at the beginning of the next.
- Whoever is the last to give its key for the genesis can still search for one.

### Seats without a consensus key

A reconfiguration names every seat of its committee, and the committee keeps all of them. A seat whose member published no consensus key has no verifier: `Committee.validatorsOf` leaves it out of the validators, and `ViewContext.verifiersByPid` gives it a verifier that accepts nothing. Such a seat still counts in every threshold.

The quorum of keys is `Committee.quorumOf(n) = n - (n - 1) / 3`, which is 3 of 4, 4 of 5, 5 of 7 and 6 of 8. `validatorsOf` throws when the keyed seats are fewer than that quorum, so no committee is formed. A view's assembly needs `max(majority, quorumOf(size))` keys, with the majority named in the chosen view (`ViewAssembly.required`). A block is accepted only if more certifications verify than the tolerance level of the node's context (`Committee.validate`).

With `k` seats without keys, the committee tolerates `f - k` further faults. At `k = f`, one more failure halts production, and rotation with it, since rotation needs the committee. A selected member that does not return keeps its seat until a later rotation, which comes early once the group has removed it. A next committee is chosen again if it cannot form, because too few of it have joined, or if one of its members is gone (see below). Genesis needs all `n` founders. This margin is written into the javadoc of `quorumOf`, and the owner accepted it as built.

Once a quorum of the seats has keys, the assembly waits for the others for 12 epochs (`ViewAssembly.KEYS_WAIT`) and then 4 more, and ends at once when it has them all. The present committee goes on with transactions meanwhile. A selected member outside of the present committee hears of the choice by gossip of the blocks, up to a second or two later, and one that was cut off for a moment has to get the blocks it missed first. Until December 2026 the first of the two waits was 2 epochs. Members that had come back, and now and then others that were never away, were then seated without a key, and the next loss of a member stopped the group until that one was back. The members of a committee have to wait equally long, so all of them run the same version.

### Choosing the next committee again

The next committee is picked by a cut of the rings, and any of its picks can be dead. With fewer keys than a quorum of its seats there is no next view, and the assembly would wait for good. So the current committee chooses again.

- When: 8 epochs of consensus after a choice that still lacks keys. Each later wait is twice as long, up to 64 epochs. An epoch ends only when a quorum has moved consensus on, so no clock is involved, and every member counts the same epochs.
- What: the members propose the views they know by then, and vote as they did the first time. The first choice cuts the rings by the draw in the block that began the view. A later one cuts them by the draw of the epoch in which it begins, and the members propose once they have that. So nobody knows where before the choice is made. A proposal names its attempt. A view is chosen from those that a majority proposes in this attempt. It is enough as well that more members propose it in this attempt than can be faulty, if a majority has shown that it knows the view, in whatever attempt: a member whose proposals are always ordered after the vote would otherwise hold up a newer view for good. The committee and its majority are part of the view, so a correct member has found the ones chosen in this attempt.
- Meanwhile the committee chosen last can still complete. Joins stay valid for a member that is chosen again.
- Each new committee is published in an `ASSEMBLE` block of its own, from which its members learn that they are to join. A node that restarts replays all of them.

### Members that are gone

A committee keeps the seat of a dead member to the end of its term. With long terms a second death would then meet a committee that tolerates none. So the committee acts once its members agree that one is gone.

- Who says so: a member of the committee, once its newest Fireflies view lacks a member of this committee or of the one chosen to be the next. It signs a list of all of them (`Gone`), and its newest list counts. It says so only if that view has enough members for a committee. It lists only members that it has had in a view, in this term or the one before, as it may be behind.
- When it counts: once more members of the committee than can be faulty list the same member, and from the next epoch on (`GoneMembers`). The values shown in an epoch tell what it draws. If a list still counted in that epoch, the member that sends the last one could decide whether that draw picks the committee.
- A member of the present committee: the term ends as soon as the next committee is settled, but not before 3 epochs (`NextDraw.SHORTEST`), or `numberOfEpochs` if that is less.
- A member of the next committee: the members choose again as above, also after its keys were settled, until the epoch of the draw has begun. They do so twice in a term, and further only if the committee could not work with those left. The keys that have been sent stay good.
- No key is waited for from a member that is gone.
- Members do not rest until the term has ended. A new Fireflies view makes them say at once who is gone.

What this does not cover:

- A member that has restarted since the other left does not list it, as it has not known it. If no more members are left that have than can be faulty, the term goes on to its end. In a committee of four with one gone, two restarts are enough for that.
- A second death before Fireflies has removed the first member.
- A member of the next committee that dies in the last two epochs of a term keeps its seat. The next term then ends early.
- A member that left and has joined again counts as gone until enough others have the view with it.
- If most members of the committee do not have the new Fireflies view yet as they choose again, they choose from the one before, and may seat the same member again.
- A faulty member with a seat can leave the group on purpose. That ends the term, or has the next committee chosen again, and so gives another draw. It costs the member its place in the group until it has joined again.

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
5. The cut depends on the draw alone, and no key or transaction can be made for it. `NextDrawTest` covers the epoch it is of, `EtherealRestartTest` and `EpochKeptLiveTest` that all members have the same, also after a restart and in an epoch they were given, and `DeadPicksReconfigurationTest` that it picks the committee.
6. Every member chooses again at the same point of what consensus has ordered, and comes to the same committee. `ViewAssemblyReselectionTest` covers the choice, and `DeadPicksReconfigurationTest` a group in which more picks are dead than the committee tolerates. That test stops at the third pick when the choice is not made again.
7. What the members say of others that are gone counts from the next epoch on, and is taken only from what consensus has ordered, so all members end the term in the same epoch. `GoneMembersTest` and `NextDrawTest` cover the counting, `ViewAssemblyReselectionTest` the choice, and `EarlyTermEndTest` groups in which members die or restart. Its tests with deaths fail when nobody counts as gone.
8. A split vote has a deterministic result. `ViewAssemblyQuorumTest.takesTheLowestDiademOfASplitVote` and `takesTheMostProposedViewOfASplitVote` cover it.
9. A joined node takes its seat, and a restored node takes part in the next assembly. `DynamicTest.joinersTakeTheirSeats` fails when `restoredCommitteeOf` is reverted, as a review run recorded.
10. A reconfiguration executes whatever the heap holds. `DynamicTest.aFullHeapDoesNotStopAReconfiguration` fails when the heap rejection is restored.

No test was checked for the placement of key holders in Leyden or of slices in Thoth. Those rely on invariant 1 through `bftSubset`.

### Upgrade effect

Commit `2ad7dc6a` changed the choice for every point that is not a member's id, in both kinds of context. Before it, the static search began at the start of the ring for such a point, and the dynamic successor searched from the raw digest. A build from before that commit therefore picks different members from the same digest than a build after it. Committees, key holders and DHT slices built by the two kinds of build can then disagree (inferred from the diff; not tested across builds). Members of one group have to change over together, as `docs/UPGRADE_PROCEDURES.md` says.

Commit `58aba876` changed `getMember(i, r)`. Earlier builds took the ring from the member index and failed when that index was not a ring number (inferred from the diff). Only the sampling of joiners uses it, so this change affects joins, not committees.

The keyless-seat rule has no format change.

The draw is a new field of the `Reconfigure` block, and another way to pick the committee. All members of a group have to change over together.

## Alternatives considered

A hash over the blocks or the units of an epoch as the cut. Rejected. Whoever adds the last of them can search again, as there is no end to the units it could make. A member has only one value for each epoch, which it can show or keep back.

The least value among the first units as the draw. Rejected. It leaves faulty members fewer draws to choose from, 2f+1. But a member knows its own values from the beginning of the view, and so often knows that it will have the least one. It then knows the draw in time to make a key with which it has the least value in the next view too, and so on.

Choosing the next committee later in the view. Rejected. The draw would be known for longer before the choice, which gives time to bring in members with ids made for it.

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
- `choam/src/main/java/com/hellblazer/delos/choam/NextDraw.java`, `CommitteeDraw.java`; `ethereal/src/main/java/com/hellblazer/delos/ethereal/Ethereal.java` (`whenDrawn`)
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
