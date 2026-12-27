------------------------------ MODULE ViewHeal ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* Observers that start again without their votes have a new run, and count only once a view lists it. The members of the
\* group stay the same, so all its views have the same id. A vote on the next view is one step here (ViewAttempts has the
\* attempts), of Q observers that count and that know of a new run. Who has part in it installs at once, the others
\* have to be helped. Old notes can be sent again at any time.
\* Restarts: only as long as Q observers count without the one that starts again.
\* Trigger: a new run is a reason for a view change. ByLink: notes and gossip name the place of the view, else its id.
\* All steps but Restart go up in some number, so there is no cycle. What the group comes to is seen where none is left.
EXTENDS Naturals, FiniteSets, TLC
CONSTANTS Members, Q, T, MaxHeight, MaxRestarts, Trigger, ByLink
VARIABLES at, run, ep, list, top, sent, held, restarts
vars == <<at, run, ep, list, top, sent, held, restarts>>
Heights == 0..MaxHeight
Note(o, h, e, r) == [o |-> o, h |-> h, e |-> e, r |-> r]
Same(g, h) == ~ByLink \/ g = h
Counts(o, h) == list[h][o] = run[o]
Init ==
  /\ at = [o \in Members |-> 0] /\ run = [o \in Members |-> 0] /\ ep = [o \in Members |-> 0]
  /\ list = [h \in Heights |-> [o \in Members |-> 0]] /\ top = 0 /\ restarts = 0
  /\ sent = {Note(o, 0, 0, 0) : o \in Members}
  /\ held = [v \in Members |-> [o \in Members |-> Note(o, 0, 0, 0)]]
Restart(o) ==
  /\ restarts < MaxRestarts /\ restarts' = restarts + 1
  /\ Cardinality({p \in Members \ {o} : Counts(p, top)}) >= Q
  /\ run' = [run EXCEPT ![o] = restarts + 1]
  /\ at' = [at EXCEPT ![o] = top]
  /\ ep' = [ep EXCEPT ![o] = 0]
  /\ sent' = sent \cup {Note(o, top, 0, restarts + 1)}
  /\ UNCHANGED <<list, top, held>>
Takes(v, n) == LET has == held[v][n.o] IN
  Same(n.h, at[v]) /\ (n.e > has.e \/ ~Same(has.h, at[v]))
Deliver(v, n) ==
  /\ n.o # v /\ Takes(v, n)
  /\ held' = [held EXCEPT ![v][n.o] = n]
  /\ UNCHANGED <<at, run, ep, list, top, sent, restarts>>
\* A member that sees an old note of its own makes one that comes after it
Outrun(o) ==
  /\ \E v \in Members \ {o} : LET n == held[v][o] IN
       /\ at[v] = at[o] /\ Same(n.h, at[o]) /\ n.r # run[o] /\ n.e >= ep[o]
       /\ ep' = [ep EXCEPT ![o] = n.e + 1]
       /\ sent' = sent \cup {Note(o, at[o], n.e + 1, run[o])}
  /\ UNCHANGED <<at, run, list, top, held, restarts>>
Knows(v, o) == IF v = o THEN run[o] ELSE held[v][o].r
\* The member's note is of this view, and names another run than the list
Reason(v) == \E o \in Members \ {v} : Same(held[v][o].h, at[v]) /\ held[v][o].r # list[at[v]][o]
Named(voters, o) == LET most == {r \in {Knows(v, o) : v \in voters} : Cardinality({v \in voters : Knows(v, o) = r}) > T}
                    IN IF most # {} THEN most ELSE {Knows(v, o) : v \in voters}
Change ==
  /\ Trigger /\ top < MaxHeight
  /\ \E voters \in SUBSET {o \in Members : at[o] = top /\ Counts(o, top) /\ Reason(o)} :
       /\ Cardinality(voters) = Q
       /\ \E next \in [Members -> 0..restarts] :
            /\ \A o \in Members : next[o] \in Named(voters, o)
            /\ list' = [list EXCEPT ![top + 1] = next]
       /\ \E first \in (SUBSET {o \in Members : at[o] = top}) \ {{}} :
            /\ at' = [o \in Members |-> IF o \in first THEN top + 1 ELSE at[o]]
            /\ ep' = [o \in Members |-> IF o \in first THEN 0 ELSE ep[o]]
            /\ sent' = sent \cup {Note(o, top + 1, 0, run[o]) : o \in first}
  /\ top' = top + 1
  /\ UNCHANGED <<run, held, restarts>>
\* Only who names another view in its gossip is seen to be behind. It is given what has installed the next one
Help(o) ==
  /\ at[o] < top /\ ~Same(at[o], top)
  /\ at' = [at EXCEPT ![o] = @ + 1]
  /\ ep' = [ep EXCEPT ![o] = 0]
  /\ sent' = sent \cup {Note(o, at[o] + 1, 0, run[o])}
  /\ UNCHANGED <<run, list, top, held, restarts>>
Go == Change \/ \E o \in Members : Outrun(o) \/ Help(o) \/ \E n \in sent : Deliver(o, n)
Next == Go \/ \E o \in Members : Restart(o)
Spec == Init /\ [][Next]_vars
\* Once nothing is left to do all are in the last view, and it lists all as they are
Heals == ~ENABLED Go => \A o \in Members : at[o] = top /\ Counts(o, top)
\* No more views than there were restarts, so that the bound is not what ends it
Bounded == top <= restarts
\* Expected to be violated: it does heal
NeverHealed == ~(restarts = MaxRestarts /\ \A o \in Members : at[o] = top /\ Counts(o, top))
Alike == Permutations(Members)
=============================================================================
