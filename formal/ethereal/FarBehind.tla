------------------------------ MODULE FarBehind ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* Members go from epoch to epoch and hold two at most. One that has fallen three
\* behind is told so by the first units of more than f members (Ethereal.
\* countFarDealers). Only the first units of an epoch, the dealings, are here.
EXTENDS Naturals, FiniteSets, TLC
CONSTANTS Correct, Faulty, F, Last,
          Reach,   \* epochs ahead that count as out of reach. 3
          Needed   \* dealers it takes. f + 1
VARIABLES cur,     \* the newest epoch open
          dealt,   \* the epoch the member makes units of
          shares,  \* the members that said that they ordered an epoch
          told     \* the epoch the member was in when told that it is too far behind, or None
vars == <<cur, dealt, shares, told>>
Epoch == 0..Last
None == Last + 1
Quorum == Cardinality(Correct) + Cardinality(Faulty) - F
Holds(p, e) == e <= cur[p] /\ cur[p] <= e + 1
\* The dealings of an epoch that m can get: from a correct member that holds it,
\* and those of the faulty members, who may deal any epoch
Dealers(m, e) == Faulty \cup
    (IF \E q \in Correct \ {m} : Holds(q, e) THEN {p \in Correct : dealt[p] >= e} ELSE {})
Init == /\ cur = [m \in Correct |-> 0] /\ dealt = [m \in Correct |-> 0]
        /\ shares = [e \in Epoch |-> {}] /\ told = [m \in Correct |-> None]
\* To order an epoch takes the units of the others who hold it
Share(m) == /\ m \notin shares[dealt[m]] /\ Holds(m, dealt[m])
            /\ \E q \in Correct \ {m} : Holds(q, dealt[m])
            /\ shares' = [shares EXCEPT ![dealt[m]] = @ \cup {m}]
            /\ UNCHANGED <<cur, dealt, told>>
Deal(m) == /\ dealt[m] < Last
           /\ cur[m] > dealt[m] \/ Cardinality(shares[dealt[m]] \cup Faulty) >= Quorum
           /\ dealt' = [dealt EXCEPT ![m] = @ + 1]
           /\ cur' = [cur EXCEPT ![m] = IF @ > dealt[m] THEN @ ELSE @ + 1]
           /\ UNCHANGED <<shares, told>>
Pulled(m) == /\ cur[m] < Last /\ Cardinality(Dealers(m, cur[m] + 1)) > F
             /\ cur' = [cur EXCEPT ![m] = @ + 1]
             /\ UNCHANGED <<dealt, shares, told>>
Tell(m) == /\ told[m] = None
           /\ Cardinality(UNION {Dealers(m, e) : e \in {x \in Epoch : x >= cur[m] + Reach}}) >= Needed
           /\ \E e \in Epoch : e >= cur[m] + Reach
           /\ told' = [told EXCEPT ![m] = cur[m]]
           /\ UNCHANGED <<cur, dealt, shares>>
Next == \E m \in Correct : Share(m) \/ Deal(m) \/ Pulled(m) \/ Tell(m)
Spec == Init /\ [][Next]_vars /\ \A m \in Correct : WF_vars(Tell(m))
WithoutTell == Init /\ [][Next]_vars
Alike == Permutations(Correct)

\* The faulty members alone cannot bring it about
ByACorrectOne == \A m \in Correct : told[m] # None => \E p \in Correct : cur[p] >= told[m] + 3
\* One that stays that far behind all others is told
Left(m) == \A p \in Correct \ {m} : cur[p] >= cur[m] + 3
IsTold == \A m \in Correct : Left(m) ~> (told[m] # None \/ ~Left(m))
NeverTold == \A m \in Correct : told[m] = None
=============================================================================
