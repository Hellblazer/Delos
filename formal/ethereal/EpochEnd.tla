------------------------------ MODULE EpochEnd ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* The end of an epoch. A member that has ordered the epoch puts its share of the end in a
\* unit, and a quorum of shares opens the next epoch. The last round is decided some levels
\* above the last level, and nobody knows how many. Do all correct members order the epoch
\* and get into the next one, with no help from the faulty members?
EXTENDS Naturals, FiniteSets
CONSTANTS Correct,
          Quorum,    \* units of a level below a unit, and shares of the end of an epoch
          Late,      \* the last round is decided at any level up to this one, above the last
          Extra,     \* levels that a member goes on after its share of the end of the epoch
          Slow,      \* a unit above one with a share of the end, or above the level that decides,
                     \* brings all that it takes to order the epoch. A member makes at most so
                     \* many more levels before it has done that
          FromLast,  \* TRUE: Extra is counted from the last level, not from the share
          Passes     \* units of an epoch are still handed on by those that have left it
VARIABLES decides,   \* the level that decides the last round
          top,       \* level of each member's last unit, above the last level
          ordered,   \* members that have ordered the whole epoch
          shared,    \* members with a unit that has their share of the end of the epoch
          at,        \* the level of that unit
          helped,    \* members that have the share of a faulty one
          next       \* members in the next epoch
vars == <<decides, top, ordered, shared, at, helped, next>>
Max == Late + Slow + Extra + 3
Init == /\ decides \in 1..Late /\ top = [m \in Correct |-> 0] /\ at = [m \in Correct |-> 0]
        /\ ordered = {} /\ shared = {} /\ helped = {} /\ next = {}
\* The correct members that a unit of m on its next level can have below it
Below(m) == {n \in Correct : top[n] >= top[m]}
MayWait(m) == /\ \A n \in shared : top[m] < at[n] + Slow
              /\ top[m] <= decides + Slow
Make(m) == /\ m \notin next /\ top[m] < Max /\ Cardinality(Below(m)) >= Quorum
           /\ m \in ordered \/ MayWait(m)
           /\ ~(m \in shared /\ top[m] >= Extra + (IF FromLast THEN 0 ELSE at[m]))
           /\ top' = [top EXCEPT ![m] = @ + 1]
           /\ at' = IF m \in ordered \ shared THEN [at EXCEPT ![m] = top[m] + 1] ELSE at
           /\ shared' = IF m \in ordered THEN shared \cup {m} ELSE shared
           /\ UNCHANGED <<decides, ordered, helped, next>>
\* From its own units, or from the same units as another that has ordered the epoch
Order(m) == /\ m \notin ordered
            /\ top[m] > decides \/ (ordered # {} /\ (Passes \/ ordered \ next # {}))
            /\ ordered' = ordered \cup {m} /\ UNCHANGED <<decides, top, shared, at, helped, next>>
\* By a unit of a faulty member that only one has so far
Early(m) == /\ ordered = {} /\ top[m] > 0 /\ ordered' = {m}
            /\ UNCHANGED <<decides, top, shared, at, helped, next>>
Help(m) == /\ m \notin helped /\ ordered # {} /\ helped' = helped \cup {m}
           /\ UNCHANGED <<decides, top, ordered, shared, at, next>>
Leave(m) == /\ m \notin next
            /\ Cardinality(shared) + (IF m \in helped THEN 1 ELSE 0) >= Quorum \/ next # {}
            /\ next' = next \cup {m} /\ UNCHANGED <<decides, top, ordered, shared, at, helped>>
Next == \E m \in Correct : Make(m) \/ Order(m) \/ Early(m) \/ Help(m) \/ Leave(m)
Spec == Init /\ [][Next]_vars /\ \A m \in Correct : WF_vars(Make(m)) /\ WF_vars(Order(m)) /\ WF_vars(Leave(m))
AllGoOn == <>(next = Correct /\ ordered = Correct)
\* Expected to be violated: a member is in the next epoch before it has ordered this one
NeverAhead == next \subseteq ordered
=============================================================================
