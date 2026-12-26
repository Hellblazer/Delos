-------------------------------- MODULE Chain --------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* What the chain owes those who use it: every member has a prefix of one chain,
\* and its own part only grows. A member without state has the empty one.
EXTENDS Naturals, Sequences
VARIABLE head
Prefix(s, t) == Len(s) <= Len(t) /\ SubSeq(t, 1, Len(s)) = s
OneChain(h) == \A m, p \in DOMAIN h : Prefix(h[m], h[p]) \/ Prefix(h[p], h[m])
Init == OneChain(head)
Next == /\ OneChain(head') /\ DOMAIN head' = DOMAIN head
        /\ \A m \in DOMAIN head : Prefix(head[m], head'[m])
Spec == Init /\ [][Next]_head
=============================================================================
