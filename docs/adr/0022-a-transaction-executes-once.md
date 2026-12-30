# ADR-0022: A transaction is of one view, and executes once

## Status

Proposed on 2026-12-26. It replaces the decision of 2026-12-23 to leave the replay of transactions open and document it.

## Context

A committee member that takes a transaction answers that it has. If it then stops, or falls out of consensus, the transaction is in none of the units that are ordered, and nobody tells the submitter. Its future ended with the timeout. The submitter could not offer the transaction to another member, since a transaction that was ordered twice was executed twice. For the same reason a call that ended without an answer failed the submission, and a view change cancelled whatever was waiting.

A source, or a faulty committee member, could also have a transaction executed again whenever it liked.

## Decision

1. A transaction names the view it is submitted in, by the hash of the block that began the view. The signature of the source covers it.
2. The committee of a view puts only transactions of that view into its blocks, and each of them once. Two are the same if source, nonce, view and content are the same. The signature does not count, as whoever passes a transaction on could change it to another valid form.
3. The session offers the same transaction to the next member in turn while it has no result: with backoff when a member refused it or could not be reached, and when a member took it or does not answer, after 3 seconds, then 6, 12 and 24, and every 24 seconds from then on. Refusals do not lengthen this wait. Once a member may have taken it, a refusal by another does not make the submission fail. If none may have, it fails when more members have refused it as invalid than can be faulty. A member that refuses twice counts once. `Session.submit` returns once the first member has answered or the result is there, and after 3 seconds at the latest: it does not wait for the call to a member that is cut off, which ends after `callTimeout`. A member that has left a call without an answer for a second gets no other transaction until the call has ended.
4. When its view ends, the session submits the content of a transaction that was not executed in the next view, as a new transaction. The committee of the next view does not take the old one, and this member has executed every block of the old view, so the old one was not executed and never will be.
5. A member that takes up a view without having executed the blocks before it, from a checkpoint, cannot tell. It cancels what was waiting.

The producer decides point 2 in `processTransactions`, when it makes blocks of the consensus output. That output is the same, in the same order, at every correct member, so all of them leave out the same. Nothing is checked when a block is executed.

### Why the checkpoint has nothing of it

What was ordered matters only to the members that make the blocks of the view, until the view ends. A committee member that starts again in the view is given all consensus output of the view again from its log (ADR-0019), and comes to the same set. A member that joins or catches up executes certified blocks as they are. The next view takes none of these transactions, so the set begins empty.

### Nonces

A session counts its nonces from a random number. If it began at 0, a member that starts again in a view could submit the same content with the nonce it had before, and the committee would take it for a repetition.

## What it does not cover

- With `retries`, each attempt is a transaction of its own. One that timed out may be executed as well as the next.
- A future that times out does not say whether the transaction was executed or still will be.
- Nor is a failed submission (`TransactionFailed`) proof that it was not. All members that were asked have answered that they do not take it, but a faulty one can say so and have it ordered nevertheless. If every member that was asked is correct, it was not executed.
- A member that has halted because an epoch closed stays halted until the next view (ADR-0014).

## Consequences

- A committee member keeps the hash of every transaction ordered in the view until the view ends. That is of the order of 100 bytes each, by calculation, so long views with many transactions need the memory. A view that cannot end needs more and more, but it also keeps all its consensus output for a restart (ADR-0019), which is larger.
- A transaction can be in the units of several members when its result takes longer than 3 seconds. It then costs bandwidth, but is in a block once. If nobody refuses it, that is four offers with the default timeout of 30 seconds.
- The members take turns for all transactions of a session together, so the next offer of one can go to the member that has it already.
- The format of the transaction, its signature and its hash have changed. All members have to run a version with this, and older chains cannot be gone on with.
- The timeout is for the submission as a whole. Before, it began again when a member took the transaction.

## Verification

- `TransactionVerificationTest`: a transaction given to every member, submitted again, or put into its units by a faulty member executes once at every member, and one of another view not at all. A member that takes transactions and has left consensus holds up none of them.
- `SessionTest`: the offers after a member took it or does not answer, also after refusals, how a submission that nobody executes ends, the next view, a gap, and a session that has stopped.
- `FoundingClusterTest`: transactions submitted across several views execute once each, and a member that starts again in a view leaves out what was ordered before.
- `HaltedMemberTest`: a halted member refuses, and takes transactions again in the next view.
