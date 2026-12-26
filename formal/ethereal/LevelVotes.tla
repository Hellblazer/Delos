---------------------------- MODULE LevelVotes ----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* The vote on all candidates of a level together. Each member makes one unit on the next
\* level, which is above at least a quorum of the candidates. Kept is only how many units
\* miss each candidate, and for one quorum of those units how many of these do.
\* If every candidate loses, the level has no timing unit and nothing is ordered again.
EXTENDS Naturals, FiniteSets
CONSTANTS N, Q
VARIABLES made,    \* units on the first level above the candidates
          missed,  \* for each candidate, how many of them are not above it
          seen     \* for each candidate, the same for the first Q of them only
vars == <<made, missed, seen>>
Candidates == 1..N
Init == made = 0 /\ missed = [c \in Candidates |-> 0] /\ seen = missed
Add(f, s) == [c \in Candidates |-> f[c] + (IF c \in s THEN 1 ELSE 0)]
\* the names of the candidates do not matter
Sorted(f) == \A c \in 1..(N - 1) : f[c] >= f[c + 1]
Next == /\ made < N
        /\ \E s \in {s \in SUBSET Candidates : Cardinality(s) = N - Q} :
              /\ missed' = Add(missed, s)
              /\ seen' = IF made < Q THEN missed' ELSE seen
              /\ Sorted(missed')
        /\ made' = made + 1
Spec == Init /\ [][Next]_vars
\* No unit on the second level can have a quorum of parents that miss this one. So each is for it or open, and with
\* "popular" as the vote of the open ones on the third level all are for it
SomeCannotLose == \E c \in Candidates : missed[c] < Q
\* A unit on the second level that has these Q as its parents is for some candidate. If it is for none, and the others
\* neither, all candidates lose with "unpopular" as the vote of the open ones. Not so with 7 members
SomeWins == made >= Q => \E c \in Candidates : seen[c] = 0
=============================================================================
