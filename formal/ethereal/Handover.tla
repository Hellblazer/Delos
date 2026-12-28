------------------------------ MODULE Handover ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* A member that is Held epochs behind has halted: the others have dropped the units it lacks. It asks them for what was
\* ordered in the next epoch, takes what Need members say alike, and goes on with the one after. The lying members may
\* answer with wrong data. Members keep what was ordered in the last Keep epochs they have. A halted member makes no units,
\* and a member stops making them one epoch before it would halt.
EXTENDS Naturals, FiniteSets, TLC
CONSTANTS Correct, L, T, Held, Keep, Need, Last
VARIABLES top,    \* epochs ordered so far
          done,   \* how many of them each correct member has, always the first ones
          up, wrong
vars == <<top, done, up, wrong>>
Q == Cardinality(Correct) + L - T
Halted == {i \in Correct : top - done[i] >= Held}
Makers == Correct \ Halted
Init == top = 0 /\ done = [i \in Correct |-> 0] /\ up = Correct /\ wrong = {}
Epoch == /\ top < Last
         /\ Cardinality({i \in up : top - done[i] < Held - 1}) + L >= Q
         /\ top' = top + 1 /\ UNCHANGED <<done, up, wrong>>
\* From the units, which the others still hold
CatchUp(i) == /\ i \in up /\ top - done[i] \in 1..(Held - 1)
              /\ done' = [done EXCEPT ![i] = @ + 1] /\ UNCHANGED <<top, up, wrong>>
Has(j, d, e) == d >= e /\ d < e + Keep
Regain(i) == /\ i \in up \cap Halted
             /\ LET e == done[i] + 1
                    right == Cardinality({j \in up : j \notin wrong /\ Has(j, done[j], e)})
                    bad == Cardinality({j \in up : j \in wrong /\ Has(j, done[j], e)})
                IN \/ right + L >= Need /\ wrong' = wrong
                   \/ bad + L >= Need /\ wrong' = wrong \cup {i}
             /\ done' = [done EXCEPT ![i] = @ + 1] /\ UNCHANGED <<top, up>>
Leave(i) == i \in up /\ up' = up \ {i} /\ UNCHANGED <<top, done, wrong>>
Return(i) == i \notin up /\ up' = up \cup {i} /\ UNCHANGED <<top, done, wrong>>
Next == Epoch \/ \E i \in Correct : CatchUp(i) \/ Regain(i) \/ Leave(i) \/ Return(i)
Spec == Init /\ [][Next]_vars
\* All correct members are back, those not halted have caught up, the liars are silent: units suffice for an epoch, or some
\* halted member can take one more
GoesOn == \/ Cardinality(Makers) >= Q
          \/ \E i \in Halted : LET e == done[i] + 1 IN
               Cardinality({j \in Makers : Has(j, top, e)} \cup {j \in Halted : Has(j, done[j], e)}) >= Need
NoneWrong == wrong = {}
EnoughLeft == Cardinality(Makers) > T
\* Every halted member can take its next epoch, once all are back
AllGoOn == \A i \in Halted : LET e == done[i] + 1 IN
               Cardinality({j \in Makers : Has(j, top, e)} \cup {j \in Halted : Has(j, done[j], e)}) >= Need
Alike == Permutations(Correct)
=============================================================================
