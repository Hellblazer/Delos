--------------------------- MODULE WitnessChange ---------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* Two rotations in the same place of a log, each naming its own witnesses. By whose count is
\* a rotation witnessed? The thief's rotation can name witnesses that all belong to the thief.
EXTENDS Naturals, FiniteSets
CONSTANTS Old, New,      \* the witnesses so far, and for each rotation the ones it names
          Lying, Need,
          CountOld, CountNew
VARIABLES saw, receipts
vars == <<saw, receipts>>
All == Old \cup New[1] \cup New[2]
Honest == All \ Lying
Init == saw = [w \in Honest |-> 0] /\ receipts = {}
Asked(w, e) == w \in New[e] \/ (CountOld /\ w \in Old)
Give(w, e) == /\ Asked(w, e) /\ <<w, e>> \notin receipts /\ saw[w] = 0
              /\ saw' = [saw EXCEPT ![w] = e] /\ receipts' = receipts \cup {<<w, e>>}
Lie(z, e) == <<z, e>> \notin receipts /\ receipts' = receipts \cup {<<z, e>>} /\ UNCHANGED saw
Next == \E e \in {1, 2} : (\E w \in Honest : Give(w, e)) \/ \E z \in Lying : Lie(z, e)
Spec == Init /\ [][Next]_vars
Of(W, e) == Cardinality({w \in W : <<w, e>> \in receipts}) >= Need
Witnessed(e) == (CountOld => Of(Old, e)) /\ (CountNew => Of(New[e], e))
OnlyOne == ~(Witnessed(1) /\ Witnessed(2))
NeverFirst == ~Witnessed(1)
NeverSecond == ~Witnessed(2)
Olds == {1, 2, 3, 4}
Thieves == <<{1, 2, 3, 4}, {5, 6, 7, 8}>>
Partly == <<{1, 2, 3, 5}, {1, 2, 6, 7}>>
=============================================================================
