# ADR-0019: Restart of a fully stopped cluster

## Status

Implemented; provisionally accepted by the owner on 2026-12-25, review to come. The owner asked for the restart to be part of the next release. Compared with the code at `d84aacf4`.

## Context

A committee member of a CHOAM chain signs its units, votes and block validations with a key made for one view. The key was held only in memory. When every member of a committee stopped, the keys were gone, no further block could be certified, and the chain could not go on. Members started again after a full stop formed a new genesis over the old chain instead.

A restarted cluster has to continue the chain it had, and no member may contradict anything it signed before it stopped.

## Decision

The guiding idea is that a restarted member is only a slow member. The others cannot tell it from one that was cut off for a while.

### A consensus log for each view

Ethereal writes every unit, prevote and commit to a log before it changes its state, and syncs the log before any message that depends on it leaves the process.

The key of the view is the first entry of that log, and is written and synced before it signs anything. A record also states how much of the log had been synced when it was written. An incomplete end that was never synced is cut off, and damage in the synced part makes the log unusable. There is no other copy of the key. A member that has lost the log has therefore lost the key as well. It cannot sign with a key whose earlier statements it has forgotten. It sits out the view as a client and can be seated again in a later one.

### Starting again

On start a member verifies the chain in its block store and restores the head. It takes up its seat as soon as all members of its committee are known in the membership, however long the rounds of gossip take. If some of them stay away, it goes on with a quorum of them after ten periods of `synchronizationCycles` rounds.

To restore the head, the member executes the blocks since the last checkpoint again. An application whose state outlives the process avoids that by implementing `TransactionExecutor.lastExecuted()`, which tells how far that state goes. Only the blocks after that are executed. The SQL state does so.

The log is replayed epoch by epoch, and the member stays silent towards its peers until the replay is done. The replay yields the same preblocks in the same order, so block production and the assembly of the next committee go through the view again and reach the same point. After the replay the member takes no transactions until it has heard from another member and is in the epoch that the others name (`Ethereal.isBehind`). Until then its units are of epochs that the others may have ended, and whoever gave it a transaction would wait for nothing. It sends its signatures of the blocks that are not certified yet to the others with a seat.

Besides consensus itself the log holds notes (`ConsensusNotes`): the height and hash of each block the member signed, the checkpoint it made at the start of the view, and the keys of the members it knew. After a restart it signs no other block for a height it has signed. If the replay gives another block for such a height, it signs no more blocks in that view, and still votes. The keys are needed to verify transactions of a member that does not come back.

The log also has the epochs that were given to this member by others: their units, and after them an entry with the order. In the replay they are handed on from that entry, and the member's own units and votes there are passed over. Units without that entry are from a stop half way. They are ignored, and the member asks again.

A stop can fall in the middle of a view change, with some members a block ahead of others. A restarted member asks the others for blocks it has missed (`MissedBlocks.resume`), and goes on asking until a view begins that it did not get that way. It asks the newest membership it knows of. If more than `t` members have a next block that does not follow its own, its store is of another chain, and it fails.

### Signatures of blocks are not ordered

A member sends its signature of a block straight to the others with a seat (`BlockSignatures`), since the signature is of a block whose place consensus has already decided. It syncs the log first, as the note of the signature must outlast the member. A message that fails is sent again. A member that lacks a majority for a block asks the others for their signatures, one after the other, until it has one. While it has its seat in the view it answers such questions from its store too, for the blocks of the view that are still there. A member that was away for longer gets the blocks from the chain of the others, with their signatures. So does one that still lacks the last block of a view when the others have gone on to the next: they send what they had not sent yet once more, and answer no more questions.

Signatures of a block the member has not made yet are kept until it makes it. Each of the others can only have its own kept, and only up to a bound of its own.

### The next committee is decided from ordered data only

Members that start again do not know the same membership at the same time, and consensus does not order membership. Everything that decides the next committee is therefore taken from what consensus has ordered (`ViewAssembly`).

- The members of the committee and its majority are those listed in the view that wins the vote.
- A join counts once more members of the present committee than can be faulty have passed on the same one. At least one of them is correct and has verified it.
- The view proposals of a member are numbered (`Views.number`), and the one with the highest number counts. A proposal can be repeated by anyone, and an old one must not replace a newer one.
- A vote without a majority is repeated in each epoch, over what has been ordered by then. Views and joins of a member are offered again until they are ordered.
- A view whose committee has a size that `Dag.validate` refuses is neither proposed nor voted for.

`Views.number` is the one new field on the wire. The certification of blocks does not change.

### The SQL state

H2 loses reserved sequence values when its process is killed, so a database that was not closed in order can differ from those of the other members. A marker beside the database records an orderly close. It is removed before the database is opened and written again after an orderly shutdown between two blocks. A database without the marker is set aside under another name and is built again from the last checkpoint, or from genesis, if the member holds every block since. The one set aside is never deleted.

So a member needs the state of a checkpoint and every block since. Every member writes the state of a checkpoint down when it gets the checkpoint block from the others and executes it, also if it has no seat and did not make the block (`CheckpointManagerImpl.hold`). It is the state after the block before it, and it is kept only if it is the one that the block tells of. This costs each member what it costs those with a seat: writing out the database once per checkpoint, between two blocks, and the room for `maxCachedCheckpoints` of them (5 unless set otherwise). A checkpoint block that is executed from the member's own store at a restart gets no state, as the member then has an earlier one, or the genesis, and the blocks since. A member that could not write it, or has another one, says so in its log and keeps its blocks, until it has the state of a later checkpoint and executes the one after that (`OldBlocks.collectBelow`). The newest state that it can start from is never removed.

On a slow disk it takes seconds to remove the old blocks, so they are not removed by the thread that executes blocks, but by one of its own (`OldBlocks`). The lowest go first, in steps of 100 with a commit for each. The blocks of a step are removed one commit before their hashes and certifications. So a member that is killed in between has every block from some height up, each with its hash and its certifications, and at most the hashes and certifications of 100 blocks that are gone. It starts from the same checkpoint as it would without the removal, and removes the rest after the next checkpoint that it executes.

## Files, and rules for operators

Beside the block store there is a directory named after it with the suffix `.consensus`. It holds one log for each view and a file of keys that were offered for a coming view and are not used yet. Only the owner of the process can read them.

- The private keys in it are not encrypted. Protect the directory as you would any private key.
- Move, keep or delete the block store and its `.consensus` directory together.
- Never restore one of them alone from a backup. An older log does not know the member's later votes.
- A node with a block store in memory has no log and cannot be restarted into its chain.
- H2 moves blocks within the file in the background to close its gaps, and nothing can be stored meanwhile. Each move waits for the disk several times, so `ShortMoves` limits one round to 128 KB. With the limit of H2, 38 MB, a member could apply no block for half a minute. The file is somewhat larger than without the limit.
- A member that joins commits the segments of a checkpoint after each reply, and waits until they are written (`CheckpointAssembler`). Without that wait H2 has several commits under way when segments come faster than the disk takes them. It then counts pages as removed that are in use, and if the process is killed at such a moment, the store may not open again after the member has rejoined. The remedy then is to delete the block store and join anew.
- Rebuilding the SQL state executes the stored blocks again. Side effects of event handlers happen again too.
- When single nodes are replaced in a running cluster, do it one at a time and wait until each is seated.

## Consequences

A cluster can be stopped as a whole and go on with its chain.

Every unit and vote is synced to disk before it is announced. That costs time in each round. The cost has not been measured for this record.

More than f members without their log cannot be seated. If the seated ones are then fewer than a quorum, the view cannot end and the chain cannot go on.

A cluster that is stopped seconds after its genesis, when only one or two members hold the genesis block, does not resume. It has to start again with empty stores (Delos-wwke).

A member that is `Config.epochsHeld` epochs (50 in CHOAM unless set otherwise) or more behind the others gets the epochs they have dropped from the logs of the others, and goes on in the same view, if f+1 correct members which have ordered them keep a log on disk (see ADR-0014, "Handing over lost epochs"). For that every log names the units of each epoch that was ordered, 32 bytes for a unit.

### Invariants a change must not break

1. Once a seat is taken the view key exists only in the log of its view. It is synced there before its first signature.
2. A statement is in the log, and synced, before a message that shows it leaves the member.
3. A key signs in one committee only.
4. A member whose log is lost or damaged does not take its seat.
5. A replay reaches the same preblocks and the same next committee as the first run.
6. A member with a stored chain never forms a genesis.
7. A database that was not closed in order is not used for execution.
8. A member signs one block for each height, before and after a restart.
9. The next committee depends on ordered data only, and not on the membership a member knows.
10. A member drops only blocks below a checkpoint of which it has the state.
11. A log says of an epoch that it was ordered, or given, only if all units of that order are in the log before.

Tests: `FileConsensusLogTest`, `ConsensusNotesTest`, `StoredChainTest`, `HeldCheckpointTest`, `ViewAssemblyRestartTest`, `ViewAssemblyQuorumTest`, `AdministrationJoinTest`, and in `sql-state` `RestartFromStoreTest`, `RestartStallTest` and `ReopenedStateTest`, which stop and start whole committees.

## Alternatives considered

Writing the views a member held and the joins it verified to its log, to replay the same choice. This was built first and removed. It repeats a member's own view of the membership, and members that saw different memberships still chose differently.

Keeping the keys in a file of their own. Rejected. A member could then hold a key without the record of what it had signed, and contradict itself.

Forming a new genesis after a full stop, as before. Rejected, since it drops the chain.

Starting a new view on restart without the old committee's keys. Rejected, because the certification of the next view needs the committee of the last one (inferred).

## References

- ADR-0004 (consensus design), ADR-0005 (deterministic SQL state), ADR-0014 (epochs), ADR-0016 (joining and catching up).
- `docs/UPGRADE_PROCEDURES.md`
