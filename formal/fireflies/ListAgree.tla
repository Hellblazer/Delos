------------------------------ MODULE ListAgree ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* The rule of ListRun for a p that has given each voter another run, as a liar can. All voters list p, as in the
\* attempt after the one in which they came to the same changes. Who has seen the same votes has to choose the same.
\* OwnOnly: the rule without its second case.
EXTENDS Naturals, FiniteSets
CONSTANTS Voters, Q, T, Runs, OwnOnly
VARIABLES own, of
Init == own \in [Voters -> Runs] /\ of \in {s \in SUBSET Voters : Cardinality(s) >= Q}
Next == UNCHANGED <<own, of>>
Spec == Init /\ [][Next]_<<own, of>>
Count(r) == Cardinality({j \in of : own[j] = r})
Best(from) == CHOOSE r \in from : \A o \in from : Count(r) > Count(o) \/ (Count(r) = Count(o) /\ r >= o)
Rule(i) == LET backed == {r \in Runs : Count(r) > T}
           IN IF backed # {} THEN Best(backed) ELSE IF OwnOnly THEN own[i] ELSE Best({own[j] : j \in of})
Same == \A i, j \in of : Rule(i) = Rule(j)
=============================================================================
