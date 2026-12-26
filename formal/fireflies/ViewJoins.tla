------------------------------ MODULE ViewJoins ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* Fireflies. Joiners bring a note to the observers, which gossip gives to the others.
\* The observers vote for a ballot, the joiners that they know of. Do all members that
\* install a ballot install the same view? One attempt to vote, and one vote for each observer.
EXTENDS Naturals, FiniteSets, TLC
CONSTANTS Observers, Others, Faulty,  \* Faulty are observers that vote as they like
          Majority,
          Good, Wrong,  \* joiners. The note of a wrong one names another view
          Refuse,       \* observers refuse such a note, as gossip does
          Install       \* "held": joiners whose note is held. "wait": not before all notes
                        \* of the ballot are held. "all": every joiner of the ballot
VARIABLES notes,  \* of each member
          vote,   \* of each observer, a ballot or None
          seen,   \* of each member, the observers whose votes it has
          view    \* of each member, the joiners in its next view, or None
vars == <<notes, vote, seen, view>>
Members == Observers \cup Others
Honest == Members \ Faulty
Joiners == Good \cup Wrong
None == {"none"}
Init == /\ notes = [m \in Members |-> {}] /\ vote = [o \in Observers |-> None]
        /\ seen = [m \in Members |-> {}] /\ view = [m \in Members |-> None]
Bring(j, o) == /\ view[o] = None /\ j \notin notes[o] /\ (j \in Wrong => ~Refuse)
               /\ notes' = [notes EXCEPT ![o] = @ \cup {j}] /\ UNCHANGED <<vote, seen, view>>
\* Members gossip within a view, and a join is forgotten when the next view is installed
Gossip(p, m, j) == /\ view[p] = None /\ view[m] = None /\ j \in notes[p] \ notes[m] /\ j \in Good
                   /\ notes' = [notes EXCEPT ![m] = @ \cup {j}] /\ UNCHANGED <<vote, seen, view>>
Vote(o) == /\ vote[o] = None /\ view[o] = None
           /\ \E b \in IF o \in Faulty THEN SUBSET Joiners \ {{}} ELSE {notes[o]} \ {{}} : vote' = [vote EXCEPT ![o] = b]
           /\ UNCHANGED <<notes, seen, view>>
See(m, o) == /\ vote[o] # None /\ o \notin seen[m] /\ view[m] = None
             /\ seen' = [seen EXCEPT ![m] = @ \cup {o}] /\ UNCHANGED <<notes, vote, view>>
Finish(m) == /\ view[m] = None
             /\ \E b \in SUBSET Joiners \ {{}} :
                  /\ Cardinality({o \in seen[m] : vote[o] = b}) >= Majority
                  /\ Install = "wait" => b \subseteq notes[m]
                  /\ view' = [view EXCEPT ![m] = IF Install = "held" THEN b \cap notes[m] ELSE b]
             /\ UNCHANGED <<notes, vote, seen>>
Next == \/ \E m \in Honest : Finish(m) \/ \E o \in Observers : See(m, o)
        \/ \E o \in Observers : Vote(o) \/ \E j \in Joiners : Bring(j, o)
        \/ \E p \in Members, m \in Honest, j \in Joiners : Gossip(p, m, j)
Spec == Init /\ [][Next]_vars
        /\ \A m \in Honest : /\ WF_vars(Finish(m)) /\ \A o \in Observers : WF_vars(See(m, o))
                             /\ \A p \in Honest, j \in Joiners : WF_vars(Gossip(p, m, j))
OneView == \A m, x \in Honest : view[m] # None /\ view[x] # None => view[m] = view[x]
\* If one member installs a view, all do
AllFollow == \A m, x \in Honest : view[m] # None ~> view[x] # None
\* For the invariants only
Alike == Permutations(Observers \ Faulty)
\* Expected to be violated
NeverInstalled == \A m \in Honest : view[m] = None
=============================================================================
