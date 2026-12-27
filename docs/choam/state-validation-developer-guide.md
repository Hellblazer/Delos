# Validating the State of CHOAM, for Developers

What the flag `STATE_VALIDATION` does, and what to change along with the state machine. How to turn it on is in
[the page for operators](state-validation-operator-guide.md).

## The parts

All are in `com.hellblazer.delos.choam.support`.

| Class | What it is |
|-------|------------|
| `ValidatingCombineTransitions` | Wraps the transitions of `Combine`. `CHOAM` uses it if the flag is on when it is constructed |
| `StateSnapshotCapture`, `CHOAMStateSnapshot` | Read the state of a `CHOAM` into a record |
| `StateTransitionMatrix`, `TransitionSpec` | What must hold before and after each transition, for each state |
| `StateTransitionValidator`, `ValidationResult` | Apply the matrix to a snapshot, and count |
| `CHOAMStateInvariant` | What must hold within each state. Tests use it. The wrapper does not check it |

For each transition, the wrapper takes a snapshot, checks the precondition, calls the real transition, takes another
snapshot, and checks the postcondition. What it does with a violation depends on `FeatureFlags.ValidationMode`.

The snapshots are taken outside the lock of the state machine, field by field. Each field is read safely, but they need not
belong to the same moment.

`ByzantineDetectionMapper` sorts a `ValidationResult` into a `ByzantineViolationType`, by the words in its message. Its tests
call it. The wrapper does not hand it anything, and no violation reaches the detection of faulty members.

## Adding a transition

1. Add the method to `Combine.Transitions`, and what it does in each state to `Combine.Mercantile`.
2. Override it in `ValidatingCombineTransitions`:

   ```java
   @Override
   public Combine.Transitions rotateViewKeys() {
       return validateTransition("rotateViewKeys", delegate::rotateViewKeys);
   }
   ```

3. Add it to `StateTransitionMatrix.initializeMatrix()` for every state it can be called in, those where it does nothing
   included. A transition that is not in the matrix counts as a violation. The target is null for one that stays in
   its state, and for a push or pop:

   ```java
   add(OPERATIONAL, null, "beginCheckpoint",
       snapshot -> snapshot.started() && snapshot.hasHead() && snapshot.headHeight() > 0,
       (pre, post) -> post.fsmState().equals("CHECKPOINTING"),
       "Begin checkpoint: OPERATIONAL → CHECKPOINTING (FSM push)"
   );
   ```

4. Change the expected count in `StateTransitionMatrix.isComplete()`.
5. For a new state, add an invariant to `CHOAMStateInvariant`, and the state to its `forState`.

An entry action can start another transition at once. So the state after a transition may be a later one than its target,
and the postcondition has to allow it.

## Tests

`StateTransitionMatrixTest`, `StateTransitionValidatorTest`, `CHOAMStateInvariantTest` and
`ValidatingCombineTransitionsTest` test the parts:

```bash
./mvnw test -pl choam -Dtest='StateTransition*Test,CHOAMStateInvariantTest,ValidatingCombineTransitionsTest'
```

They work on snapshots that the test makes. The times in the comments of the classes are the aims of the design.
