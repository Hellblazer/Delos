---------------------------- MODULE LeastTime ----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
(* A member with something to order makes no unit before its last one is P old, unless enough others are a level ahead
   (Creator.mayRest, Config.fastestPaceMs). How fast can the levels follow each other? *)
EXTENDS Naturals, FiniteSets, TLC
CONSTANTS Correct, Liars, Quorum, P, Top, Late,
          Ahead    \* that many others ahead, and it follows at once
All == Correct \cup Liars
VARIABLES lvl, age, now
vars == <<lvl, age, now>>
Init == lvl = [c \in All |-> 0] /\ age = [i \in Correct |-> 0] /\ now = 0
Parents(c) == lvl[c] < Top /\ Cardinality({x \in All : lvl[x] >= lvl[c]}) >= Quorum
Unit(i) == /\ Parents(i) /\ (age[i] = P \/ Cardinality({c \in All : lvl[c] > lvl[i]}) >= Ahead)
           /\ lvl' = [lvl EXCEPT ![i] = @ + 1] /\ age' = [age EXCEPT ![i] = 0] /\ UNCHANGED now
Lies(c) == Parents(c) /\ lvl' = [lvl EXCEPT ![c] = @ + 1] /\ UNCHANGED <<age, now>>
Time == /\ now < Late \/ \E i \in Correct : age[i] < P
        /\ now' = (IF now < Late THEN now + 1 ELSE now) /\ age' = [i \in Correct |-> IF age[i] < P THEN age[i] + 1 ELSE P] /\ UNCHANGED lvl
Next == Time \/ (\E i \in Correct : Unit(i)) \/ \E c \in Liars : Lies(c)
Spec == Init /\ [][Next]_vars /\ \A i \in Correct : WF_vars(Unit(i)) /\ WF_vars(Time)
NotFaster == \A i \in Correct : lvl[i] * P <= now
GoesOn == <>(\A i \in Correct : lvl[i] = Top)
=============================================================================
