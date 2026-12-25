# ADR-0019: Restart of a fully stopped cluster

## Status

Proposed. The owner has asked for the restart to be part of the next release. This record describes the design. The code is under review on its own branch and is not in the tree at the commit this file was written against. The first review asked for changes that are not in yet, and the invariants below are what the merged code has to hold. Whoever merges it has to check this record against the merged code and change the status.

## Context

A committee member of a CHOAM chain signs its units, votes and block validations with a key made for one view. The key was held only in memory. When every member of a committee stopped, the keys were gone, no further block could be certified, and the chain could not go on. Members started again after a full stop formed a new genesis over the old chain instead.

A restarted cluster has to continue the chain it had, and no member may contradict anything it signed before it stopped.

## Decision

The guiding idea is that a restarted member is only a slow member. The others cannot tell it from one that was cut off for a while.

### A consensus log for each view

Ethereal writes every unit, prevote and commit to a log before it changes its state, and syncs the log before any message that depends on it leaves the process.

The key of the view is the first entry of that log, and is written and synced before it signs anything. There is no other copy. A member that has lost the log has therefore lost the key as well. It cannot sign with a key whose earlier statements it has forgotten. It sits out the view as a client and can be seated again in a later one.

### Starting again

On start a member verifies the chain in its block store and restores the head. It then waits until the members of its committee are known in the membership, or after a number of attempts until a quorum of them is, and takes up its seat.

The log is replayed epoch by epoch, and the member stays silent towards its peers until the replay is done. The replay yields the same preblocks in the same order, so block production and the assembly of the next committee go through the view again and reach the same point. Validations for blocks that are not certified yet are offered after the replay.

The assembly of the next committee also depends on the membership, which consensus does not order. The views a member held and the joins it verified are therefore written to the log as notes, and are read back in the replay.

A stop can fall in the middle of a view change, with some members a block ahead of others. A restarted member asks the others for blocks it has missed.

Nothing changes on the wire or in the certification of blocks.

### The SQL state

H2 loses reserved sequence values when its process is killed, so a database that was not closed in order can differ from those of the other members. A marker beside the database records an orderly close. It is removed before the database is opened and written again after an orderly shutdown between two blocks. A database without the marker is set aside under another name and is built again from the last checkpoint, or from genesis, if the member holds every block since. The one set aside is never deleted.

## Files, and rules for operators

Beside the block store there is a directory named after it with the suffix `.consensus`. It holds one log for each view and a file of keys that were offered for a coming view and are not used yet. Only the owner of the process can read them.

- The private keys in it are not encrypted. Protect the directory as you would any private key.
- Move, keep or delete the block store and its `.consensus` directory together.
- Never restore one of them alone from a backup. An older log does not know the member's later votes.
- A node with a block store in memory has no log and cannot be restarted into its chain.
- Rebuilding the SQL state executes the stored blocks again. Side effects of event handlers happen again too.
- When single nodes are replaced in a running cluster, do it one at a time and wait until each is seated.

## Consequences

A cluster can be stopped as a whole and go on with its chain.

Every unit and vote is synced to disk before it is announced. That costs time in each round. The cost has not been measured for this record.

More than f members without their log cannot be seated. If the seated ones are then fewer than a quorum, the view cannot end and the chain cannot go on.

### Invariants a change must not break

1. Once a seat is taken the view key exists only in the log of its view. It is synced there before its first signature.
2. A statement is in the log, and synced, before a message that shows it leaves the member.
3. A key signs in one committee only.
4. A member whose log is lost or damaged does not take its seat.
5. A replay reaches the same preblocks and the same next committee as the first run.
6. A member with a stored chain never forms a genesis.
7. A database that was not closed in order is not used for execution.

## Alternatives considered

Keeping the keys in a file of their own. Rejected. A member could then hold a key without the record of what it had signed, and contradict itself.

Forming a new genesis after a full stop, as before. Rejected, since it drops the chain.

Starting a new view on restart without the old committee's keys. Rejected, because the certification of the next view needs the committee of the last one (inferred).

## References

- ADR-0004 (consensus design), ADR-0005 (deterministic SQL state), ADR-0014 (epochs), ADR-0016 (joining and catching up).
- `docs/UPGRADE_PROCEDURES.md`
