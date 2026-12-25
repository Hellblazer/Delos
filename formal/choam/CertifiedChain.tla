----------------------------- MODULE CertifiedChain -----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* Members take blocks that the committee of the present view certifies. The last
\* block of a view names the next committee. A newcomer joins from what the others
\* hold. A block is written as the sequence of contents from genesis up to it, as
\* its hash covers all of that. A faulty seat signs everything.
EXTENDS Naturals, FiniteSets, Sequences, TLC
CONSTANTS Correct, Newcomer, Third,  \* Newcomer and Third are correct, and take turns in the committee
          Faulty, T,
          Top,         \* the last height
          Picks,       \* committees that the order may choose
          Crashes,     \* how often members stop and start
          Cut,         \* correct members that are never reached
          Needed,      \* signatures that make a block valid. T + 1
          Votes,       \* members that must hold what a newcomer joins from. T + 1
          OneOrder,    \* seats of a view make their blocks from one order
          Stops,       \* a seat makes no block after the last one of its view
          OwnKeys      \* a signature counts only for the view it was made in
VARIABLES head,    \* the chain a member has applied
          made,    \* the view a seat makes blocks of and the last one it made, or None
          signed,  \* pairs of a view and a block
          order,   \* what each view has ordered, as chains
          crashes
vars == <<head, made, signed, order, crashes>>

None == <<>>
Real == 1       \* the content of the genesis block
Forged == 0     \* that of a genesis block of the faulty members' own
Contents == {1, 2}
Prefix(s, t) == Len(s) <= Len(t) /\ SubSeq(t, 1, Len(s)) = s
\* Blocks 1 (genesis), 3 and 5 each begin a view and name its committee
Start(s) == IF s = None THEN 0 ELSE IF Len(s) % 2 = 1 THEN Len(s) ELSE Len(s) - 1
View(s) == SubSeq(s, 1, Start(s))
Seats(v) == Faulty \cup (Correct \ (IF v[Len(v)] = 1 THEN {Newcomer} ELSE {Third}))
Quorum == 2 * T + 1
\* Correct seats whose signature on b counts for a member in view v
Signers(v, b) == {p \in Seats(v) \cap Correct : \E s \in signed[p] : s[2] = b /\ (OwnKeys => s[1] = v)}
\* Committee.validate
Valid(v, b) == Cardinality(Signers(v, b) \cup Faulty) >= Needed

Init == /\ head = [m \in Correct |-> IF m = Newcomer THEN <<>> ELSE <<Real>>]
        /\ made = [m \in Correct |-> None] /\ signed = [m \in Correct |-> {}]
        /\ order = {} /\ crashes = 0

\* A seat makes the next block of view v, after s
Add(m, v, s) == /\ m \notin Cut /\ m \in Seats(v) /\ Len(s) < Top
                /\ Stops => Len(s) < Len(v) + 2
                /\ \E x \in (IF Len(s) % 2 = 0 THEN Picks ELSE {1}) :
                     LET b == Append(s, x)
                     IN /\ OneOrder => \A o \in order : o[1] = v /\ Len(o[2]) = Len(b) => o[2] = b
                        /\ order' = IF OneOrder THEN order \cup {<<v, b>>} ELSE order
                        /\ made' = [made EXCEPT ![m] = <<v, b>>]
                        /\ signed' = [signed EXCEPT ![m] = @ \cup {<<v, b>>}]
                /\ UNCHANGED <<head, crashes>>
\* It goes on in the view it is in, or begins the one its chain has come to. It
\* then makes no more of the view before, which the chain it has shows to be over
Make(m) == \/ /\ IF made[m] = None THEN FALSE ELSE ~Stops \/ made[m][1] = View(head[m])
              /\ Add(m, made[m][1], made[m][2])
           \/ /\ head[m] # <<>>
              /\ IF made[m] = None THEN TRUE ELSE Len(made[m][1]) < Start(head[m])
              /\ Add(m, View(head[m]), View(head[m]))
Take(m, x) == /\ m \notin Cut /\ Len(head[m]) < Top
              /\ IF head[m] = None THEN FALSE ELSE Valid(View(head[m]), Append(head[m], x))
              /\ head' = [head EXCEPT ![m] = Append(@, x)]
              /\ UNCHANGED <<made, signed, order, crashes>>
\* Without help of the faulty: a quorum of seats has signed, or a correct member has the block
Sure(m, x) == LET b == Append(head[m], x)
              IN \/ Cardinality(Signers(View(head[m]), b)) >= Quorum
                 \/ \E p \in Correct \ Cut : Prefix(b, head[p])
TakeSure(m, x) == IF head[m] = None THEN FALSE ELSE Sure(m, x) /\ Take(m, x)

\* What a newcomer may be offered, and what its certifications say. A committee
\* that a forged genesis block names is the faulty members' own
Chains == UNION {{<<g>> \o s : s \in [1..n -> Contents]} : g \in {Real, Forged}, n \in 0..(Top - 1)}
Holders(b) == {p \in Correct \ {Newcomer} : Prefix(b, head[p])}
Certified(b) == b[1] = Forged \/ \A n \in 2..Len(b) : Valid(View(SubSeq(b, 1, n - 1)), SubSeq(b, 1, n))
Joining(b) == /\ head[Newcomer] = <<>> /\ Newcomer \notin Cut /\ Certified(b)
              /\ head' = [head EXCEPT ![Newcomer] = b]
              /\ UNCHANGED <<made, signed, order, crashes>>
Join(b) == Cardinality(Holders(b) \cup Faulty) >= Votes /\ Joining(b)
JoinSure == \E b \in Chains : Cardinality(Holders(b) \ Cut) > T /\ Joining(b)

\* It keeps its blocks, and goes through the order of the view again
Crash(m) == /\ crashes < Crashes /\ made[m] # None
            /\ made' = [made EXCEPT ![m] = None] /\ crashes' = crashes + 1
            /\ UNCHANGED <<head, signed, order>>
Next == \/ \E m \in Correct : Make(m) \/ Crash(m) \/ \E x \in Contents : Take(m, x)
        \/ \E b \in Chains : Join(b)
Steps == Init /\ [][Next]_vars
Makes == \A m \in Correct : WF_vars(Make(m))
Takes == \A m \in Correct : WF_vars(\E x \in Contents : TakeSure(m, x))
Joins == WF_vars(JoinSure)
Spec == Steps /\ Makes /\ Takes /\ Joins
WithoutMake == Steps /\ Takes /\ Joins
WithoutTake == Steps /\ Makes /\ Joins
WithoutJoin == Steps /\ Makes /\ Takes

\* The two that always have a seat are alike
Alike == Permutations(Correct \ {Newcomer, Third})
OneChain == \A m, p \in Correct : Prefix(head[m], head[p]) \/ Prefix(head[p], head[m])
Chain == INSTANCE Chain
IsAChain == Chain!Spec
AllGetIt == <>(\A m \in Correct \ Cut : Len(head[m]) = Top)
\* Expected to be violated: a newcomer that joined has a seat and signs
NewcomerNeverSigns == signed[Newcomer] = {}
=============================================================================
