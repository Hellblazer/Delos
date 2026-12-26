---------------------------- MODULE LateFounder ----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* GenesisExchange.onset of the named founders. A founder that comes late goes on from
\* the genesis if a quorum, itself included, has it and no checkpoint after the first by
\* what they last answered, and joins if more than F have a later one. The faulty answer
\* as they like. Is there always a member that still has the block after the genesis?
EXTENDS Naturals, FiniteSets
CONSTANTS Running, Late, Faulty, F, Q, Top, Every,
          Fresh,   \* no block is made between an answer and what is made of it
          Quorum   \* TRUE: the group makes a block only with Q founders at its head, late ones left out
VARIABLES head,    \* the last block of each running founder. 0 is the genesis
          answers, \* the last checkpoint that each founder told a late one, or None
          at       \* "ask", "genesis" or "join"
vars == <<head, answers, at>>
None == Top + 1
Founders == Running \cup Late \cup Faulty
\* Block 1 is the first checkpoint, and then every so many blocks. The blocks below the one
\* before the latest are dropped
Latest(h) == IF h = 0 THEN 0 ELSE h - ((h - 1) % Every)
Lowest(h) == IF Latest(h) > 1 THEN Latest(h) - Every ELSE 0
Init == /\ head = [m \in Running |-> 0] /\ at = [l \in Late |-> "ask"]
        /\ answers = [l \in Late |-> [m \in Founders |-> None]]
Grow(m) == /\ head[m] < Top
           /\ Quorum => Cardinality(Faulty) + Cardinality({x \in Running : head[x] >= head[m]}) >= Q
           /\ head' = [head EXCEPT ![m] = @ + 1]
           /\ answers' = IF Fresh THEN [l \in Late |-> [answers[l] EXCEPT ![m] = None]] ELSE answers
           /\ UNCHANGED at
Says(m) == IF m \in Running THEN {Latest(head[m])} ELSE IF m \in Late THEN {0} ELSE {0, Top}
\* It may also get no answer
Ask(l, m) == /\ m # l /\ at[l] = "ask"
             /\ \E c \in Says(m) \cup {None} : answers' = [answers EXCEPT ![l][m] = c]
             /\ UNCHANGED <<head, at>>
Said(l) == {m \in Founders : answers[l][m] # None}
Past(l) == Cardinality({m \in Said(l) : answers[l][m] > 1})
Start(l) == /\ at[l] = "ask"
            /\ \/ Past(l) > F /\ at' = [at EXCEPT ![l] = "join"]
               \/ Past(l) <= F /\ Cardinality(Said(l)) - Past(l) + 1 >= Q /\ at' = [at EXCEPT ![l] = "genesis"]
            /\ UNCHANGED <<head, answers>>
Next == \/ \E m \in Running : Grow(m)
        \/ \E l \in Late : Start(l) \/ \E m \in Founders : Ask(l, m)
Spec == Init /\ [][Next]_vars
\* The group is past the genesis, and no correct founder has block 1
Gone == /\ \E m \in Running : head[m] >= 1
        /\ \A m \in Running : head[m] >= 1 => Lowest(head[m]) > 1
Starts(l) == at[l] = "ask" /\ at'[l] = "genesis"
\* One that starts from the genesis is not left behind alone: another correct one has not dropped a block yet
NotAlone == [][\A l \in Late : Starts(l) => \E m \in Running : Latest(head[m]) <= 1]_vars
\* Expected to be violated if a running founder can lag behind the others
CanGoOn == [][\A l \in Late : Starts(l) => ~Gone]_vars
\* Expected to be violated: a late one does get a seat after the first checkpoint
NeverSeated == [][\A l \in Late : Starts(l) => \E m \in Running : head[m] = 0]_vars
=============================================================================
