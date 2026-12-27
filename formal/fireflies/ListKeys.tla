------------------------------ MODULE ListKeys ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* Which keys the next vote lists for one observer, after an attempt that has confirmed nothing. The log of the observer
\* has the events 1..Last, and Listed is that of the present view. Event 0 of a vote: it does not list the observer. Forged
\* is an event that is in no log. An honest voter names the last event that it knows, and none before Listed. The one that
\* counts sees any Q votes at least, and knows some of the events: it can tell which is later only of those that it has.
\* The rule: the latest event that more than T voters name, or name a later one of. If there is none, the last that is
\* known here. AnyNamed: without the minimum. Floor: what is before Listed is left out, whoever names it.
EXTENDS Naturals, FiniteSets
CONSTANTS Honest, Liars, Q, T, Last, Listed, AnyNamed, Floor
VARIABLES knows, lists, has, of, lie
vars == <<knows, lists, has, of, lie>>
All == Honest \cup Liars
Forged == Last + 1
Real == Listed..Last
Init ==
  /\ knows \in [Honest -> Real]
  /\ lists \in [Honest -> BOOLEAN]
  /\ has \in SUBSET (1..Last) /\ Listed \in has
  /\ of \in {s \in SUBSET All : Cardinality(s) >= Q}
  /\ lie \in [Liars -> 0..Forged]
Next == UNCHANGED vars
Spec == Init /\ [][Next]_vars
Says(j) == IF j \in Liars THEN lie[j] ELSE IF lists[j] THEN knows[j] ELSE 0
Follows(e, d) == e = d \/ (e > d /\ e \in has /\ d \in has)
Named == {Says(j) : j \in of} \ {0}
Backed(d) == Cardinality({j \in of : Says(j) # 0 /\ Follows(Says(j), d)}) > (IF AnyNamed THEN 0 ELSE T)
Max(s) == CHOOSE e \in s : \A d \in s : e >= d
Chosen == LET backed == {d \in Named : Backed(d) /\ (Floor => d >= Listed)} IN IF backed # {} THEN Max(backed) ELSE Max(has)
\* No liar gets keys listed that are not the observer's
OfTheLog == Chosen \in 1..Last
\* nor any that the present view has replaced already, if the observer is in the votes of all honest ones
NotBefore == (\A i \in Honest : lists[i]) => Chosen >= Listed
\* nor if some do not list it
NeverBefore == Chosen >= Listed
=============================================================================
