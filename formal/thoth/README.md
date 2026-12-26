# Do members that hold the same identifiers end up with the same logs?

The members of the hash table ask each other in turn about what both are to hold. A request covers a stretch of the asker's events, in one order over all identifiers, with a filter of those it has. The answer brings what it lacks there, up to a limit. In [Reconcile.tla](Reconcile.tla) two or three members begin with different logs, a filter can claim an event that is not held, answers can be lost, and members of a forked identifier do not take each other's events.

**Result.** An asker ends up with all that any of the others has (GetsAll), and no log gets shorter (Forward).

| Configuration | Changed | Result |
|---|---|---|
| RecTwo | two members that both ask, and two mishaps: a wrong claim or a lost answer | both hold |
| RecTwoPages | one asks, with longer logs and stretches of two events, and one mishap | both hold |
| RecThree | one asks two others, no mishap | both hold |
| RecForked | an identifier with two histories fills the answers | both hold |
| RecForkedNoReached | the next request starts at the end of the stretch, not where the answer stopped | GetsAll is violated |
| RecSameSeed | a wrong claim of the filter comes back each time | GetsAll is violated |
| RecOnePosition | one position for all others, not one for each | GetsAll is violated |
| RecReachCut | | shows an answer that is cut short |

RecThree with two mishaps was run by hand, as it takes minutes, and holds too.

Java at `63722c27`: Round is one round of `DhtReconciliationService`, Ask is `KerlSpace.populate` with `reconcile`, and `at` is the `Position` kept for each of the others. Each request has a new seed for its filter. `ReconciliationTest`, `ReconciliationScheduleTest` and `KerlSpaceReconcileTest` test it in Java.

Assumed: a member that asks goes on asking, a filter is wrong only so many times, and what an answer brings is checked as any event is. Which history of a forked identifier is right is not in the model.

# Does a read give the last key event that was stored?

The replicas of an identifier answer with the logs they have, and `KeyLogs` works out the current state. In [LogReads.tla](LogReads.tla) there are four replicas, one of them faulty, and any of them can lag. A log can end with interactions of someone else who has the current key. Every combination of logs is checked, and every set of replicas that answers.

**Result.** Once the last event is stored, no answer leaves it out (NeverStale). If no correct replica has an interaction of someone else after the last rotation it knows, the three correct ones are enough for an answer (Ends), and a faulty one cannot prevent it (EndsWithAll).

| Configuration | Changed | Result |
|---|---|---|
| LogsHold | two establishment events, up to two interactions after each | all three hold |
| LogsThree | three establishment events, one interaction after each | all three hold |
| LogsFew | two of four replicas are enough | NeverStale is violated |
| LogsNotFixed | a replica takes a rotation without the interactions it follows | Ends is violated |

LogsNotFixed is why a rotation is taken only together with the events before it ([ADR-0018](../../docs/adr/0018-key-history-rules.md)). Otherwise the logs of correct replicas stay different, and their answers do not count together.

Java at `b60f90be`: Precedes, HasAll and Counts are `KeyLogs.Log.precedes`, `has` and `KeyLogs.told`. Agreed is the case that a majority answers with the same state.

Assumed: every event in a log is valid, all establishment events are of the one controller, and the replicas stay the same. There are no steps, so nothing is said about how long an answer takes.
