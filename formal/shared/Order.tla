------------------------------- MODULE Order -------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* What Ethereal owes to what is built on it: each member gets rounds in one
\* order, the same for all. A member that starts again gets them from the start.
\* A round names its epoch, so members also agree where an epoch ends.
EXTENDS Naturals, Sequences
CONSTANT Members
VARIABLES out,  \* the rounds each member has got since it last started
          most  \* the longest order any member has ever got

Prefix(s, t) == Len(s) <= Len(t) /\ SubSeq(t, 1, Len(s)) = s
Init == out = [m \in Members |-> <<>>] /\ most = <<>>
Others(m) == \A p \in Members \ {m} : out'[p] = out[p]
Get(m) == /\ Others(m) /\ Prefix(out[m], out'[m])
          /\ \/ Prefix(out'[m], most) /\ most' = most
             \/ Prefix(most, out'[m]) /\ most' = out'[m]
StartAgain(m) == Others(m) /\ Prefix(out'[m], most) /\ most' = most
Next == DOMAIN out' = Members /\ \E m \in Members : Get(m) \/ StartAgain(m)
Spec == Init /\ [][Next]_<<out, most>>
=============================================================================
