------------------------------- MODULE Assembly -------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* Does a committee come to a next one? Its members propose the views they know,
\* choose one of them, and pass on the joins of the members of that view. All of
\* them read the same ordered input, so its effect is written once, see
\* NextCommittee. What is offered may be lost at the end of an epoch.
EXTENDS Naturals, FiniteSets, Sequences
CONSTANTS Correct, Faulty, F,   \* the present committee. One is faulty
          Seats,       \* of a next committee
          Comes,       \* for each view, the seats whose members send a join
          OfferAgain,  \* what was lost is offered again
          VoteAgain,   \* the vote is taken again in each epoch until it finds a view
          Relays,      \* members that must have passed on a join. F + 1
          Need         \* joins that the slate waits for. A quorum of the seats
VARIABLES knows,     \* the newest view each correct member knows. All know the first
          props,     \* the last list of views each member had ordered, or None
          lost,      \* what each correct member said that was lost: views and joins
          voted, selected,
          relayed,   \* the seats whose joins each member has passed on
          closed
vars == <<knows, props, lost, voted, selected, relayed, closed>>
Roster == Correct \cup Faulty
Views == {1, 2}
None == <<>>
Upto(k) == IF k = 1 THEN <<1>> ELSE <<1, 2>>
Lists == {<<1>>, <<2>>, <<1, 2>>, <<2, 1>>}
In(l) == {l[i] : i \in 1..Len(l)}
Quorum == Cardinality(Roster) - F

\* ViewAssembly.vote
Listed(v) == Cardinality({m \in Roster : v \in In(props[m])})
Major == {v \in Views : Listed(v) >= Quorum}
LastOf(l) == LET at == {i \in 1..Len(l) : l[i] \in Major}
             IN IF at = {} THEN 0 ELSE l[CHOOSE i \in at : \A k \in at : k <= i]
Votes(v) == Cardinality({m \in Roster : LastOf(props[m]) = v})
Choice == IF Major = {} THEN 0
          ELSE CHOOSE v \in Major : \A w \in Major : Votes(v) > Votes(w) \/ (Votes(v) = Votes(w) /\ v <= w)

Init == /\ knows \in [Correct -> Views] /\ props = [m \in Roster |-> None]
        /\ lost = [m \in Correct |-> {}] /\ voted = FALSE /\ selected = 0
        /\ relayed = [m \in Roster |-> {}] /\ closed = FALSE
Learn(m) == /\ knows[m] = 1 /\ knows' = [knows EXCEPT ![m] = 2]
            /\ UNCHANGED <<props, lost, voted, selected, relayed, closed>>
\* An offer is ordered, or lost. Without OfferAgain it is not made a second time
May(m, x) == OfferAgain \/ x \notin lost[m]
Lose(m, x) == /\ ~OfferAgain /\ x \notin lost[m] /\ lost' = [lost EXCEPT ![m] = @ \cup {x}]
              /\ UNCHANGED <<knows, props, voted, selected, relayed, closed>>
Propose(m) == /\ selected = 0 /\ props[m] # Upto(knows[m]) /\ May(m, <<"views", knows[m]>>)
              /\ props' = [props EXCEPT ![m] = Upto(knows[m])]
              /\ UNCHANGED <<knows, lost, voted, selected, relayed, closed>>
LoseViews(m) == selected = 0 /\ props[m] # Upto(knows[m]) /\ Lose(m, <<"views", knows[m]>>)
Claim(z) == /\ selected = 0 /\ \E l \in Lists : props' = [props EXCEPT ![z] = l]
            /\ UNCHANGED <<knows, lost, voted, selected, relayed, closed>>
Vote == /\ VoteAgain \/ ~voted
        /\ selected = 0 /\ Cardinality({m \in Roster : props[m] # None}) >= Quorum
        /\ selected' = Choice /\ voted' = TRUE
        /\ UNCHANGED <<knows, props, lost, relayed, closed>>
\* ViewAssembly.relayed
Relay(m, s) == /\ selected # 0 /\ ~closed /\ s \in Comes[selected] \ relayed[m] /\ May(m, <<"join", s>>)
               /\ relayed' = [relayed EXCEPT ![m] = @ \cup {s}]
               /\ UNCHANGED <<knows, props, lost, voted, selected, closed>>
LoseJoin(m, s) == selected # 0 /\ ~closed /\ s \in Comes[selected] \ relayed[m] /\ Lose(m, <<"join", s>>)
Taken == {s \in Seats : Cardinality({m \in Correct : s \in relayed[m]}) >= Relays}
\* complete, some epochs after there are enough
Close == /\ ~closed /\ Cardinality(Taken) >= Need /\ closed' = TRUE
         /\ UNCHANGED <<knows, props, lost, voted, selected, relayed>>
Next == \/ \E m \in Correct : Learn(m) \/ Propose(m) \/ LoseViews(m) \/ \E s \in Seats : Relay(m, s) \/ LoseJoin(m, s)
        \/ \E z \in Faulty : Claim(z)
        \/ Vote \/ Close
Steps == Init /\ [][Next]_vars
Learns == \A m \in Correct : WF_vars(Learn(m))
Proposes == \A m \in Correct : WF_vars(Propose(m))
Relaying == \A m \in Correct, s \in Seats : WF_vars(Relay(m, s))
Rest == WF_vars(Vote) /\ WF_vars(Close)
Spec == Steps /\ Learns /\ Proposes /\ Relaying /\ Rest
WithoutPropose == Steps /\ Learns /\ Relaying /\ Rest
WithoutRelay == Steps /\ Learns /\ Proposes /\ Rest
WithoutRest == Steps /\ Learns /\ Proposes /\ Relaying

\* Values for Comes: enough members of both views join, or too few
Both == <<{1, 2, 3}, {1, 2, 3}>>
Few == <<{1, 2}, {1, 2}>>
Closes == <>closed
Chosen == <>(selected # 0)
NewestIfKnown == [][(\A m \in Correct : props[m] = <<1, 2>>) /\ selected = 0 /\ selected' # 0 => selected' = 2]_vars
EnoughKeys == closed => Cardinality(Taken) >= Need
=============================================================================
