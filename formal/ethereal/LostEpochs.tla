----------------------------- MODULE LostEpochs -----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* Where a member goes on once it has got back the epochs it had lost, see Handover. Each member has the newest epoch that
\* it has opened, the one it makes units in, and those it has ordered. An epoch is first ordered, and has ended once Q
\* members gave their shares. A member drops an epoch when it opens the one Held later. Members stop and start again until
\* Calm; from then on all correct ones are up, and the liars are silent. What a member has ordered is in its log at once.
EXTENDS Naturals, FiniteSets, TLC
CONSTANTS Correct, L, T, Held, Last,
          Alone,    \* a member can order an open epoch that it makes no units in
          Jump      \* Where a member's units go on. "notlost": into the first epoch that is not lost, once all before it
                    \* are ordered here. "first": into the first that it has not ordered, once it is not halted.
                    \* "newest": into the newest open here that it may enter. "next": only into the one after its last
VARIABLES end,      \* epochs that have ended; the newest is end + 1
          full,     \* the newest has units enough to be wholly ordered
          shares,   \* the correct members that have given their share of the newest
          lies,     \* how many liars have
          at, open, done, up, calm,
          passed    \* epochs it has made no units in though it is past them, and has not ordered. Its Adder does not
                    \* move in those, so it cannot order them by itself
vars == <<end, full, shares, lies, at, open, done, up, calm, passed>>
Q == Cardinality(Correct) + L - T
Lies == IF calm THEN 0 ELSE L
New == end + 1
Init == /\ end = 0 /\ full = FALSE /\ shares = {} /\ lies = 0
        /\ at = [i \in Correct |-> 1] /\ open = at /\ done = [i \in Correct |-> 0] /\ up = Correct /\ calm = FALSE
        /\ passed = [i \in Correct |-> {}]
Holds(j, e) == open[j] >= e /\ e + Held > open[j]
Others(i, e) == \E j \in up \ {i} : Holds(j, e)
Makers == {i \in up : at[i] = New}
\* Units enough for all rounds of the newest epoch
Fill == /\ ~full /\ New <= Last /\ Cardinality(Makers) + Lies >= Q
        /\ full' = TRUE /\ UNCHANGED <<end, shares, lies, at, open, done, up, calm, passed>>
\* The share is in a unit past the last level, which needs units of Q members before it
Share(i) == /\ i \in Makers \ shares /\ done[i] >= New /\ Cardinality(Makers) + Lies >= Q
            /\ shares' = shares \cup {i} /\ UNCHANGED <<end, full, lies, at, open, done, up, calm, passed>>
LiarShare == /\ ~calm /\ full /\ lies < L /\ lies' = lies + 1 /\ UNCHANGED <<end, full, shares, at, open, done, up, calm, passed>>
End == /\ Cardinality(shares) + lies >= Q
       /\ end' = New /\ full' = FALSE /\ shares' = {} /\ lies' = 0 /\ UNCHANGED <<at, open, done, up, calm, passed>>
MayEnter(i, e) == e <= done[i] + Held - 1
Max(X) == CHOOSE x \in X : \A y \in X : y <= x
Enters(i, e) == /\ at' = [at EXCEPT ![i] = e] /\ open' = [open EXCEPT ![i] = IF @ < e THEN e ELSE @]
                /\ passed' = [passed EXCEPT ![i] = @ \cup {x \in (at[i] + 1)..(e - 1) : x > done[i]}]
                /\ UNCHANGED <<end, full, shares, lies, done, up, calm>>
\* From the shares of the epoch it is in, or a first unit of the next
Step(i) == /\ i \in up /\ at[i] <= end /\ MayEnter(i, at[i] + 1) /\ (Others(i, at[i]) \/ Others(i, at[i] + 1))
           /\ Enters(i, at[i] + 1)
Halted(i) == \/ done[i] + Held < open[i]
             \/ Cardinality({j \in up : open[j] > done[i] + Held}) + Lies > T
\* With the proof from a first unit of that epoch
Proven(i, e) == (e <= end /\ Others(i, e)) \/ (e = New /\ \E j \in up : at[j] = e)
\* Closed here, or closed by more than T: by their first units, or the oldest epoch they say they hold. Liars may say so too
Past(i, n) == Max({0} \cup {e \in 1..Last : open[i] >= e + Held \/ Cardinality({j \in up : open[j] >= e + Held}) + n > T})
Lost(i) == {Past(i, 0), Past(i, Lies)}
Leap(i) == /\ i \in up
           /\ \E e \in (at[i] + 1)..open[i] :
                 /\ MayEnter(i, e) /\ Proven(i, e)
                 /\ Jump = "newest" => e = Max({x \in 1..open[i] : MayEnter(i, x)})
                 /\ Jump = "first" => ~Halted(i) /\ e = done[i] + 1
                 /\ Jump = "notlost" => e - 1 \in Lost(i) /\ done[i] >= e - 1
                 /\ Enters(i, e)
\* On first units of the next epoch from more than T, or on the word of more than T that they have ordered this one
Open(i) == /\ i \in up /\ open[i] <= Last
           /\ \/ open[i] < end /\ Others(i, open[i] + 1)
              \/ open[i] = end /\ Cardinality(Makers) + Lies > T
              \/ Cardinality({j \in up : done[j] >= open[i]}) + Lies > T
           /\ open' = [open EXCEPT ![i] = @ + 1] /\ UNCHANGED <<end, full, shares, lies, at, done, up, calm, passed>>
Ordered(i) == /\ done' = [done EXCEPT ![i] = @ + 1] /\ passed' = [passed EXCEPT ![i] = @ \ {done[i] + 1}]
              /\ UNCHANGED <<end, full, shares, lies, at, open, up, calm>>
CatchUp(i) == /\ i \in up /\ (done[i] < end \/ (done[i] = end /\ full))
              /\ done[i] + 1 <= open[i]
              /\ Alone \/ (done[i] + 1 <= at[i] /\ done[i] + 1 \notin passed[i])
              /\ Holds(i, done[i] + 1) /\ Others(i, done[i] + 1) /\ Ordered(i)
Regain(i) == /\ i \in up /\ Halted(i) /\ Cardinality({j \in up \ {i} : done[j] > done[i]}) > T /\ Ordered(i)
Stop(i) == ~calm /\ i \in up /\ up' = up \ {i} /\ UNCHANGED <<end, full, shares, lies, at, open, done, calm, passed>>
Start(i) == ~calm /\ i \notin up /\ up' = up \cup {i} /\ UNCHANGED <<end, full, shares, lies, at, open, done, calm, passed>>
Calm == ~calm /\ up = Correct /\ calm' = TRUE /\ UNCHANGED <<end, full, shares, lies, at, open, done, up, passed>>
Good == Fill \/ End \/ \E i \in Correct : Share(i) \/ Step(i) \/ (Jump # "next" /\ Leap(i)) \/ Open(i) \/ CatchUp(i) \/ Regain(i)
Next == Good \/ Calm \/ LiarShare \/ \E i \in Correct : Stop(i) \/ Start(i)
Spec == Init /\ [][Next]_vars
\* Good steps only ever raise a number, so without a dead end the group reaches the last epoch
NeverStuck == calm /\ end < Last => ENABLED Good
\* A lost epoch was ordered by more than T correct members, which have it in their logs
StillThere == \A i \in Correct : \A e \in 1..end : e + Held <= open[i] => Cardinality({j \in Correct : done[j] >= e}) > T
\* No member makes units of an epoch before the one before it has ended
UnitsAfterEnd == \A i \in Correct : at[i] <= New
\* Nobody has an epoch open whose predecessor cannot be ordered yet
OpenInTime == \A i \in Correct : open[i] <= IF full THEN New + 1 ELSE New
\* Reached: opened before the end of the one before; a member that skips; a lost epoch
OpenAfterEnd == \A i \in Correct : open[i] <= New
SomeoneHalts == \A i \in Correct : done[i] + Held >= open[i]
NoneSkips == \A i \in Correct : at[i] <= done[i] + 1 \/ at[i] <= 1
\* Reached: a member may go into an epoch it has ordered already
NoneOrderedBefore == \A i \in up : \A x \in Lost(i) : ~(at[i] <= x /\ done[i] > x /\ x + 1 <= open[i] /\ Proven(i, x + 1))
Alike == Permutations(Correct)
=============================================================================
