------------------------------ MODULE ViewLists ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* A chain of views. Each lists its observers with the run (start) of each that counts there, as part of the ballot.
\* What this is for: restarts with and without the stored votes, joiners, the first view, gateways that lie to a member
\* that starts, and messages that are lost (whoever installs or votes has seen any part of what was said).
\* The rounds of one view are not here but in ViewAttempts: a view is decided by Q equal votes, and an honest run says
\* one thing in it. So a second word of an honest observer that counts anywhere shows up as two views.
\* The key that is listed is part of the run here: a message counts with what is listed, and with nothing else.
EXTENDS Naturals, Sequences, FiniteSets, TLC
CONSTANTS Members, Liar, First,   \* the observers of the first view: one founder, or four
          MaxHeight, MaxRestarts,
          LiesAtStart,            \* whether all gateways that a starting member asks may lie
          RunCounts,              \* only the listed run counts. FALSE: any run does
          HeightKept,             \* a member that has spoken in a later view is silent in one before
          LinkHasHeight           \* the link in a vote covers the height
VARIABLES run, up, view, misled, store, said, real, restarts
vars == <<run, up, view, misled, store, said, real, restarts>>
Honest == Members \ {Liar}
None == [h |-> 0, cs |-> <<9>>]
Observers(c) == IF c = 1 THEN {1, 2, 3, 4} ELSE {2, 3, 4, 5}
Changes == {1, 2}
Q(list) == IF Cardinality(DOMAIN list) = 1 THEN 1 ELSE 3
Link(v) == IF LinkHasHeight THEN [h |-> v.h, cs |-> v.cs] ELSE [h |-> 0, cs |-> v.cs]
Place(v) == [h |-> v.h, cs |-> v.cs]
Genesis == [h |-> 0, cs |-> <<>>, list |-> [o \in First |-> 1]]
Next1(v, b) == [h |-> v.h + 1, cs |-> Append(v.cs, b.c), list |-> b.list]
\* What a voter may think of the runs: of the one of its own what it is, of the others any so far
Lists(m, c) == {l \in [Observers(c) -> 1..(1 + MaxRestarts)] :
                  \A o \in Observers(c) : IF o = m THEN l[o] = run[o] ELSE l[o] <= run[o]}
Init == /\ run = [m \in Members |-> 1]
        /\ up = [m \in Honest |-> m \in First]
        /\ view = [m \in Honest |-> Genesis]
        /\ misled = [m \in Honest |-> FALSE]
        /\ store = [m \in Honest |-> None]
        /\ said = {}
        /\ real = {Genesis}
        /\ restarts = 0
Counts(o, r, v) == o \in DOMAIN v.list /\ (~RunCounts \/ v.list[o] = r)
MayVote(m) == LET v == view[m] IN
  /\ up[m] /\ v.h < MaxHeight /\ m \in DOMAIN v.list
  /\ (RunCounts => v.list[m] = run[m])
  /\ \/ store[m] = None
     \/ v.h > store[m].h
     \/ ~HeightKept /\ Place(v) # store[m]
Vote(m) ==
  /\ MayVote(m)
  /\ \E c \in Changes : \E l \in Lists(m, c) :
       said' = said \cup {[o |-> m, r |-> run[m], link |-> Link(view[m]), b |-> [c |-> c, list |-> l]]}
  /\ store' = [store EXCEPT ![m] = Place(view[m])]
  /\ UNCHANGED <<run, up, view, misled, real, restarts>>
Ballots(v) == {s.b : s \in {x \in said : x.link = Link(v)}}
For(v, b) == {o \in DOMAIN v.list : (o = Liar) \/ \E s \in said : s.o = o /\ s.link = Link(v) /\ s.b = b /\ Counts(o, s.r, v)}
Install(m) ==
  /\ up[m] /\ view[m].h < MaxHeight
  /\ \E b \in Ballots(view[m]) :
       /\ Cardinality(For(view[m], b)) >= Q(view[m].list)
       /\ view' = [view EXCEPT ![m] = Next1(view[m], b)]
       /\ real' = IF misled[m] THEN real ELSE real \cup {Next1(view[m], b)}
  /\ UNCHANGED <<run, up, misled, store, said, restarts>>
\* A view that lying gateways make up: the place of a real one with any list, or its history with another height
MadeUp(m) == {[h |-> h, cs |-> v.cs, list |-> [o \in DOMAIN v.list |-> IF o = m THEN run'[m] ELSE v.list[o]]] :
                 v \in real, h \in 0..MaxHeight}
Enter(m) ==
  \/ \E v \in real : view' = [view EXCEPT ![m] = v] /\ misled' = [misled EXCEPT ![m] = FALSE]
  \/ LiesAtStart /\ \E v \in MadeUp(m) : view' = [view EXCEPT ![m] = v] /\ misled' = [misled EXCEPT ![m] = TRUE]
Restart(m, keeps) ==
  /\ up[m] /\ restarts < MaxRestarts
  /\ restarts' = restarts + 1
  /\ run' = IF keeps THEN run ELSE [run EXCEPT ![m] = @ + 1]
  /\ store' = IF keeps THEN store ELSE [store EXCEPT ![m] = None]
  /\ Enter(m)
  /\ UNCHANGED <<up, said, real>>
Join(m) ==
  /\ ~up[m] /\ up' = [up EXCEPT ![m] = TRUE]
  /\ run' = run
  /\ Enter(m)
  /\ UNCHANGED <<store, said, real, restarts>>
Next == \E m \in Honest : Vote(m) \/ Install(m) \/ Join(m) \/ \E k \in BOOLEAN : Restart(m, k)
Spec == Init /\ [][Next]_vars
OneChain == \A v, w \in real : v.h = w.h => v = w
\* What ViewAttempts takes for granted: a run says one thing in a view, whichever member it is misled into
OneWord == \A s, t \in said : s.o = t.o /\ s.r = t.r /\ s.link = t.link => s = t
\* Expected to be violated: that shows that the views do change
NeverTwo == \A v \in real : v.h < MaxHeight
\* Expected to be violated: a member that lost its votes speaks in a later view
NeverBack == \A s \in said : s.r = 1
=============================================================================
