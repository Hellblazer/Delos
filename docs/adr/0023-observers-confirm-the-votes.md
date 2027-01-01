# ADR-0023: Observers confirm the votes on a Fireflies view

## Status

Proposed on 2026-12-26.

## Context

The observers of a view vote for the next one, and three quarters of the rings (Q) installed it. One observer that sent one vote to some members and another vote to others could have two views installed. An observer that stopped, and started again in the same view without knowing its vote, could do the same without being at fault. So could the replacement of observers that were lost: members that had shunned different ones counted the votes of different observers.

## Decision

### Votes

1. The observers are fixed by the view, and stay the same until the next one, whoever is lost.
2. In each attempt an observer votes, and then confirms Q votes of that attempt, once. The confirmation names these votes by their digests. If all of them are for one ballot it confirms that ballot, and else none. Everyone derives that from the votes, so a confirmation cannot claim another ballot.
3. Q confirmations of one ballot in one attempt install the view. Votes alone do not.
4. A vote in a later attempt names Q confirmations of the attempt before. If one of them is of a ballot, the vote has to be for that ballot.
5. A message counts only once everything that it names is here and counts too. What is missing comes by gossip. A member always takes what another observer names, and what that follows from, however much else its sender has said.
6. A member that has installed a view gives the confirmations for it to those that are still in the view before.

### Who counts

7. A ballot is the members that leave, those that join, and the observers of the view that these make. For each observer it lists the last event that established its keys, and its run.
8. A run is a random id. A member makes one when it first starts, and keeps it with what it has said (`VoteStore`, `VoteFile`). Its note names it.
9. In a view only messages of the listed run count, signed with the listed keys, whatever keys the observer has since. It holds these in memory until the next view.
10. If a ballot is voted for again and no ballot was confirmed, the list comes from the votes of the attempt before. The keys are the last that more than t voters know, and none that the present view has replaced. The run is one that more than t voters name. If there is none, though Q voters list the observer, it is the one that most of them name. If fewer list the observer, each takes the run in the observer's note.

### Restarts

11. An observer stores what it says before it sends it, with the messages that it follows from. If it starts again with these it is the same run and goes on from there. In an earlier view than the stored one it says nothing until it is back in that one, and in a group that it has left for another one it says nothing at all.
12. Without them, or without the listed keys, it is another run. It stays a member, but its votes do not count until a view lists that run.
13. An observer whose note names another run than the list is a reason for a view change, though nobody joins or leaves. After that the same observer is no such reason for 1000 rounds, or a faulty one could keep the view changing. A change of keys alone is no reason.

### The place of a view

14. The id of a view follows from its members, so a view after rule 13 has the id of the one before. All messages between members name the place of the view instead: a digest of the random origin of the group, the number of views before this one, and their ids. Votes, notes, accusations and gossip of one view are therefore of no use in another one. `View.getCurrentViewId()` and the listeners have the id, and listeners are not told of a view with the same members.

With N rings of which t may be faulty, Q is the larger of 3N/4 and (N + t)/2 + 1, and at most N - t. Any two sets of Q observers then have a correct one in common, which says one thing in each attempt. So a ballot that could have been installed is in every set of Q confirmations, and all later votes are for it.

### A member that is voted out

15. A member that finds that the next view is without it does not install that view. It stays in the one it is in, votes for nothing more, and refuses those that want to join through it. It comes back only by joining with a new `View`. `View.votedOut()` tells its application so. As the others refuse a member that they have removed, they answer its gossip with the votes that removed it, and with nothing else, as they do for a member that is one view behind. When it still has to vote for a ballot without itself, it lists the same observers for it as the others do.

## Small views

With four rings:

| Members | Votes needed | |
|---|---|---|
| 1 | 1 | Changes its view alone. It waits for three joins first |
| 2 | 3 | Never changes. A cluster does not form it by itself |
| 3 | 3 | Changes only while all three are there |
| 4 | 3 | One may be silent, faulty, or another run |

## When a group stops

A view change needs Q of the N observers. If more than N - Q of them are gone, silent or another run at the same time, the view stays as it is, and does not recover by itself unless enough of them come back with what they have stored:

| Observers | Votes needed | The view stays if so many are lost before the next one |
|---|---|---|
| 4 | 3 | 2 |
| 7 | 5 | 3 |
| 10 | 7 | 4 |

They can come back after the others have voted for a view without them too. Whoever has cast that vote refuses a member that asks to come back only if the other observers that it counts on are enough to install the next view. It counts on none that it has given up on, that still has to come back, or that is another run. So it takes back those that the view cannot change without, and if the vote goes through later all the same, whoever it leaves out asks to join the next view. That vote comes once a member has not answered for the time it has to rebut, and `quietTime` after it. A member whose view was stopped while its process goes on is as good as gone here, and has that time twice: before it is accused, and to rebut.

One that comes back needs the answers of so many of the other observers that the rest could not leave it out: 2 of 3, 4 of 6 or 6 of 9. So if still more than the table says are lost at once, they cannot come back, and the view stays for good.

A view of fewer than Q members never changes again, and nobody can join it. So no observer casts a vote of its own for such a view, such as one of two that are left of four. A ballot that follows from the votes of others is taken as it is.

If enough do not come back, an operator has to stop all the members that remain, and only then start a new group with one of them. If some of the old group go on, there are two groups.

## What it does not cover

- An observer that times its false votes well can keep a view change from ending, attempt after attempt. If only Q observers count and it is one of them, it need not time them. No two views are installed, but there may be none. There is no rule to break such a tie.
- An older copy of the vote file, put back, lets an observer vote twice. So does running one member on two hosts. On one host the file is locked.
- Whoever has stolen listed keys counts as that observer until the next view.
- The 1000 rounds of rule 13 begin with each view that lists another run of the observer, and with each view of the same members that finds it with another run, whether it lists that or not. So the second restart in a short time can take that long to be listed, and so can a first one while the view changes for the restart of another observer. The observer counts as lost until then, and if too many are lost in that time the view stays for good.
- If an observer has started again and only some voters know it, no run may have enough names. One faulty voter can then have a run listed that does not exist, and the observer waits as above.
- A member that replaces its keys twice at once can be listed with the first of the two, which it never held here. It does not count until the next view, and nothing starts that for this reason.
- A member that comes back to a group which it has left for another one does not vote there any more, as long as it keeps that store.
- With `VoteStore.NONE` every restart is another run. Members that are to vote again at once after a restart need a `VoteFile`.
- A member that is more than one view behind is not given what it has missed, and nobody accuses it. It stays where it is until it is started again, and counts as lost. Nothing reports it.
- So a member that is voted out is told only if it asks before the view of the others has changed once more. A member that has itself shunned all the others does not ask.
- A founder that loses its store while it is alone starts another group.
- Several faulty observers together can make the others keep many of their messages if a view takes many attempts.

## Consequences

- A view change takes one more round of gossip among the observers, and one write to disk for each message of an observer.
- An observer's own vote leaves out only who was given up on at least 40 rounds and `quietTime` before, or who was shunned for what it did. The end of all waiting can come a moment after a live member was given up on, and its answer would come too late. A ballot that follows from the votes of the others is taken as it is. A member that the next view keeps though some have shunned it is told of that view by them too, and has the time to answer and `quietTime` from then on.
- Q equal votes, or Q confirmations of one ballot, count in the gossip round in which the last of them comes. A member looks at votes that differ, or are too few, only when its timer runs out (`finalizeViewRounds`, then once in each time to live of a message), as one that is missing may decide.
- Votes grow with the number of observers, by a digest for each message that they name, and by the list.
