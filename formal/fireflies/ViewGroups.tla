----------------------------- MODULE ViewGroups -----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* What one member keeps of what it has said, over any starts, and over groups formed anew (each with a random origin).
\* The gateways can put it into any view of any group each time. It says one thing on each level of a view: a vote, then a
\* confirmation, then those of the next attempt. With its store it takes up what it has said there and goes on after it.
\* It keeps what it said in the last view that it spoke in, the group and the height of that, and the groups it has left.
\* KeepsLeft: it is silent in a group that it has left for another. KeepsHeight: also in a view before the last one.
EXTENDS Naturals, Sequences, FiniteSets
CONSTANTS Groups, Places, MaxHeight, Levels, KeepsLeft, KeepsHeight
VARIABLES in, silent, cast, store, left, said
vars == <<in, silent, cast, store, left, said>>
Views == [g : Groups, h : 0..MaxHeight, p : Places]
Nothing == [g |-> 0, h |-> 0, p |-> 0]
Words == {1, 2}
Init == /\ in \in Views /\ silent = FALSE /\ cast = <<>>
        /\ store = [v |-> Nothing, cast |-> <<>>] /\ left = {} /\ said = {}
Same(v) == store.v = v
Say(w) ==
  /\ ~silent /\ Len(cast) < Levels
  /\ cast' = Append(cast, w) /\ store' = [v |-> in, cast |-> cast']
  /\ said' = said \cup {[v |-> in, l |-> Len(cast'), w |-> w]}
  /\ UNCHANGED <<in, silent, left>>
Start(v) ==
  /\ in' = v /\ UNCHANGED said
  /\ IF store.v = Nothing THEN silent' = FALSE /\ cast' = <<>> /\ UNCHANGED <<store, left>>
     ELSE IF store.v.g = v.g
     THEN /\ silent' = (KeepsHeight /\ (v.h < store.v.h \/ (v.h = store.v.h /\ ~Same(v))))
          /\ cast' = IF Same(v) THEN store.cast ELSE <<>>
          /\ UNCHANGED <<store, left>>
     ELSE IF KeepsLeft /\ v.g \in left THEN silent' = TRUE /\ cast' = <<>> /\ UNCHANGED <<store, left>>
     ELSE /\ silent' = FALSE /\ cast' = <<>>
          /\ left' = left \cup {store.v.g} /\ UNCHANGED store
Next == (\E w \in Words : Say(w)) \/ \E v \in Views : Start(v)
Spec == Init /\ [][Next]_vars
OneWord == \A s, t \in said : s.v = t.v /\ s.l = t.l => s = t
=============================================================================
