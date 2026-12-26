------------------------------ MODULE LogReads ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* Thoth. The current key state, read from the logs that the replicas have. A log is a
\* sequence of segments, one for each establishment event, with the interactions after it:
\* "I" of the controller, "J" of whoever else has the current key. Every set of logs and
\* answers is a state of its own, there are no steps.
EXTENDS Naturals, Sequences, FiniteSets
CONSTANTS Honest, Faulty,
          Tolerance, Majority,   \* of 3t + 1 replicas, t and 2t + 1
          Segments, Length,   \* of the controller's log at most, and interactions in each
          Fixes               \* TRUE: a rotation is taken only with the very events it follows.
                              \* FALSE: one can stand on a "J" in the place of the last "I"
VARIABLES own,      \* the controller's log, whose last event is being written
          stored,   \* a majority has acknowledged it
          has       \* the log of each replica that answers
vars == <<own, stored, has>>
All == Honest \cup Faulty
Is(n) == [i \in 1..n |-> "I"]
Js(n) == [i \in 1..n |-> "J"]
Owns == UNION {[1..n -> {Is(k) : k \in 0..Length}] : n \in 1..Segments}
\* A segment that a rotation has closed, and the last one
Closed(s) == {s} \cup (IF s = <<>> \/ Fixes THEN {} ELSE {[s EXCEPT ![Len(s)] = "J"]})
Open(s) == {SubSeq(s, 1, k) \o Js(j) : k \in 0..Len(s), j \in 0..1}
Logs(o) == {l \in UNION {[1..n -> UNION {Closed(o[i]) \cup Open(o[i]) : i \in 1..Len(o)}] : n \in 1..Len(o)} :
              /\ \A i \in 1..Len(l) - 1 : l[i] \in Closed(o[i])
              /\ l[Len(l)] \in Open(o[Len(l)])}
Begins(a, b) == Len(a) <= Len(b) /\ SubSeq(b, 1, Len(a)) = a
Tail_(l) == l[Len(l)]
Same(a, b, n) == \A i \in 1..n : a[i] = b[i]
\* KeyLogs.Log.precedes and has. All establishment events are of the one controller
Precedes(a, b) == IF Len(a) < Len(b) THEN TRUE
                  ELSE Len(a) = Len(b) /\ Same(a, b, Len(a) - 1) /\ Begins(Tail_(a), Tail_(b))
HasAll(a, b) == /\ Len(a) >= Len(b) /\ Same(a, b, Len(b) - 1)
                /\ IF Len(a) = Len(b) THEN Begins(Tail_(b), Tail_(a)) ELSE Tail_(b) = a[Len(b)]
Counts(b, from) == /\ Cardinality({r \in from : Precedes(has[r], b)}) >= Majority
                   /\ Tail_(b) # <<>> => Cardinality({r \in from : HasAll(has[r], b)}) > Tolerance
Counting(from) == {b \in {has[r] : r \in from} : Counts(b, from)}
State(l) == <<Len(l), Tail_(l)>>
\* First Majority answers with the same state. Then the logs, the furthest that counts
Agreed(from) == {s \in {State(has[r]) : r \in from} : Cardinality({r \in from : State(has[r]) = s}) >= Majority}
FromLogs(from) == {State(b) : b \in {b \in Counting(from) : \A c \in Counting(from) : Precedes(c, b)}}
Results(from) == Agreed(from) \cup FromLogs(from)
\* The last event of the controller is in a log: its rotation, or its interaction
Holds(l) == Len(l) = Len(own) /\ Begins(Tail_(own), Tail_(l))
Init == /\ own \in Owns /\ stored \in BOOLEAN /\ has \in [All -> Logs(own)]
        /\ stored => Cardinality({r \in Honest : Holds(has[r])}) >= Majority - Cardinality(Faulty)
Next == UNCHANGED vars
Spec == Init /\ [][Next]_vars
\* Whoever answers, and in whatever order
NeverStale == stored => \A from \in SUBSET All : \A s \in Results(from) :
                          s[1] = Len(own) /\ Begins(Tail_(own), s[2])
\* No honest replica has a "J" after the last rotation it knows
Quiet == \A r \in Honest : \A i \in DOMAIN Tail_(has[r]) : Tail_(has[r])[i] # "J"
\* The honest ones are enough, for what is stored
Ends == stored /\ Quiet => Results(Honest) # {}
EndsWithAll == stored /\ Quiet => Results(All) # {}
=============================================================================
