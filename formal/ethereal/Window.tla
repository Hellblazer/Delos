------------------------------- MODULE Window -------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* One member lags. The others have a chain of units from each creator, and offer
\* it what it lacks. It holds a few units of each creator that wait to be output.
\* A faulty creator may send its own units in any order. The member must get all.
EXTENDS Naturals, FiniteSets
CONSTANTS Me, Others, Bad,  \* Bad is one of the others
          Top,        \* the last height
          Size,       \* units of a creator that may wait
          ByHeight,   \* only the next heights are taken, not any units up to Size
          AskAgain,   \* a unit refused is taken when it is offered again
          LowestFirst \* a partner sends the lowest heights that are lacking
VARIABLES dag, waits, refused, round
vars == <<dag, waits, refused, round>>

All == Others \cup {Me}
Height == 0..Top
Least(s) == CHOOSE h \in s : \A k \in s : h <= k
\* Adder.firstMissing
Missing(c) == IF Height \subseteq dag[c] THEN Top + 1 ELSE Least(Height \ dag[c])
\* Adder.missing, at a partner that has every unit of the others
Lacks(c) == Height \ (dag[c] \cup waits[c])
Offered(c) == {h \in Lacks(c) : Size > IF LowestFirst
                 THEN Cardinality({k \in Lacks(c) : k < h})
                 ELSE Cardinality({k \in Lacks(c) : k > h})}
\* Adder.beyondWindow
Room(c, h) == IF ByHeight THEN h < Missing(c) + Size ELSE Cardinality(waits[c]) < Size

Init == /\ dag = [c \in All |-> {}] /\ waits = [c \in Others |-> {}]
        /\ refused = [c \in Others |-> {}] /\ round = 0
Take(c, h) == /\ h \in Lacks(c) /\ Room(c, h) /\ h \notin refused[c]
              /\ waits' = [waits EXCEPT ![c] = @ \cup {h}]
              /\ UNCHANGED <<dag, refused, round>>
Refuse(c, h) == /\ ~AskAgain /\ h \in Lacks(c) /\ ~Room(c, h)
                /\ refused' = [refused EXCEPT ![c] = @ \cup {h}]
                /\ UNCHANGED <<dag, waits, round>>
Offer(c, h) == h \in Offered(c) /\ (Take(c, h) \/ Refuse(c, h))
PushBad(h) == Take(Bad, h) \/ Refuse(Bad, h)
\* A unit has those of the others one height below as parents
Output(c, h) == /\ h \in waits[c] /\ h <= round + 1
                /\ (h = 0 \/ \A p \in Others : h - 1 \in dag[p])
                /\ dag' = [dag EXCEPT ![c] = @ \cup {h}]
                /\ waits' = [waits EXCEPT ![c] = @ \ {h}]
                /\ UNCHANGED <<refused, round>>
\* The member's own next unit, which moves its round
Make == LET h == Missing(Me)
        IN /\ h <= Top /\ (h = 0 \/ \A p \in Others : h - 1 \in dag[p])
           /\ dag' = [dag EXCEPT ![Me] = @ \cup {h}] /\ round' = h
           /\ UNCHANGED <<waits, refused>>
Next == \/ Make
        \/ \E h \in Height : PushBad(h)
        \/ \E c \in Others, h \in Height : Offer(c, h) \/ Output(c, h)
Steps == Init /\ [][Next]_vars
Offers == \A c \in Others, h \in Height : WF_vars(Offer(c, h))
Outputs == \A c \in Others, h \in Height : WF_vars(Output(c, h))
Spec == Steps /\ Offers /\ Outputs /\ WF_vars(Make)
WithoutOffer == Steps /\ Outputs /\ WF_vars(Make)
WithoutOutput == Steps /\ Offers /\ WF_vars(Make)
WithoutMake == Steps /\ Offers /\ Outputs

FewWait == \A c \in Others : Cardinality(waits[c]) <= Size
NextHasRoom == \A c \in Others : Missing(c) \in Lacks(c) => Room(c, Missing(c))
NeverBack == [][\A c \in Others : Missing(c)' >= Missing(c)]_vars
GetsAll == <>(\A c \in All : dag[c] = Height)
=============================================================================
