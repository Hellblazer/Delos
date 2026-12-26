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
