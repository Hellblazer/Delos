------------------------------- MODULE Epochs -------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* Members go from epoch to epoch, holding two at most, and hand on the rounds of
\* each. A member may fall behind, and may stop and start again from its log. The
\* rounds of one epoch are the same for all, which LeaderVote is about.
EXTENDS Naturals, Sequences, FiniteSets, TLC
CONSTANTS Correct, Faulty, F, Last, Rounds, MaxCrashes,
          HoldLater,  \* rounds of the next epoch wait for the end of this one
          HaltOnGap   \* no round is handed on after an epoch that closed unordered
VARIABLES cur,     \* the newest epoch open
          n,       \* rounds ordered of each epoch
          dealt,   \* the epoch the member makes units of. All before have its dealing
          shares,  \* the members that said that they ordered all of an epoch
          at,      \* the epoch whose rounds are handed on
          halted, out, most,
          kept,    \* the rounds that the log is sure to have
          crashes
vars == <<cur, n, dealt, shares, at, halted, out, most, kept, crashes>>

Epoch == 0..Last
Quorum == Cardinality(Correct) + Cardinality(Faulty) - F
None == [e \in Epoch |-> 0]
Prefix(s, t) == Len(s) <= Len(t) /\ SubSeq(t, 1, Len(s)) = s
OfEpoch(e, from, to) == [i \in 1..(to - from) |-> <<e, from + i>>]
\* EpochOrder.release: the end of an epoch lets go what is held of the next
RECURSIVE Release(_, _, _, _)
Release(k, e, from, o) ==
    LET now == o \o OfEpoch(e, from, k[e])
    IN IF k[e] = Rounds /\ e < Last THEN Release(k, e + 1, 0, now) ELSE <<e, now>>

Init == /\ cur = [m \in Correct |-> 0] /\ n = [m \in Correct |-> None]
        /\ dealt = [m \in Correct |-> 0] /\ shares = [e \in Epoch |-> {}]
        /\ at = [m \in Correct |-> 0] /\ halted = [m \in Correct |-> FALSE]
        /\ out = [m \in Correct |-> <<>>] /\ most = <<>>
        /\ kept = [m \in Correct |-> None] /\ crashes = 0

Got(m, o) == /\ out' = [out EXCEPT ![m] = o]
             /\ most' = IF Len(o) > Len(most) THEN o ELSE most
\* What a member says is in its log, synced, before it leaves
Said(m) == kept' = IF crashes < MaxCrashes THEN [kept EXCEPT ![m] = n[m]] ELSE kept

\* The Extender orders the next round of an epoch that is held
Round(m, e) ==
    /\ e \in {cur[m], cur[m] - 1} /\ n[m][e] < Rounds
    /\ n' = [n EXCEPT ![m][e] = @ + 1]
    /\ IF halted[m] \/ e < at[m] THEN UNCHANGED <<at, out, most>>
       ELSE IF ~HoldLater THEN Got(m, Append(out[m], <<e, n'[m][e]>>)) /\ UNCHANGED at
       ELSE IF e > at[m] THEN UNCHANGED <<at, out, most>>
       ELSE LET r == Release(n'[m], e, n[m][e], out[m])
            IN Got(m, r[2]) /\ at' = [at EXCEPT ![m] = r[1]]
    /\ UNCHANGED <<cur, dealt, shares, halted, kept, crashes>>
Share(m) == /\ n[m][dealt[m]] = Rounds /\ m \notin shares[dealt[m]]
            /\ shares' = [shares EXCEPT ![dealt[m]] = @ \cup {m}]
            /\ Said(m)
            /\ UNCHANGED <<cur, n, dealt, at, halted, out, most, crashes>>

\* Ethereal.newEpoch, which drops the epoch before the last
Open(m, e) ==
    /\ cur' = [cur EXCEPT ![m] = e]
    /\ IF e >= 2 /\ at[m] <= e - 2 /\ ~halted[m]
       THEN IF HaltOnGap THEN halted' = [halted EXCEPT ![m] = TRUE] /\ UNCHANGED <<at, out, most>>
            ELSE LET r == Release(n[m], e - 1, 0, out[m])
                 IN Got(m, r[2]) /\ at' = [at EXCEPT ![m] = r[1]] /\ UNCHANGED halted
       ELSE UNCHANGED <<at, halted, out, most>>
\* The member deals once a quorum has said that it ordered its epoch, or
\* once the next epoch is open here and a dealing of it has been output
Deal(m) ==
    /\ dealt[m] < Last /\ \/ Cardinality(shares[dealt[m]] \cup Faulty) >= Quorum
                          \/ cur[m] > dealt[m]
    /\ dealt' = [dealt EXCEPT ![m] = @ + 1]
    /\ IF cur[m] = dealt[m] THEN Open(m, cur[m] + 1) ELSE UNCHANGED <<cur, at, halted, out, most>>
    /\ Said(m)
    /\ UNCHANGED <<n, shares, crashes>>
\* Ethereal.epochFor: more than f members have dealt the next epoch
Pulled(m) ==
    /\ cur[m] < Last /\ dealt[m] <= cur[m]
    /\ Cardinality({p \in Correct : dealt[p] > cur[m]} \cup Faulty) > F
    /\ Open(m, cur[m] + 1)
    /\ UNCHANGED <<n, dealt, shares, kept, crashes>>

\* Ethereal.restore opens the epochs in turn, each after all that is in the log
\* of those before. The epoch opened last may have left nothing in it.
Crash(m) ==
    /\ crashes < MaxCrashes /\ crashes' = crashes + 1
    /\ \E k \in [Epoch -> 0..Rounds], c \in {cur[m], cur[m] - 1} :
        /\ \A e \in Epoch : kept[m][e] <= k[e] /\ k[e] <= n[m][e]
        /\ c >= dealt[m] /\ \A e \in Epoch : e > c => k[e] = 0
        /\ LET r == Release(k, 0, 0, <<>>)
               gap == r[1] <= c - 2
           IN /\ out' = [out EXCEPT ![m] = r[2]]
              /\ at' = [at EXCEPT ![m] = r[1]]
              /\ halted' = [halted EXCEPT ![m] = gap]
        /\ n' = [n EXCEPT ![m] = k] /\ cur' = [cur EXCEPT ![m] = c]
        /\ kept' = IF crashes' < MaxCrashes THEN [kept EXCEPT ![m] = k]
                   ELSE [p \in Correct |-> None]
    /\ UNCHANGED <<dealt, shares, most>>

Next == \E m \in Correct : \/ Share(m) \/ Deal(m) \/ Pulled(m) \/ Crash(m)
                           \/ \E e \in Epoch : Round(m, e)
Spec == Init /\ [][Next]_vars
Alike == Permutations(Correct)

OneOrder == INSTANCE Order WITH Members <- Correct
Refines == OneOrder!Spec
Agree == \A m \in Correct : Prefix(out[m], most)
\* Expected to be violated: these states are reached
NeverHalted == \A m \in Correct : ~halted[m]
NeverHeld == \A m \in Correct : halted[m] \/ at[m] = Last \/ n[m][at[m] + 1] = 0
AllNeverDone == ~\A m \in Correct : Len(out[m]) = Rounds * (Last + 1)
=============================================================================
