----------------------------- MODULE Witnesses -----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* The controller of an identifier signs an event, and its witnesses give receipts for it. An
\* event is taken as witnessed once Need of them have. Can two different events in the same
\* place of the log both be witnessed? The controller may be a thief, and sign both.
EXTENDS Naturals, FiniteSets
CONSTANTS Honest, Lying, Need,
          FirstOnly,   \* an honest witness gives one receipt for a place, for what it saw first
          Keeps,       \* it still knows that after a crash
          Events       \* those the controller signs, of 1 and 2
VARIABLES saw,         \* the event each honest witness remembers, or 0
          receipts,    \* pairs of a witness and an event
          crashed
vars == <<saw, receipts, crashed>>
Init == saw = [w \in Honest |-> 0] /\ receipts = {} /\ crashed = FALSE
Give(w, e) == /\ <<w, e>> \notin receipts /\ (FirstOnly => saw[w] \in {0, e})
              /\ saw' = [saw EXCEPT ![w] = IF @ = 0 THEN e ELSE @]
              /\ receipts' = receipts \cup {<<w, e>>} /\ UNCHANGED crashed
Lie(z, e) == <<z, e>> \notin receipts /\ receipts' = receipts \cup {<<z, e>>} /\ UNCHANGED <<saw, crashed>>
Crash(w) == /\ ~crashed /\ crashed' = TRUE
            /\ saw' = IF Keeps THEN saw ELSE [saw EXCEPT ![w] = 0]
            /\ UNCHANGED receipts
Next == \/ \E e \in Events : (\E w \in Honest : Give(w, e)) \/ \E z \in Lying : Lie(z, e)
        \/ \E w \in Honest : Crash(w)
\* Those that lie need not answer
Spec == Init /\ [][Next]_vars /\ \A w \in Honest, e \in Events : WF_vars(Give(w, e))
Witnessed(e) == Cardinality({w \in Honest \cup Lying : <<w, e>> \in receipts}) >= Need
OnlyOne == ~(Witnessed(1) /\ Witnessed(2))
\* If the controller signs one event, it is witnessed
Comes == <>\E e \in Events : Witnessed(e)
\* Expected to be violated
NeverWitnessed == \A e \in Events : ~Witnessed(e)
=============================================================================
