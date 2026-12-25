# ADR-0020: The founders of a group are named before it starts

## Status

Accepted by the owner on 2026-12-25: a group names its founders before it starts. It replaces the section on forming a genesis in ADR-0016.

## Context

The first block of a chain, the genesis, has no committee before it that could certify it. Until now the members of the current view formed it, when no member reported a chain. Views change while a group starts. Each member can then see other founders than the next one does, and so a group could form more than one genesis, each complete and certified. Its members would split into two chains for good.

The views cannot settle this. Two members can install different successors of one Fireflies view, and nobody needs to be faulty for that. The old founders would have to agree on the new ones at each change, which is a consensus before there is one. So the founders have to be known without any view.

KERI has the same problem and solves it by its inception event: the identifier of a group is the digest of the event that names its members. This does the same.

## Decision

### The founding

A `Founding` names the ids of the founders, sorted, the digest of the settings and genesis data that the first block is made from, and a nonce, so that the same members can found another group. There are 3f + 1 or 3f + 2 founders, with f of at least 1. The id of the genesis view is the digest of the founding. A member that is not a founder needs only that digest (`setGenesisViewId`), as it can check any genesis against it: the block holds the founding (`Founding.isGenesisOf`).

`setGenerateGenesis` is gone. A member forms the genesis if it is named, and otherwise it does not.

### How the founders form the genesis

`GenesisExchange` runs on each founder that has no genesis.

1. A founder makes one join, which holds its consensus key and its key event log, and offers that one until there is a genesis.
2. A founder countersigns, for each founder, the first valid join it gets. A join that a quorum (`Committee.quorumOf(n)`) has countersigned is fixed. No other join of that founder can have as many, since two quorums share a correct founder and that one countersigns once.
3. When the joins of all n are fixed, a founder makes the block from the founding, those joins and its own configuration. It certifies that block, and never another. It does not certify a block that it was sent.
4. A quorum of certifications makes the genesis. That is the threshold of every other block.

What a founder says is written to its records beside the block store before it is sent, and is said again after a restart. If it cannot be written the founder stops. A founder whose block store has no file would forget what it signed, so it takes no part. `setFoundWithoutStore` allows it, for tests and for demonstrations.

A founder takes no part either if its own settings and genesis data do not have the digest in the founding. It says so in the log.

### Asking

Nothing is sent of its own accord. A founder asks each of the others once per gossip interval for what it has, until it has applied the genesis. Every member answers as long as it runs, from the block store once it has the genesis. An answer holds the joins of the other founders too, with their countersignatures, as those they come from may be gone. So a founder that was away, restarted or cut off for any time catches up by asking.

The exchange starts with the member. It does not wait for the answer to the question of whether there is a chain, because founders that restart while others have the genesis already would then wait for each other.

### Taking the genesis

A member takes a genesis if it is one of its founding, and either a quorum of the founders has certified it or more than `t` members report it. The second is for a member that does not know enough of the founders to check the certifications, as they may have left. A genesis heard by gossip counts for nothing without these.

A founder goes on from the genesis itself only if a quorum of the founders, itself included, has answered and no more than f of them have a later checkpoint. Past the first checkpoint the blocks after the genesis can be gone, and it joins as any member does (ADR-0016).

## Consequences

- There is one genesis for a founding. Restarts, upgrades, partitions and views play no part in the argument: two quorums of the founders share a correct one, and it certifies one block.
- The identities of the founders have to exist before the group starts.
- All founders have to be there until each join is fixed. After that f of them may be lost. If one is lost for good before that, or a faulty one gives no join, the group does not start. Start again with another founding. There is no data yet.
- Founders whose builds make different blocks of the same data do not start if there is no quorum for either block. After correcting the build, found again with another nonce.
- A founder that loses its records counts as faulty.

## Checked by

A TLA+ model of steps 1 to 4 was checked with TLC: four and five founders with one faulty, which offers two joins and says anything, and with setups that change at any time, form one genesis at most. Four correct founders of which one is lost for good after all have countersigned always form one. The model fails as it should if the certification or the countersignature is not kept, or if two of four are enough. It does not cover progress with a faulty founder, the storage, or how other members take the genesis.

Tests, in `choam/src/test/java/com/hellblazer/delos/choam/`:

- `GenesisExchangeTest`: founders that do not see each other, leave, stop at each point where they keep something and start again, have other settings or no file, make another block, or show two joins; forged joins and blocks.
- `FoundingClusterTest`: whole groups in which each member has another view, with newcomers enough for all seats; founders that restart after one has the genesis.
- `JoinFromCheckpointTest`, `support/ChainReportsTest` and `support/GenesisFormationTest`: how other members take the genesis.

## Alternatives considered

Founders from the current view, with an agreement of the old founders on the new ones for each change. It needs a consensus of its own, and it stops as well when more than f founders are gone.

Waiting until the view has been quiet for some time. The members do not see the same quiet, and a time limit does not make them agree.

An asynchronous consensus of the founders on the block, as before. With fixed founders and one join of each there is nothing to order.

## References

- `choam/src/main/java/com/hellblazer/delos/choam/Founding.java`, `GenesisExchange.java`, `ConsensusRecords.java`, `Committee.java`
- `choam/src/main/java/com/hellblazer/delos/choam/support/ChainReports.java`, `CombinerFSM.java`, `GenesisFormation.java`
- `grpc/src/main/proto/choam.proto`: `found`, `Founding`, `FoundingQuery`, `FoundingAnswer`
- ADR-0002 (KERI), ADR-0016 (joining), ADR-0017 (member selection)
