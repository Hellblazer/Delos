# ADR-0023: Observers confirm the votes on a Fireflies view

## Status

Proposed on 2026-12-26.

## Context

The observers of a view vote for the next one, and three quarters of the rings (Q) installed it. One observer that sent one vote to some members and another vote to others could have two views installed. An observer that stopped, and started again in the same view without knowing its vote, could do the same without being at fault. So could the replacement of observers that were lost: members that had shunned different ones counted the votes of different observers.

## Decision

1. The observers are fixed by the view, and stay the same until the next one, whoever is lost.
2. In each attempt an observer votes, and then confirms Q votes of that attempt, once. The confirmation names these votes by their digests. If all of them are for one ballot it confirms that ballot, and else none. Everyone derives that from the votes, so a confirmation cannot claim another ballot.
3. Q confirmations of one ballot in one attempt install the view. Votes alone do not.
4. A vote in a later attempt names Q confirmations of the attempt before. If one of them is of a ballot, the vote has to be for that ballot.
5. A message counts only once everything that it names is here and counts too. What is missing comes by gossip. A member always takes what another observer names, and what that follows from, however much else its sender has said.
6. An observer stores what it says before it sends it, with the messages that it follows from (`VoteStore`, `VoteFile`). Views are numbered, and the number is stored too. If the observer starts again in the same view it goes on from there. In an earlier view than the stored one it says nothing until it is back in that one. If nothing is stored it says nothing until it has left the group and is admitted again.
7. A member that has installed a view gives the confirmations for it to those that are still in the view before.

With N rings of which t may be faulty, Q is the larger of 3N/4 and (N + t)/2 + 1, and at most N - t. Any two sets of Q observers then have a correct one in common, which says one thing in each attempt. So a ballot that could have been installed is in every set of Q confirmations, and all later votes are for it.

## Small views

With four rings:

| Members | Votes needed | |
|---|---|---|
| 1 | 1 | Changes its view alone. It waits for three joins first |
| 2 | 3 | Never changes. A cluster does not form it by itself |
| 3 | 3 | Changes only while all three are there |
| 4 | 3 | One may be silent or faulty |

## What it does not cover

- An observer that times its false votes well can keep a view change from ending, attempt after attempt. No two views are installed, but there may be none. There is no rule to break such a tie.
- If more than N - Q of the N observers are lost or silent, the view stays until enough are back. A member that the others have shunned cannot come back within the view. So four members stay in their view for good if one has lost its vote file and another one crashes.
- An observer that has lost its vote file does not leave by itself. It has to be stopped until the others have removed it, and joins as a new member when it is started after that.
- An older copy of the vote file, put back, lets an observer vote twice. So does running one member on two hosts. On one host the file is locked.
- Several faulty observers together can make the others keep many of their messages if a view takes many attempts.

## Open

- An observer without a vote file is told by its gateways that it was just admitted. These are chosen by its seed, so one faulty seed can tell it so when it is not true.
- A vote is checked with the present keys of its observer. If it changes its keys after some have confirmed with its vote, the others cannot check that vote any more, and the view stays.

## Consequences

- A view change takes one more round of gossip among the observers, and one write to disk for each message of an observer.
- Votes grow with the number of observers, by a digest for each message that they name.
