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

Assumed: a block that is stored stays stored, a checkpoint restores the whole state, and a transaction gives every member the same result. A loss of power is not in the model, nor is a member that joins from a checkpoint of others.
