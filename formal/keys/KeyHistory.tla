------------------------------ MODULE KeyHistory -----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* The key events of one identifier, at replicas that get them in any order. The
\* controller makes one chain. A thief has one of its keys and signs interactions
\* with it. Can a replica be led to other keys than those of the controller?
\*
\* An event is written as its whole chain, since each has the digest of the one
\* before: "I" and "J" are interactions of the controller and the thief, "R" and
\* "S" rotations of the two. The inception is <<"R">>.
EXTENDS Naturals, Sequences, FiniteSets
CONSTANTS Replicas,
          Own, Stolen,   \* how many events the controller makes, and the thief
          Key,           \* the thief has this one of the keys. The first is 1, 0 is none
          NextToo,       \* and the one that comes after it
          WholeChain,    \* a rotation comes with the events before it, and is taken with them
          RotationsOnly  \* only a rotation supersedes interactions. FALSE: an interaction does so too
VARIABLES made,  \* all events that exist
          own,   \* the last event of the controller
          log    \* of each replica, the events it has in order
vars == <<made, own, log>>
Before(e) == SubSeq(e, 1, Len(e) - 1)
Kind(e) == e[Len(e)]
IsRotation(e) == Kind(e) \in {"R", "S"}
Keys(e) == Cardinality({i \in 1..Len(e) : e[i] \in {"R", "S"}})  \* the key in force after e
Inception == <<"R">>
Init == made = {Inception} /\ own = Inception /\ log = [i \in Replicas |-> <<Inception>>]
Make(k) == /\ Len(own) <= Own /\ own' = Append(own, k) /\ made' = made \cup {own'} /\ UNCHANGED log
\* An interaction is signed with the key in force. A rotation needs the one after it
Forge == /\ Cardinality({e \in made : Kind(e) \in {"J", "S"}}) < Stolen
         /\ \E e \in made : /\ Keys(e) = Key
                            /\ \E k \in IF NextToo THEN {"J", "S"} ELSE {"J"} : made' = made \cup {Append(e, k)}
         /\ UNCHANGED <<own, log>>
\* The coordinates of an event name its place and the event before it, not the event itself
SamePlace(d, e) == Len(d) = Len(e) /\ Before(d) = Before(e)
\* KeyEventProcessor.admit and process
Fits(l, e) ==
  LET n == Len(e) - 1
  IN /\ n \in 1..Len(l) /\ SamePlace(l[n], Before(e)) /\ Keys(l[n]) = Keys(Before(e))
     /\ \/ n = Len(l) /\ (IsRotation(e) \/ l[n] = Before(e))
        \/ n < Len(l) /\ IsRotation(e) /\ Keys(l[n]) = Keys(l[Len(l)])
        \/ n < Len(l) /\ ~RotationsOnly /\ l[n] = Before(e) /\ l[n + 1] # e
Take(i, e) == /\ e \in made /\ e \notin {log[i][k] : k \in 1..Len(log[i])} /\ Fits(log[i], e)
              /\ log' = [log EXCEPT ![i] = Append(SubSeq(@, 1, Len(e) - 1), e)] /\ UNCHANGED <<made, own>>
\* The interactions since the last rotation both have give way to those of the chain
TakeChain(i, e) ==
  /\ WholeChain /\ e \in made /\ IsRotation(e) /\ e \notin {log[i][k] : k \in 1..Len(log[i])}
  /\ LET l == log[i]
         last == CHOOSE n \in 1..Len(l) : IsRotation(l[n]) /\ \A k \in n + 1..Len(l) : ~IsRotation(l[k])
     IN /\ Keys(Before(e)) = Keys(l[Len(l)]) /\ last < Len(e) - 1 /\ SamePlace(l[last], SubSeq(e, 1, last))
        /\ l[last] = SubSeq(e, 1, last)
        \* one of the interactions conflicts with the log
        /\ \E n \in last + 1..Len(e) - 1 : n <= Len(l) /\ SamePlace(l[n], SubSeq(e, 1, n)) /\ l[n] # SubSeq(e, 1, n)
        /\ log' = [log EXCEPT ![i] = SubSeq(@, 1, last) \o [k \in 1..Len(e) - last |-> SubSeq(e, 1, last + k)]]
  /\ UNCHANGED <<made, own>>
Next == \/ \E i \in Replicas, e \in made : TakeChain(i, e)
        \/ Make("I") \/ Make("R") \/ Forge
        \/ \E i \in Replicas, e \in made : Take(i, e)
Spec == Init /\ [][Next]_vars /\ \A i \in Replicas : WF_vars(\E e \in made : Take(i, e)) /\ WF_vars(\E e \in made : TakeChain(i, e))

Has(i) == {log[i][k] : k \in 1..Len(log[i])}
Rotations(i) == {e \in Has(i) : IsRotation(e)}
\* All keys that a replica has are those of the controller
OnlyOwnKeys == \A i \in Replicas : \A e \in Rotations(i) : e \in {SubSeq(own, 1, n) : n \in 1..Len(own)}
\* and it never goes back to an earlier one
NeverBack == [][\A i \in Replicas : Rotations(i) \subseteq Rotations(i)']_vars
\* What was signed with a key that is no longer in force is never added
RetiredKeys == [][\A i \in Replicas : \A e \in Has(i)' \ Has(i) : Keys(Before(e)) = Keys(log[i][Len(log[i])])]_vars
\* All replicas get every rotation
GetsRotations == <>[](\A i \in Replicas : Keys(log[i][Len(log[i])]) = Keys(own))
\* Expected to be violated
NeverForged == \A i \in Replicas : \A e \in Has(i) : Kind(e) # "J"
NeverSuperseded == [][\A i \in Replicas : Len(log[i]') >= Len(log[i])]_vars
=============================================================================
