------------------------------ MODULE SlowerGossip ------------------------------
(* Copyright (c) 2026, Hal Hildebrand.
   All rights reserved.
   GNU Affero General Public License
   For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
   This file is part of the Delos Distributed Systems Framework. *)
(* Ethereal's gossip, which goes slower while nothing is lost (ADR-0025). How long does it take to bring what was lost?
   A member made item 1, its unit, gave it to member 1 only and stopped. The items after it are the votes that others make
   once they have it: whoever gets the newest item first makes the next. All that is sent at once is lost, so that only
   gossip brings anything. Turns come at any time within a round, which allows more than the code does. *)
EXTENDS Naturals, FiniteSets, TLC

CONSTANTS N, Items, Fast, Slow,
          Gap,     \* the longest time to the turn that is scheduled when something is found
          Hide,    \* how long an item that came from its maker is not offered, and half of it for what a member made
          Half,
          Overdue, \* a unit that is not output is a find for whoever holds it that long. 0: never
          Again,   \* TRUE: a find has an effect
          Within

VARIABLES has, hid, maker, held, len, left, todo, news, clock
vars == <<has, hid, maker, held, len, left, todo, news, clock>>

M == 1..N
L == N + 1
I == 1..Items
Others(m) == (M \cup {L}) \ {m}
Min(a, b) == IF a < b THEN a ELSE b
Dec(a) == IF a = 0 THEN 0 ELSE a - 1
Newest == CHOOSE i \in I : maker[i] # 0 /\ \A j \in I : j > i => maker[j] = 0
Offers(p) == {i \in has[p] : hid[p][i] = 0}
Done == \A m \in M : has[m] = I

Init == /\ has = [m \in M |-> IF m = 1 THEN {1} ELSE {}]
        /\ hid = [m \in M |-> [i \in I |-> IF m = 1 /\ i = 1 THEN Hide ELSE 0]]
        /\ maker = [i \in I |-> IF i = 1 THEN L ELSE 0]
        /\ held = [m \in M |-> 0]
        /\ len = [m \in M |-> Slow]
        /\ left \in [M -> 1..Slow]
        /\ todo \in {t \in [M -> SUBSET (M \cup {L})] : \A m \in M : t[m] \subseteq Others(m)}
        /\ news = [m \in M |-> FALSE]
        /\ clock = 0

\* The unit is output where all items are had
Waits(h) == 1 \in h /\ h # I

\* The rest of the round comes at the fast rate, after the turn that is scheduled
Rest(l) == Min(l, Gap + Fast)

Exchange(m, p) ==
    /\ p \in todo[m] /\ p \in M /\ left[m] > 0
    /\ LET toM == Offers(p) \ has[m]
           toP == Offers(m) \ has[p]
           late == Overdue > 0 /\ held[m] >= Overdue
           find == Again /\ (toM \cup toP # {} \/ late)
           n == Newest
           \* one of them has the newest, and the other gets it now
           g == IF n \in toM THEN m ELSE IF n \in toP THEN p ELSE 0
           more == n < Items /\ g # 0 /\ Cardinality({q \in M : n \in has[q]}) = 1
           Got(q, from, s) == [i \in I |-> IF more /\ q = g /\ i = n + 1 THEN Half
                                           ELSE IF i \in s THEN IF maker[i] = from THEN Hide ELSE 0
                                           ELSE hid[q][i]] IN
       /\ has' = [has EXCEPT ![m] = @ \cup toM \cup (IF more /\ g = m THEN {n + 1} ELSE {}),
                             ![p] = @ \cup toP \cup (IF more /\ g = p THEN {n + 1} ELSE {})]
       /\ hid' = [hid EXCEPT ![m] = Got(m, p, toM), ![p] = Got(p, m, toP)]
       /\ maker' = IF more THEN [maker EXCEPT ![n + 1] = g] ELSE maker
       /\ held' = [q \in M |-> IF Waits(has'[q]) THEN held[q] ELSE 0]
       /\ todo' = [todo EXCEPT ![m] = @ \ {p}]
       /\ news' = [news EXCEPT ![m] = @ \/ find]
       /\ len' = [len EXCEPT ![m] = IF find THEN Fast ELSE @]
       /\ left' = [left EXCEPT ![m] = IF find THEN Rest(@) ELSE @]
    /\ UNCHANGED clock

WithLiar(m) ==
    /\ left[m] > 0 /\ L \in todo[m]
    /\ todo' = [todo EXCEPT ![m] = @ \ {L}]
    /\ UNCHANGED <<has, hid, maker, held, len, left, news, clock>>

NextRound(m) ==
    /\ left[m] = 0
    /\ LET l == IF news[m] THEN Fast ELSE Min(2 * len[m], Slow) IN
       /\ len' = [len EXCEPT ![m] = l]
       /\ left' = [left EXCEPT ![m] = l]
    /\ todo' = [todo EXCEPT ![m] = Others(m)]
    /\ news' = [news EXCEPT ![m] = FALSE]
    /\ UNCHANGED <<has, hid, maker, held, clock>>

Tick ==
    /\ ~Done
    /\ \A m \in M : left[m] > 0 /\ (left[m] = 1 => todo[m] = {})
    /\ left' = [m \in M |-> left[m] - 1]
    /\ hid' = [m \in M |-> [i \in I |-> Dec(hid[m][i])]]
    /\ held' = [m \in M |-> IF Waits(has[m]) THEN Min(held[m] + 1, Overdue) ELSE 0]
    /\ clock' = Min(clock + 1, Within + 1)
    /\ UNCHANGED <<has, maker, len, todo, news>>

Next == \/ \E m \in M : (\E p \in M : Exchange(m, p)) \/ WithLiar(m) \/ NextRound(m)
        \/ Tick
Spec == Init /\ [][Next]_vars

InTime == Done \/ clock <= Within
=============================================================================
