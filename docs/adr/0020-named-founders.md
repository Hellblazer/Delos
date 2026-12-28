# ADR-0020: The founders of a group are named before it starts

## Status

Accepted by the owner on 2026-12-25: a group names its founders before it starts. It replaces the section on forming a genesis in ADR-0016.

## Context

The first block of a chain, the genesis, has no committee before it that could certify it. Until now the members of the current view formed it, when no member reported a chain. Views change while a group starts. Each member can then see other founders than the next one does, and so a group could form more than one genesis, each complete and certified. Its members would split into two chains for good.

The views cannot settle this, as they are not a consensus on who the founders are. The old founders would have to agree on the new ones at each change, which is a consensus before there is one. So the founders have to be known without any view.

KERI has the same problem and solves it by its inception event: the identifier of a group is the digest of the event that names its members. This does the same.

## Decision

### The founding

A `Founding` names the ids of the founders, sorted, the digest of the settings and genesis data that the first block is made from, and a nonce, so that the same members can found another group. There are 3f + 1 or 3f + 2 founders, with f of at least 1. The id of the genesis view is the digest of the founding. A member that is not a founder needs only that digest (`setGenesisViewId`), as it can check any genesis against it: the block holds the founding (`Founding.isGenesisOf`).

The founding is worked out once, when the group is set up, and every member is given that one (`Founding.toProto` and `from`), or its digest. A member that works it out again from its own configuration gets another founding as soon as a setting, the genesis data or the schema of a `Domain` differs. It then has nothing to compare with. As a founder it forms nothing. As a newcomer it refuses the chain of the group. The examples and the tests do work it out on each node, since all their nodes run one configuration.

`setGenerateGenesis` is gone. A member forms the genesis if it is named, and otherwise it does not.

### How the founders form the genesis

`GenesisExchange` runs on each founder that has no genesis.

1. A founder makes one join, which holds its consensus key and its key event log, and offers that one until there is a genesis.
2. A founder countersigns, for each founder, the first valid join it gets. It takes in only a join that its founder has countersigned too. The signature in the join does not cover the key events, so another founder could otherwise pass it on with others. A join that a quorum (`Committee.quorumOf(n)`) has countersigned is fixed. No other join of that founder can have as many, since two quorums share a correct founder and that one countersigns once.
3. When the joins of all n are fixed, a founder makes the block from the founding, those joins and its own configuration. It certifies that block, and never another. It does not certify a block that it was sent.
4. A quorum of certifications makes the genesis. That is the threshold of every other block.

What a founder says is written to its records beside the block store before it is sent, and is said again after a restart. If it cannot be written the founder stops. A founder whose block store has no file would forget what it signed, so it takes no part. `setFoundWithoutStore` allows it, for tests and for demonstrations.

A founder takes no part either if its own settings and genesis data do not have the digest in the founding. It says so in the log. A founder that is asked by another about a different founding says that too.

### Asking

Nothing is sent of its own accord. A founder asks each of the others once per gossip interval for what it has, until it has applied the genesis. Every member answers as long as it runs, from the block store once it has the genesis. An answer holds the joins of the other founders too, with their countersignatures, as those they come from may be gone. The transport takes messages of up to 4 MB, so a join may have at most 3 MB divided by twice the number of founders (`GenesisExchange.MAX_JOINS`), and one that is larger is not taken in. That is 384 KB with four founders. All joins together may have 4096 key events, since each can become a transaction of the genesis (`MAX_EVENTS`). A founder whose own key event log is longer says so in the log. Once a founder has the genesis the others send it the hash and not the block. So a founder that was away, restarted or cut off for any time catches up by asking.

The exchange starts with the member. It does not wait for the answer to the question of whether there is a chain, because founders that restart while others have the genesis already would then wait for each other.

### Taking the genesis

A member takes a genesis if it is one of its founding, and either a quorum of the founders has certified it or more than `t` members report it. The second is for a member that does not know enough of the founders to check the certifications, as they may have left. A genesis heard by gossip counts for nothing without these.

A member that has applied the genesis cannot join from a checkpoint any more, and the group drops early blocks as it goes on. So a member goes on from the genesis itself only while no block after it can be gone. A founder does if a quorum of the founders, itself included, has the genesis and no checkpoint after the first, by what they said when last asked, at most 5 seconds or 10 gossip rounds ago. The first checkpoint is the block after the genesis, and at that no block has been dropped yet. So a founder that is only a little late has its seat in the first committee. If more than f have a later checkpoint it joins as any member does (ADR-0016). Otherwise it asks again.

This leaves one case. If f founders lie and a correct one is itself behind, at the genesis, a founder that comes late can go on from the genesis when the group is past it. It is then as far behind as that other one, and what ADR-0016 says of a member that has missed too much holds for both: remove the block store and start again. There is still one chain.

Any other member goes by the same rule. It is not one of the founders, so a quorum of the others has to say so (`ChainReports.isAtStart`). If they do not, as when they have left, it joins from a checkpoint as soon as there is one: more than `t` members say that they have one, or one shows the first block after the genesis, certified by the founders. It then has to wait for the next view before it is active.

## Consequences

- There is one genesis for a founding. Restarts, upgrades, partitions and views play no part in the argument: two quorums of the founders share a correct one, and it certifies one block.
- The identities of the founders have to exist before the group starts.
- All founders have to be there until each join is fixed. After that f of them may be lost, if the others take part in the first view from its start. A founder that comes later may have to wait for the next view before it counts. One that joins from a later checkpoint has no seat in this view, as any member that joins. One that goes on from the genesis has its seat. If the others no longer hold the first epochs of the view, it takes what was ordered in them once f+1 of the others give the same, and makes the same blocks (`FoundingClusterTest.aFounderThatLacksTheFirstEpochsMakesTheSameBlocks`). Until it has them it counts as one of the f. If one is lost for good before that, the group does not start. One faulty founder is enough to stop it as well: it gives no join, or another to each of the others, so that none is fixed. Start again with another founding. There is no data yet.
- Founders whose builds make different blocks of the same data do not start if there is no quorum for either block. After correcting the build, found again with another nonce.
- A founder that loses its records counts as faulty. It has lost its consensus key too, so it has no seat until the next view. The committee decides what it submits until then.
  - While the group is at its first checkpoint, a founder with an empty store gets the genesis and the blocks after it from the others. Any one of them can hand these over, since each block is checked against the committee of its view. `active()` is true for it.
  - Later it joins from a checkpoint as any member does, which more than `t` members have to report (ADR-0016). It then gets neither the genesis' transactions nor the blocks before the checkpoint one by one, and `active()` is false until the next view.
  - If more than f founders with seats in the committee have lost their stores, the group makes no more blocks, as the seats without a key are too many. Another founding is needed. Those that are left can still hand over the chain, by the same two rules.
- A founder with an empty store asks for as long as it runs. It does not give up as a newcomer does after `maxSyncAttempts`, so `onFailure` does not complete for it.

## Checked by

A TLA+ model of steps 1 to 4 was checked with TLC: four and five founders with one faulty, which offers two joins and says anything, form one genesis at most, the four also with setups that change at any time. Four correct founders of which one is lost for good after all have countersigned always form one. The model fails as it should if the certification or the countersignature is not kept, or if two of four are enough. It takes for granted that nobody can alter the join of a correct founder. It does not cover progress with a faulty founder, the storage, or how other members take the genesis. A second model covers the choice between the genesis and a checkpoint. The models are in the project's notes and not in this repository.

Tests, in `choam/src/test/java/com/hellblazer/delos/choam/`:

- `GenesisExchangeTest`: founders that do not see each other, leave, stop at each point where they keep something and start again, have other settings or no file, make another block, or show two joins or one to each; joins that are forged, altered or too large; forged blocks; what a founder does by how far the others are.
- `FoundingClusterTest`: whole groups in which each member has another view, with newcomers enough for all seats; founders that restart after one has the genesis; one that comes back without its files, before and after the group has dropped early blocks, and in the first case submits at once; two of four that do before that.
- `JoinFromCheckpointTest`, `support/ChainReportsTest`, `support/CombinerFSMResynchronizationTest` and `support/GenesisFormationTest`: how other members take the genesis.

## Alternatives considered

Founders from the current view, with an agreement of the old founders on the new ones for each change. It needs a consensus of its own, and it stops as well when more than f founders are gone.

Waiting until the view has been quiet for some time. The members do not see the same quiet, and a time limit does not make them agree.

An asynchronous consensus of the founders on the block, as before. With fixed founders and one join of each there is nothing to order.

## References

- `choam/src/main/java/com/hellblazer/delos/choam/Founding.java`, `GenesisExchange.java`, `ConsensusRecords.java`, `Committee.java`
- `choam/src/main/java/com/hellblazer/delos/choam/support/ChainReports.java`, `CombinerFSM.java`, `GenesisFormation.java`
- `grpc/src/main/proto/choam.proto`: `found`, `Founding`, `FoundingQuery`, `FoundingAnswer`
- ADR-0002 (KERI), ADR-0016 (joining), ADR-0017 (member selection)
