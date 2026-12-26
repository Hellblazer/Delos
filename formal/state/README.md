# Does a member come back with the right state?

[StateRestart.tla](StateRestart.tla) has one member that executes the blocks of the chain in its SQL database. It can be stopped or killed at any point, within a block too, and starts again from its database and its block store. H2 reserves values of sequences ahead of their use, and a database that was not closed has lost them. If the member went on with such a database, its state would differ from that of the others.

**Result.** The state is always that of a member that never stopped (SameState). The member starts after every stop (Starts), and gets to the end of the chain (Finishes).

| Configuration | Changed | Result |
|---|---|---|
| StateKill | | SameState, Starts and Finishes hold |
| StateMarkLeft | the mark of a clean close is not removed when the database is opened | SameState is violated |
| StateAnyDatabase | the member goes on with a database that has no mark | SameState is violated |
| StateReachReplaced, StateReachGoneOn | | show a start that executes the chain again, and one that goes on with the database |

Five blocks of two transactions, and four stops or kills. The other configurations have three blocks and two.

Java at `0149f59e`: Start is `StoredChain.restore` with `StateFiles` and `SqlStateMachine.replaceUnclean`, Stop is `SqlStateMachine.close`. The blocks before the last checkpoint but one are dropped, as `BlockDispatcher` does with `MVBlockStore.gcFrom`.

Assumed: a block that is stored stays stored, a checkpoint restores the whole state, and a transaction gives every member the same result. A loss of power is in the next model. Not in either is a member that joins from a checkpoint of others.

# And if it loses power?

[StatePower.tla](StatePower.tla) is the same member with a loss of power, which can also take blocks from the store that were not synced.

**Result.** The state is still that of a member that never stopped (SameState). The member starts after every stop (Starts) if the block store is synced as it stops, before the database is marked as closed. Without that the database can be ahead of the blocks, and the member refuses to start.

| Configuration | Changed | Result |
|---|---|---|
| PowerSynced | | SameState and Starts hold, with three stops, kills or losses |
| PowerNoSync | the store is not synced at the stop | SameState holds |
| PowerNoSyncStarts | the same | Starts is violated |

Java at `63722c27`: Stop is `CHOAM.stop`, which syncs the store, and then `SqlStateMachine.close`. The rest is as above.

Assumed: what is synced is not lost, and a checkpoint is as lasting as its block.

# How often is a write applied that is submitted again?

[Retry.tla](Retry.tla) has a client with one write. An attempt that is cancelled by a change of view, or times out, is followed by another, which is a transaction of its own. The one that was given up can still be ordered, and the client can lag behind the chain.

**Result.** With an [idempotency key](../../sql-state/README.md#idempotency-keys) the write is applied at most once (AtMostOnce) if the key is kept long enough. With at most a attempts, each ordered or given up within w blocks, it has to be kept for a·w − 1 blocks: 8 for three attempts of three blocks, and 7 are too few. Without a key a write with a retry can be applied twice. A client that is told that its write was applied can rely on it (ToldRight). One whose last attempt was given up cannot know.

| Configuration | Changed | Result |
|---|---|---|
| RetryKeyed | three attempts, the key kept for 8 blocks | AtMostOnce and ToldRight hold |
| RetryTooShort | kept for 7 | AtMostOnce is violated |
| RetryNoKey | two attempts without a key | AtMostOnce is violated |
| RetryOnce | one attempt without a key | AtMostOnce and ToldRight hold |
| RetryCopied | a faulty member submits an old attempt again after the key is forgotten | AtMostOnce is violated |
| RetryCopiedKept | the same, while the key is kept | AtMostOnce and ToldRight hold |
| RetryReachApplied, RetryReachNot, RetryReachRefused | | show a write that was given up and is applied, one that is not, and a second attempt that is answered from the key |

These limits are those that the README of sql-state and the comments of `Session.submit` and `Mutator` give. The session bounds its attempts in time and not in blocks, so Within is an assumption about how fast blocks are made.

Java at `0149f59e`: Submit is `Session.submit` in `retryNesting`, GiveUp is `Session.setView` or the timeout, Block is `SqlStateMachine.beginBlock` with `IdempotencyLedger.prune`, and `execute` with `find` and `record`. The keyed methods of `Mutator` turn a refusal into the first result.

Left out: work that fails, DDL that commits before a failure, and changes of the retention.
