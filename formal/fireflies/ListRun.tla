------------------------------ MODULE ListRun ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* Which run the next vote lists for one observer p, after an attempt that has confirmed nothing. The rule looks at each
\* observer apart from the others. A voter names a run for p if p is an observer of the view that its vote makes, else
\* none (0): the honest ones may have voted for different views. A liar names what it likes, to each something else.
\* own[i]: the run of the last note of p that voter i has. A voter sees any Q votes at least.
\* The rule: a run that more than T voters name, the most named one, then the greatest. If there is none, but Q voters
\* list p: the most named one, then the greatest. Else the member's own. AsBefore: the most named one in any case.
EXTENDS Naturals, FiniteSets
CONSTANTS Honest, Liars, Q, T, Runs, AsBefore, Differ
VARIABLES own, votes, chosen
vars == <<own, votes, chosen>>
All == Honest \cup Liars
None == 0
Init ==
  /\ own \in (IF Differ THEN [Honest -> Runs] ELSE {[i \in Honest |-> 1]})
  /\ votes \in (IF Differ THEN {[i \in Honest |-> own[i]]} ELSE [Honest -> {None, 1}])
  /\ chosen = [i \in Honest |-> None]
Count(s, r) == Cardinality({j \in DOMAIN s : s[j] = r})
Best(s, from) == CHOOSE r \in from : \A o \in from : Count(s, r) > Count(s, o) \/ (Count(s, r) = Count(s, o) /\ r >= o)
Rule(i, s) ==
  LET named == {s[j] : j \in DOMAIN s} \ {None}
      backed == {r \in named : Count(s, r) > T}
      listing == Cardinality({j \in DOMAIN s : s[j] # None})
  IN IF AsBefore THEN (IF named = {} THEN own[i] ELSE Best(s, named))
     ELSE IF backed # {} THEN Best(s, backed)
     ELSE IF listing >= Q THEN Best(s, named)
     ELSE own[i]
Seen(of) == {j \in All : j \in of}
Choose(i) ==
  /\ chosen[i] = None
  /\ \E of \in SUBSET All : Cardinality(of) >= Q /\
       \E lie \in [Liars \cap of -> Runs \cup {None}] :
         chosen' = [chosen EXCEPT ![i] = Rule(i, [j \in of |-> IF j \in Honest THEN votes[j] ELSE lie[j]])]
  /\ UNCHANGED <<own, votes>>
Next == \E i \in Honest : Choose(i)
Spec == Init /\ [][Next]_vars
\* Differ = FALSE: the honest know the run of p, which is 1. No liar gets another one listed
RealRun == \A i \in Honest : chosen[i] \in {None, 1}
=============================================================================
