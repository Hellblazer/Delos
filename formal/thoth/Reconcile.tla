------------------------------ MODULE Reconcile ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* Thoth. A member asks the others in turn about a stretch
\* of what it holds, with a filter of it, and gets what it lacks of that stretch. Do
\* all members end up with the same logs?
\*
\* The events of all identifiers are in one order. Event s of identifier i is at
\* (i - 1) * (Length + 1) + s. A log is a beginning of that of its identifier.
EXTENDS Naturals, FiniteSets
CONSTANTS Members, Askers,  \* only these ask
          Ids, Length,      \* identifiers 1..Ids with up to Length events each
          Page, Reply,      \* events that a request asks about, and that an answer carries
          Mishaps,          \* so many wrong claims of the filter and lost answers
          SameSeed,         \* a wrong claim of the filter is never put right: this event, or 0
          Forked,           \* identifiers of which no member takes the events of another
          PerPeer,          \* a position for each of the others. FALSE: one for all
          UseReached        \* go on where the answer stopped. FALSE: at the end of the stretch
VARIABLES has,   \* of each member and identifier, how many events
          at,    \* where the next request of a member to another starts
          turn,  \* the ones it has still to ask in this round
          bad
vars == <<has, at, turn, bad>>
K == Length + 1
Id(p) == ((p - 1) \div K) + 1
Num(p) == ((p - 1) % K) + 1
End == Ids * K + 1
Events(m) == {p \in 1..Ids * K : Num(p) <= has[m][Id(p)]}
Before(p, S) == Cardinality({x \in S : x < p})
Init == /\ has \in [Members -> [1..Ids -> {0, Length}]]
        /\ \A m \in Members, i \in Forked : has[m][i] = Length
        /\ at = [m \in Askers |-> [q \in Members |-> 0]] /\ turn = [m \in Askers |-> Members \ {m}] /\ bad = 0
\* By a write, or from a faulty member
Arrive(m, i) == /\ has[m][i] < Length /\ has' = [has EXCEPT ![m][i] = @ + 1] /\ UNCHANGED <<at, turn, bad>>
Asked(m, q) == turn' = [turn EXCEPT ![m] = IF @ = {q} THEN Members \ {m} ELSE @ \ {q}]
Goes(m, q, p) == at' = [at EXCEPT ![m] = IF PerPeer THEN [@ EXCEPT ![q] = p] ELSE [x \in Members |-> p]]
\* The end of the stretch: its last event if there are more, else the end of the order
Through(m, a) == LET mine == {p \in Events(m) : p > a}
                 IN IF Cardinality(mine) <= Page THEN End ELSE CHOOSE p \in mine : Before(p, mine) = Page - 1
Wrap(p) == IF p = End THEN 0 ELSE p
Ask(m, q, wrong) ==
  LET a == at[m][q]
      t == Through(m, a)
      there == {p \in Events(q) : p > a /\ p <= t}
      claimed == {p \in Events(m) : Id(p) \notin Forked} \cup wrong \cup ({SameSeed} \ {0})
      \* a log is not held past an event that is not held
      lacks == {p \in there : \E x \in there : x <= p /\ Id(x) = Id(p) /\ x \notin claimed}
      sent == {p \in lacks : Before(p, lacks) < Reply}
      cut == {p \in lacks : p \notin sent}
      stop == CHOOSE p \in {a} \cup there : /\ \A c \in cut : p < c
                                          /\ \A x \in there : (\A c \in cut : x < c) => x <= p
      got == [i \in 1..Ids |-> IF i \in Forked THEN has[m][i]
                ELSE CHOOSE n \in has[m][i]..Length :
                       /\ \A s \in has[m][i] + 1..n : (i - 1) * K + s \in sent
                       /\ n < Length => (i - 1) * K + n + 1 \notin sent]
  IN /\ wrong \subseteq there \ Events(m)
     /\ has' = [has EXCEPT ![m] = got]
     /\ Goes(m, q, IF UseReached /\ cut # {} THEN stop ELSE Wrap(t))
Turn(m, q, wrong) == q \in turn[m] /\ Ask(m, q, wrong) /\ Asked(m, q)
Well(m, q) == Turn(m, q, {}) /\ UNCHANGED bad
Wrong(m, q) == bad < Mishaps /\ bad' = bad + 1 /\ \E p \in 1..Ids * K : Turn(m, q, {p})
Lost(m, q) == /\ bad < Mishaps /\ bad' = bad + 1 /\ q \in turn[m] /\ Asked(m, q)
              /\ Goes(m, q, Wrap(Through(m, at[m][q]))) /\ UNCHANGED has
\* The others are asked in one order, here that of the smallest left
First(m) == CHOOSE q \in turn[m] : TRUE
Round(m) == LET q == First(m) IN Well(m, q) \/ Wrong(m, q) \/ Lost(m, q)
Next == \E m \in Members : \/ \E i \in 1..Ids : Arrive(m, i)
                           \/ m \in Askers /\ Round(m)
Spec == Init /\ [][Next]_vars /\ \A m \in Askers : WF_vars(Round(m))

\* An asker ends up with all that any member has
GetsAll == \A m \in Askers, q \in Members, i \in 1..Ids : <>[](i \in Forked \/ has[m][i] >= has[q][i])
Forward == [][\A m \in Members, i \in 1..Ids : has'[m][i] >= has[m][i]]_vars
\* Expected to be violated
NeverCut == [][\A m \in Askers, q \in Members : at'[m][q] \in {0} \cup Events(m)]_vars
=============================================================================
