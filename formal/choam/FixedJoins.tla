------------------------------ MODULE FixedJoins ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* GenesisExchange.take. One faulty founder has two joins and countersigns both.
\* Once one of them is fixed for a correct founder, does it get fixed for all?
\* Joins of correct founders are left out, as there is one of each.
EXTENDS Naturals, FiniteSets
CONSTANTS Correct, Faulty, Q,
          QuorumCounts,  \* a join that comes with a quorum of countersignatures always counts
          FirstCounts    \* short of that a founder counts for the first join it is seen on
VARIABLES have  \* of each correct founder: the countersigners it holds of each join
Joins == {1, 2}
All == Correct \cup Faulty
Init == have = [i \in Correct |-> [v \in Joins |-> {}]]
FixedAt(i, v) == Cardinality(have[i][v]) >= Q
Signed(i) == {v \in Joins : i \in have[i][v]}
\* What correct founders have signed can be passed on by anyone, faulty ones say what they like
Exists(v) == Faulty \cup {i \in Correct : v \in Signed(i)}
Take(i, v, c) ==
  /\ \A w \in Joins : ~FixedAt(i, w)
  /\ LET all == have[i][v] \cup c
         other == UNION {have[i][w] : w \in Joins \ {v}}
         by == IF (QuorumCounts /\ Cardinality(all) >= Q) \/ ~FirstCounts THEN all ELSE all \ other
         signs == by # {} /\ Signed(i) = {}
     IN have' = [have EXCEPT ![i][v] = IF by = {} THEN @ ELSE by \cup (IF signs THEN {i} ELSE {})]
Answer(i, j) == \E v \in Joins : have[j][v] # {} /\ Take(i, v, have[j][v])
Lie(i) == \E v \in Joins : \E c \in SUBSET Exists(v) : c # {} /\ Take(i, v, c)
Next == \E i \in Correct : Lie(i) \/ \E j \in Correct \ {i} : Answer(i, j)
Spec == Init /\ [][Next]_have /\ \A i, j \in Correct, v \in Joins :
          WF_have(i # j /\ have[j][v] # {} /\ Take(i, v, have[j][v]))
OneFixed == \A i, j \in Correct : ~(FixedAt(i, 1) /\ FixedAt(j, 2))
OneEach == \A i \in Correct : Cardinality(Signed(i)) <= 1
FixedForAll == \A v \in Joins : (\E i \in Correct : FixedAt(i, v)) ~> (\A i \in Correct : FixedAt(i, v))
\* As soon as enough countersignatures are held by correct founders at all
Held(v) == UNION {have[i][v] : i \in Correct}
EnoughHeld == \A v \in Joins : Cardinality(Held(v)) >= Q ~> (\A i \in Correct : FixedAt(i, v))
=============================================================================
