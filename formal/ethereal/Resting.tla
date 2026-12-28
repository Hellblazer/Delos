------------------------------ MODULE Resting ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
(* May a member wait with its next unit while there is nothing to order? Levels 1 .. L-1 of an epoch take writes, and a
   write is ordered at a member that has a unit D levels above it. A member that has ordered level L puts its share of
   the end in its next unit above L (Creator.getData). With the shares of a quorum, or the first unit of anyone in the
   next epoch, it opens the next (Creator.update). The first unit of an epoch is taken once t+1 members have dealt theirs
   (Ethereal.epochFor). A member that has left an epoch goes on voting on its units and taking them. A write may miss the
   order of its epoch; its member then submits it again (Ethereal.whenLost). Rule says when a member that could make a
   unit does so (Creator.mayRest). *)
EXTENDS Integers, FiniteSets, TLC
CONSTANTS Correct, Liars, T, D, L, Max, Epochs, Writes, Losses, Ticks, LiarUnits, LiarLater, Rule
All == Correct \cup Liars
Q == Cardinality(All) - T
E == 0 .. Epochs
VARIABLES ep,    \* the epoch a correct member makes units of
          lvl,   \* lvl[c][e]: the level of the last unit of c in e, -1 for none
          out,   \* out[i][e][c]: up to which level i has the units of c in e
          shr,   \* shr[c][e]: the level of the unit with the share of c, 0 for none
          dat,   \* <<c, e, l, lost>>: the units with a write
          pend, left, losses, ticks
vars == <<ep, lvl, out, shr, dat, pend, left, losses, ticks>>
Init == /\ ep = [i \in Correct |-> 0]
        /\ lvl = [c \in All |-> [e \in E |-> IF e = 0 THEN 0 ELSE -1]]
        /\ out = [i \in Correct |-> [e \in E |-> [c \in All |-> IF e = 0 THEN 0 ELSE -1]]]
        /\ shr = [c \in All |-> [e \in E |-> 0]]
        /\ dat = {} /\ pend = [i \in Correct |-> FALSE]
        /\ left = Writes /\ losses = Losses /\ ticks = Ticks
Reached(i, e, l) == \E c \in All : out[i][e][c] >= l + D
Ended(i, e) == Reached(i, e, L)
Has(i, u) == u[3] <= out[i][u[2]][u[1]]
Unordered(i) == \E u \in dat : u[2] = ep[i] /\ Has(i, u) /\ (u[4] \/ ~Reached(i, u[2], u[3]))
Higher(i) == {c \in All : out[i][ep[i]][c] > lvl[i][ep[i]]}
Wants(i) == CASE Rule = "own" -> pend[i]
              [] Rule = "seen" -> pend[i] \/ Unordered(i)
              [] Rule = "many" -> pend[i] \/ Unordered(i) \/ Cardinality(Higher(i)) > T
              [] Rule = "follow" -> pend[i] \/ Unordered(i) \/ Higher(i) # {}
MayLeave(i) == LET e == ep[i] IN
               /\ e < Epochs
               /\ \/ Cardinality({c \in All : shr[c][e] > 0 /\ shr[c][e] <= out[i][e][c]}) >= Q
                  \/ \E c \in All : out[i][e + 1][c] >= 0
Able(i) == LET e == ep[i] IN
           /\ lvl[i][e] < Max /\ ~MayLeave(i)
           /\ Cardinality({c \in All : out[i][e][c] >= lvl[i][e]}) >= Q
Submit(i) == /\ left > 0 /\ ~pend[i]
             /\ pend' = [pend EXCEPT ![i] = TRUE] /\ left' = left - 1
             /\ UNCHANGED <<ep, lvl, out, shr, dat, losses, ticks>>
Unit(i) == LET e == ep[i]
               l == lvl[i][e] + 1 IN
           /\ Able(i)
           /\ lvl' = [lvl EXCEPT ![i][e] = l]
           /\ out' = [out EXCEPT ![i][e][i] = l]
           /\ shr' = IF l > L /\ shr[i][e] = 0 /\ Ended(i, e) THEN [shr EXCEPT ![i][e] = l] ELSE shr
           /\ IF pend[i] /\ l < L
              THEN /\ pend' = [pend EXCEPT ![i] = FALSE]
                   /\ \E x \in BOOLEAN : /\ x => losses > 0
                                         /\ losses' = IF x THEN losses - 1 ELSE losses
                                         /\ dat' = dat \cup {<<i, e, l, x>>}
              ELSE UNCHANGED <<pend, losses, dat>>
           /\ UNCHANGED <<ep, left>>
Make(i) == Wants(i) /\ Unit(i) /\ UNCHANGED ticks
\* The slowest pace: a unit though there is nothing to do
Tick(i) == ~Wants(i) /\ ticks > 0 /\ Unit(i) /\ ticks' = ticks - 1
Leave(i) == /\ MayLeave(i)
            /\ ep' = [ep EXCEPT ![i] = @ + 1]
            /\ lvl' = [lvl EXCEPT ![i][ep[i] + 1] = 0]
            /\ out' = [out EXCEPT ![i][ep[i] + 1][i] = 0]
            /\ UNCHANGED <<shr, dat, pend, left, losses, ticks>>
\* A write that missed the order of an epoch its member has left and ordered to the end
Again(i) == \E u \in dat : /\ u[1] = i /\ u[4] /\ ep[i] > u[2] /\ Ended(i, u[2]) /\ ~pend[i]
                           /\ pend' = [pend EXCEPT ![i] = TRUE] /\ dat' = dat \ {u}
                           /\ UNCHANGED <<ep, lvl, out, shr, left, losses, ticks>>
LiarMakes(c) == \E e \in E : /\ lvl[c][e] + 1 < (IF e = 0 THEN LiarUnits ELSE LiarLater)
                             /\ \/ lvl[c][e] = -1
                                \/ Cardinality({x \in All : lvl[x][e] >= lvl[c][e]}) >= Q
                             /\ lvl' = [lvl EXCEPT ![c][e] = @ + 1]
                             /\ \E s \in BOOLEAN : /\ s => lvl[c][e] >= L /\ shr[c][e] = 0
                                                   /\ shr' = IF s THEN [shr EXCEPT ![c][e] = lvl[c][e] + 1] ELSE shr
                             /\ UNCHANGED <<ep, out, dat, pend, left, losses, ticks>>
Open(i, e) == e <= ep[i] \/ (e = ep[i] + 1 /\ Cardinality({c \in All : lvl[c][e] >= 0}) > T)
\* One that has left e follows the units it has (Adder.follow): the level t+1 members have reached
Round(i, e, l) == Open(i, e) /\ (\/ l - 1 <= lvl[i][e]
                                 \/ ep[i] > e /\ Cardinality({c \in All : out[i][e][c] >= l - 1}) > T)
Can(i, e, c) == LET l == out[i][e][c] + 1 IN
                /\ i # c /\ l <= lvl[c][e] /\ Round(i, e, l)
                /\ l > 0 => Cardinality({x \in All : out[i][e][x] >= l - 1}) >= Q
Voters(e, l) == {x \in Correct : Round(x, e, l)}
Sure(i, e, c) == LET l == out[i][e][c] + 1 IN
                 \/ c \in Correct /\ Cardinality(Voters(e, l)) >= Q
                 \/ \E j \in Correct \ {c} : out[j][e][c] >= l
Take(i, e, c) == out' = [out EXCEPT ![i][e][c] = @ + 1] /\ UNCHANGED <<ep, lvl, shr, dat, pend, left, losses, ticks>>
Get(i, e, c) == Can(i, e, c) /\ Sure(i, e, c) /\ Take(i, e, c)
MayGet(i, e, c) == /\ Can(i, e, c) /\ ~Sure(i, e, c)
                   /\ Cardinality(Voters(e, out[i][e][c] + 1)) + Cardinality(Liars) >= Q /\ Take(i, e, c)
Next == \/ \E i \in Correct : \/ Submit(i) \/ Make(i) \/ Tick(i) \/ Leave(i) \/ Again(i)
                              \/ \E e \in E, c \in All : Get(i, e, c) \/ MayGet(i, e, c)
        \/ \E c \in Liars : LiarMakes(c)
Spec == /\ Init /\ [][Next]_vars
        /\ \A i \in Correct : /\ WF_vars(Make(i)) /\ WF_vars(Leave(i)) /\ WF_vars(Again(i))
                              /\ \A e \in E, c \in All : WF_vars(Get(i, e, c))
\* the bounds of the model are not what stops the members
Free == \A i \in Correct : lvl[i][ep[i]] < Max /\ ep[i] < Epochs
Done == /\ \A i \in Correct : ~pend[i]
        /\ \A u \in dat : ~u[4] /\ \A i \in Correct : Has(i, u) /\ Reached(i, u[2], u[3])
\* Every step raises something that is bounded, so each run comes to an end, and by fairness only where none of these steps
\* is possible. With Free, NoStop says that each run ends with every write ordered, and needs no check of whole runs
Still == \A i \in Correct : /\ ~(Able(i) /\ Wants(i)) /\ ~MayLeave(i)
                            /\ ~\E u \in dat : u[1] = i /\ u[4] /\ ep[i] > u[2] /\ Ended(i, u[2]) /\ ~pend[i]
                            /\ \A e \in E, c \in All : ~(Can(i, e, c) /\ Sure(i, e, c))
NoStop == Still => Done
Alike == Permutations(Correct)
\* For a control: an epoch does end
NoneLeaves == \A i \in Correct : ep[i] = 0
=============================================================================
