# ADR-0018: Rules for key histories

## Status

Implemented; provisionally accepted by the owner on 2026-12-25, review to come.

## Context

An identifier's keys are given by its key log: an inception event, then rotations that replace the keys and interactions that do not. Each event names the one before it. A rotation reveals the keys whose digest the previous establishment event committed to.

Several kinds of log hold these events: `MemKERL` in memory, `UniKERL` and `UniKERLDirect` in a database, a replicated log over `sql-state`, and the DHT in Thoth. Events reach them from the controller, from other members and from applicants, in any order and more than once. All of them have to reach the same state, and a key that has been rotated out must not be able to extend the log.

This record describes the rules for accepting an event, how an event is named, how a chain from outside is checked, and how a controller recovers from an append whose outcome it does not know.

## Decision

### An event is named by its signed bytes

`KeyEvent.getSignedBytes()` returns the bytes that the event's authentication signs. They hold everything the event decides. `KeyEventImpl.hash` is the digest of those bytes only.

The rest of the encoded event can be changed by anyone who passes it on without making its signature invalid. A digest over the whole encoding would therefore give two copies of one event different names, and the next event could name only one of them.

### An event extends the current state

`KeyEventProcessor.admit` decides whether an event may be appended. The rules are applied in this order.

1. If the log holds an event at these coordinates with the same digest, the event is already there. The stored state is returned and nothing is written.
2. If the identifier is not known, the event goes on to the checks in `process`.
3. A second inception for a known identifier is refused.
4. An event that follows the current state is admitted.
5. A rotation may follow an earlier event if only interactions come after that event. It then supersedes those interactions. This is recovery: the pre-committed next key outranks the key that signed them.
6. An event whose previous event is not in the log is reported as missing it. Anything else conflicts with the log and is refused with `InvalidKeyEventException`.

On its own an interaction supersedes nothing. A rotation supersedes a rotation only for a delegated identifier, by the word of its delegator, as described next.

### An event of a delegate counts only with its seal

The inception and the rotations of a delegated identifier need a seal in the log of the delegator: an interaction or a rotation there that names the event by its digest. Without it the event is not taken (`MissingSealException`). That is no refusal, as the seal can still arrive. A log that holds the delegator itself looks there. A replica of the DHT asks the replicas of the delegator (`SealedLogs`), and looks again whenever the log is read, so a rotation stops counting once a rotation of the delegator has taken its seal out.

Two rotations of a delegate can follow the same event, for example if somebody has stolen its next key. The seals decide.

- A rotation whose seal is gone gives way to one that has a seal.
- Of two that are sealed the one sealed later counts, unless the other had a follower that was sealed before that. What counts is the last event of the delegator that names the rotation, so sealing it once more makes it the later one. So an old key cannot undo a rotation that the delegate has gone on from.

KERI has the same rule but goes by what a log holds when the later rotation arrives. Here the order of the seals decides, so that logs which are told in different orders come to the same state.

A certificate cannot show a rotation of a delegate, since it does not hold the log of the delegator. Members learn of it from the logs.

**Accepted limit.** If a delegator seals a rotation, seals another in its place, and then seals a follower of the first, it contradicts itself. Members can then keep different logs of that delegate and go on disagreeing about it, and about identifiers that this delegate has delegated in turn. No others are affected. KERI calls such logs irreconcilable and has no rule for them either. The owner accepted this on 2026-12-26.

### A rotation brings the interactions it follows

A replica can hold false interactions, signed with the current key by somebody else, where the controller has made its own. Rule 6 refuses the controller's, and then the rotation after them lacks its previous event. The replica would never get the rotation that retires the key.

So events that are appended together are first looked at together (`KeyEventProcessor.recovery`). They take the place of all that the log has after the event that the first of them follows if

- the first is an interaction that follows the last establishment event of the log, or an interaction after it that the log has,
- one of the interactions conflicts with the log, and
- they are interactions, each following the one before, and then a rotation.

Each is checked like any new event, and nothing changes unless all are good. Without the rotation the interactions are refused as before. The rotation is what decides, as only the controller has the pre-committed next key. It does not show who signed the interactions before it, only that the controller went on from them.

Reconciliation puts such a chain together from what arrives and what is stored. If a part is missing, the member asks the same peer for the whole log, up to 8 answers of 2 MB. A longer log is not repaired this way.

### What is checked on every new event

`KeyEventProcessor.process` and `Validator` check the following.

- The previous event exists and belongs to the same identifier.
- An interaction or a rotation names the digest of the stored event it follows. Coordinates alone do not show this, since conflicting events can share them.
- The signature verifies over the signed bytes. An establishment event is checked against the keys it declares, and an interaction against the keys of the state. There may not be more signatures than keys.
- The sequence number is one more than that of the previous state, and 0 for an inception.
- An inception names no previous event, and a self-addressing identifier is the digest of its inception statement.
- The keys and the signing threshold of a rotation match the digest that the previous establishment event committed to.
- Weighted thresholds have positive weights with denominators of at most 1000 (`SigningThreshold.MAX_DENOMINATOR`), and each group of weights sums to at least 1.

A replica that holds the wrong one of two conflicting interactions refuses the rotation that follows the other. It takes the rotation together with the interactions before it (`KeyEventProcessor.recovery`), and these replace the ones it had. The controller sends them along if the log lacks them, and so do the other replicas when they reconcile. If the rotation were taken alone, the logs of the replicas would stay different.

### A controller goes on from its own events

Whoever has the current key can sign interactions that the log takes. `StereotomyImpl` keeps the interactions it made since the last rotation with the keys, and builds the next event on these. Those that only the log has are reported with a warning, and the next rotation removes them. A key store that was restored from an older copy lacks the later interactions, so the next rotation removes those as well. An identifier that was delegated with a seal in a removed interaction has to be sealed again, or the DHT no longer counts it.

The controller does not add an interaction when the log lacks 1000 of those before it, or 1 MB, as a rotation has to bring them in one message. The gRPC services for a log do not report a refusal as one yet, so a controller behind them takes it for an append that was not confirmed.

### A chain from outside is checked in two steps

`KerlValidator.validateChain` replays a presented chain in an empty log, so that the chain has to be valid in itself. Whether it agrees with what the receiver knows is a separate question, and the caller has to ask it.

`Gorgoneion.refuseConflicting` asks it for enrolment. If the identifier is known, the presented chain must contain the establishment event whose keys are current here, compared by signed bytes at its sequence number. A chain that leaves it out is refused, whatever its length.

### A vote on an event counts copies as one

Members of the DHT can hold copies of an event that differ outside the signed bytes. `KerlDHT.nameOf` names a copy by its coordinates, its previous event and its digest, so that such copies count together. A copy whose signature has not been found good keeps the signature as part of its name, and so does not count for the event.

### A controller finishes an unconfirmed rotation first

An append to a remote log can fail after some members have taken the event. If the controller then made a new rotation from the same state, there would be two.

`StereotomyImpl` therefore keeps a rotation whose append neither succeeded nor was refused. It appends the same rotation again before any other event of that identifier. The replaced keys are deleted only after the append has succeeded. A refusal, which is `InvalidKeyEventException`, `UnmetSigningThresholdException` or `UnmetWitnessThresholdException`, ends the attempt, and the current keys stay.

## Consequences

Every kind of log decides alike, because all of them use `KeyEventProcessor`. Receiving an event twice, or in another encoding, changes nothing.

A log that refuses an event says so with an exception. A caller must not read a refusal as a failure to reach the log.

### Invariants a change must not break

The tests are in `stereotomy` unless another module is named. They run against the memory and the database log where the rule concerns both.

1. An event chained to an earlier state is refused unless it is a recovery rotation. `KerlForkTest.retiredKeyCannotExtendTheLog`, `successorsOfAForkAreRefused`, `rotationSupersedesInteractions`.
2. An event has one name, whatever its encoding. `KerlForkTest.aChangedCopyDoesNotReplaceTheEvent`, `aRepeatedRotationIsTheSameEvent`.
3. Repeating an event leaves the current state alone. `KerlForkTest.replayLeavesTheCurrentStateAlone`.
4. An interaction names the event it follows, and every event stays within its identifier. `KerlForkTest.interactionMustNameThePriorEvent`, `eventMustChainToItsOwnIdentifier`, `theFirstEventFollowsNoOther`.
5. A rotation that follows a conflicting interaction is taken only with the interactions before it. `KerlForkTest.aRotationDoesNotFollowAConflictingInteraction`, `aRotationBringsItsInteractions`, and `ReconciliationTest.aMemberWithFalseInteractionsTakesTheRotation` in `thoth`.
6. An unconfirmed rotation is appended before the next event, and a refused one leaves the keys. `KerlForkTest.anUnconfirmedRotationComesBeforeTheNextEvent`, `refusedRotationKeepsTheKeys`.
7. A chain that is valid in itself is still compared with the known state at enrolment. `RetiredKeyTest.aLongerForkOfAKnownKerlIsRefused` and `applicationWithASupersededKerlIsRefused` in `gorgoneion`.
8. An identifier without known keys verifies nothing. `RetiredKeyTest.nothingVerifiesAgainstAnUnknownMember` in `gorgoneion`.
9. A controller builds only on its own events. `KerlForkTest.theOwnerGoesOnFromItsOwnEvents`, `theSealOfADelegationStays`.
10. Weighted thresholds can be met and are read from the event. `WeightedThresholdTest`.
11. An event of a delegate counts only with its seal, and the order of the seals decides between two rotations. `DelegationSealTest`, and `DelegationForkTest` and `DelegationSealDhtTest` in `thoth`.

### Upgrade effect

The digest of an event differs from that of earlier builds, so logs stored by them are not valid. All members of a group have to run the same build, and replicated logs have to change over together. See `docs/UPGRADE_PROCEDURES.md`.

## Alternatives considered

Naming an event by its whole encoding, as before. Rejected, because the encoding is not covered by the signature.

Taking a rotation that names the coordinates of the last event here but the digest of another. Rejected. The log would then hold a rotation that does not follow what is before it. A replica with the wrong interaction takes the rotation together with the interactions it follows, as described above.

Checking a presented chain against the receiver's log while replaying it. Rejected. The receiver need not know the identifier, and a member's log need not hold the presented events, so a good chain could be refused.

Taking the longer of two chains. Rejected. Whoever holds a retired key can make a chain of any length.

Making a new rotation when the last one was not confirmed. Rejected, because members can hold the first one already.

## References

- `stereotomy/src/main/java/com/hellblazer/delos/stereotomy/processing/KeyEventProcessor.java`
- `stereotomy/src/main/java/com/hellblazer/delos/stereotomy/processing/Validator.java`
- `stereotomy/src/main/java/com/hellblazer/delos/stereotomy/processing/KerlValidator.java`
- `stereotomy/src/main/java/com/hellblazer/delos/stereotomy/StereotomyImpl.java`
- `gorgoneion/src/main/java/com/hellblazer/delos/gorgoneion/Gorgoneion.java`
- `thoth/src/main/java/com/hellblazer/delos/thoth/KerlDHT.java`
- Commits: `a54504f6` (name an event by its signed bytes), `b8502da7` (conflicting events, repeated rotations, thresholds), `4aaf00d1` (results of the review of the key logs), `471e125d` (a repeated commit retires the keys), `f0592b45` (copies count as one vote), `4da82f41` and `13a9651e` (current keys at enrolment), `e4b5b283` (refuse a chain that forks from the known one), `e78b3715` and `bfad1dca` (which copies count).
- ADR-0002 (KERI implementation), ADR-0013 (Thoth and Byzantine faults).
