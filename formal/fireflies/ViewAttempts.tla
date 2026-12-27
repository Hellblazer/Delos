---------------------------- MODULE ViewAttempts ----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* The attempts at the view that follows one: Q equal votes are confirmed, Q confirmations install, and a vote of the next
\* attempt follows a confirmation if there is one. If there is none, an honest member votes for the ballot with the most votes that it has seen, if the votes it has not seen could still make it Q, else
\* one of its own. Ballot 3 is wanted by no honest member. Each liar may send Copies votes for one ballot in one attempt
\* (Copies = 1: a member counts observers and not messages). A member sees any part of the votes, Q observers at least.
EXTENDS Naturals, FiniteSets, TLC
CONSTANTS Honest, L,   \* the honest observers, and how many liars there are
          Q, Last, Copies
VARIABLES votes, confirmed    \* 0: not yet. A confirmation of 4: none
vars == <<votes, confirmed>>
Ballots == {1, 2, 3}
Wanted == {1, 2}
None == 4
N == Cardinality(Honest) + L
Max(a, b) == IF a > b THEN a ELSE b
Rounds == 0..Last
Init == /\ votes \in [Honest -> {[r \in Rounds |-> IF r = 0 THEN b ELSE 0] : b \in Wanted \cup {0}}]
        /\ confirmed = [i \in Honest |-> [r \in Rounds |-> 0]]
V(b, r) == Cardinality({j \in Honest : votes[j][r] = b})
C(b, r) == Cardinality({j \in Honest : confirmed[j][r] = b})
Voted(r) == Cardinality({j \in Honest : votes[j][r] # 0})
Said(r) == Cardinality({j \in Honest : confirmed[j][r] # 0})
RECURSIVE LiarVotes(_)
\* A liar's confirmation of b names a quorum of votes for b
LiarConfirms(r) == LET lv == LiarVotes(r) IN {b \in Ballots : V(b, r) + (IF b \in lv THEN L ELSE 0) >= Q}
\* A vote of r + 1 names a quorum of confirmations of r. free: one that can be all none
Allows(r, free) == LET lc == LiarConfirms(r) IN
  (IF free /\ C(None, r) + L >= Q THEN Ballots ELSE {})
  \cup (IF Said(r) + L >= Q THEN {b \in Ballots : C(b, r) > 0 \/ (L > 0 /\ b \in lc)} ELSE {})
LiarVotes(r) == IF r = 0 THEN Ballots ELSE Allows(r - 1, TRUE)
\* One that knows of no change has no vote, and confirms those of the others
Without(i, r) == IF r = 0 THEN TRUE ELSE confirmed[i][r - 1] = None
Confirm(i, r) ==
  /\ votes[i][r] # 0 \/ Without(i, r)
  /\ confirmed[i][r] = 0
  /\ LET lv == LiarVotes(r) IN
     \/ \E b \in Ballots : /\ V(b, r) + (IF b \in lv THEN L ELSE 0) >= Q
                          /\ confirmed' = [confirmed EXCEPT ![i][r] = b]
     \/ /\ Voted(r) + (IF lv # {} THEN L ELSE 0) >= Q
        /\ \E b, o \in Ballots : /\ b # o
                                /\ (V(b, r) > 0 \/ (L > 0 /\ b \in lv))
                                /\ (V(o, r) > 0 \/ (L > 0 /\ o \in lv))
        /\ confirmed' = [confirmed EXCEPT ![i][r] = None]
  /\ UNCHANGED votes
\* What an honest member may pick after an attempt in which it knows of no confirmed ballot
Picks(i, r) ==
  UNION {LET seen == h[1] + h[2] + h[3] + l
             count(b) == h[b] + Copies * l
             most == Max(count(1), Max(count(2), count(3)))
             lead == {b \in Ballots : count(b) = most /\ count(b) + (N - seen) >= Q}
         IN IF seen < Q THEN {} ELSE lead \cup {b \in Ballots : count(b) >= Q} \cup
              (IF \A b \in lead : FALSE THEN (IF votes[i][0] = 0 THEN Wanted ELSE {votes[i][0]}) ELSE {}) :
         h \in {f \in [Ballots -> 0..Cardinality(Honest)] : \A b \in Ballots : f[b] <= V(b, r)}, l \in 0..L}
Again(i, r) ==
  /\ r < Last /\ votes[i][r + 1] = 0 /\ confirmed[i][r] # 0
  /\ \E b \in Allows(r, FALSE) \cup (IF confirmed[i][r] = None THEN Allows(r, TRUE) \cap Picks(i, r) ELSE {}) :
       votes' = [votes EXCEPT ![i][r + 1] = b]
  /\ UNCHANGED confirmed
\* It hears of a change only now, and may have confirmed the votes of others already
Late(i) == /\ votes[i][0] = 0
           /\ \A r \in Rounds : r > 0 => votes[i][r] = 0 /\ confirmed[i][r] = 0
           /\ \E b \in Wanted : votes' = [votes EXCEPT ![i][0] = b]
           /\ UNCHANGED confirmed
\* Expected to be violated: an observer that votes after it has confirmed the votes of others in the same attempt
NeverAfter == [][~\E i \in Honest, r \in Rounds : confirmed[i][r] # 0 /\ votes[i][r] = 0 /\ votes'[i][r] # 0]_vars
Next == (\E i \in Honest : Late(i)) \/ \E i \in Honest, r \in Rounds : Confirm(i, r) \/ Again(i, r)
Spec == Init /\ [][Next]_vars
Installs(b) == \E r \in Rounds : C(b, r) + (IF b \in LiarConfirms(r) THEN L ELSE 0) >= Q
OneView == Cardinality({b \in Ballots : Installs(b)}) <= 1
\* No liar has a view installed that no honest member wants
OnlyWanted == ~Installs(3)
NeverStuck == (\E i \in Honest : confirmed[i][Last] = 0) => ENABLED Next
\* Expected to be violated: a view that is first installed after attempt 0
NeverLate == ~\E b \in Ballots : Installs(b) /\ \A o \in Ballots : C(o, 0) + L < Q
Alike == Permutations(Honest)
=============================================================================
