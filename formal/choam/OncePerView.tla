---------------------------- MODULE OncePerView ----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* CHOAM. A transaction names a view. The committee of a view
\* puts only transactions of that view in its blocks, and each once. A submitter sends the
\* same one again to other members until it is in a block. What is ordered is the same for
\* all members, which go through it each at its own pace and can restart. Is a transaction
\* executed twice, and do the members ever make different blocks?
EXTENDS Naturals, Sequences, FiniteSets
CONSTANTS Correct,      \* members of both committees. A faulty one orders what it likes
          Tx, Most,     \* transactions, and what is ordered in a view at most
          Named,        \* the view counts. FALSE: a transaction is taken in any view
          Remembers,    \* each once in a view. FALSE: as often as it is ordered
          FromStart     \* a member that restarts goes through the whole view again.
                        \* FALSE: it goes on where it was, without what it remembered
VARIABLES names,        \* of each transaction, the view it names
          ordered,      \* of each view, in order
          ended,        \* the length of what was ordered when the last block was made, 0 before
          view, at,     \* of each member, and how much of the view it has gone through
          seen,         \* what it has put in blocks of the view
          blocks,       \* of each member and view, what it has made or made again
          signed        \* and what others have seen of it
vars == <<names, ordered, ended, view, at, seen, blocks, signed>>
Views == {1, 2}
Init == /\ names \in [Tx -> Views] /\ ordered = [v \in Views |-> <<>>] /\ ended = 0
        /\ view = [m \in Correct |-> 1] /\ at = [m \in Correct |-> 0] /\ seen = [m \in Correct |-> {}]
        /\ blocks = [m \in Correct |-> [v \in Views |-> <<>>]] /\ signed = blocks
\* The view a member is in takes what is submitted. A faulty one orders anything, at any time
Order(t, v) == /\ Len(ordered[v]) < Most /\ (v = 2 => ended # 0)
               /\ ordered' = [ordered EXCEPT ![v] = Append(@, t)]
               /\ UNCHANGED <<names, ended, view, at, seen, blocks, signed>>
End == /\ ended = 0 /\ ordered[1] # <<>> /\ ended' = Len(ordered[1])
       /\ UNCHANGED <<names, ordered, view, at, seen, blocks, signed>>
Longer(a, b) == IF Len(a) > Len(b) THEN a ELSE b
Go(m) ==
  LET v == view[m]
      t == ordered[v][at[m] + 1]
      takes == /\ Named => names[t] = v
               /\ Remembers => t \notin seen[m]
               /\ v = 1 /\ ended # 0 => at[m] < ended    \* after the last block nothing is taken
  IN /\ at[m] < Len(ordered[v]) /\ at' = [at EXCEPT ![m] = @ + 1]
     /\ (v = 1 /\ ended = 0) \/ v = 2 \/ ended # 0
     /\ IF takes THEN /\ blocks' = [blocks EXCEPT ![m][v] = Append(@, t)]
                      /\ seen' = [seen EXCEPT ![m] = @ \cup {t}]
                      /\ signed' = [signed EXCEPT ![m][v] = Longer(@, blocks'[m][v])]
        ELSE UNCHANGED <<blocks, seen, signed>>
     /\ UNCHANGED <<names, ordered, ended, view>>
Change(m) == /\ view[m] = 1 /\ ended # 0 /\ at[m] >= ended /\ view' = [view EXCEPT ![m] = 2]
             /\ at' = [at EXCEPT ![m] = 0] /\ seen' = [seen EXCEPT ![m] = {}]
             /\ UNCHANGED <<names, ordered, ended, blocks, signed>>
Restart(m) == /\ seen' = [seen EXCEPT ![m] = {}]
              /\ IF FromStart THEN at' = [at EXCEPT ![m] = 0] /\ blocks' = [blocks EXCEPT ![m][view[m]] = <<>>]
                 ELSE UNCHANGED <<at, blocks>>
              /\ UNCHANGED <<names, ordered, ended, view, signed>>
Next == \/ (\E t \in Tx, v \in Views : Order(t, v)) \/ End
        \/ \E m \in Correct : Go(m) \/ Change(m) \/ Restart(m)
Spec == Init /\ [][Next]_vars
Begins(a, b) == Len(a) <= Len(b) /\ SubSeq(b, 1, Len(a)) = a
\* Nobody signs two blocks for one height, and all members make the same
OwnAgain == \A m \in Correct, v \in Views : Begins(blocks[m][v], signed[m][v])
SameBlocks == \A m, n \in Correct, v \in Views : Begins(signed[m][v], signed[n][v]) \/ Begins(signed[n][v], signed[m][v])
Times(t, s) == Cardinality({i \in 1..Len(s) : s[i] = t})
Once == \A m \in Correct, t \in Tx : Times(t, signed[m][1]) + Times(t, signed[m][2]) <= 1
\* What was ordered in the view it names before the last block is in a block, once a member has come so far
NotLost == \A m \in Correct : view[m] = 2 =>
              \A i \in 1..ended : names[ordered[1][i]] = 1 => Times(ordered[1][i], blocks[m][1]) = 1
\* Expected to be violated
NeverBoth == \A m \in Correct : signed[m][1] = <<>> \/ signed[m][2] = <<>>
=============================================================================
