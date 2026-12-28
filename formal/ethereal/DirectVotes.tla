----------------------------- MODULE DirectVotes -----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
(* The votes on the units x and y of one creator and height, as UnitVotes has them, for larger committees. A vote of a
   lying member may count at one member that cannot show it to the others. Votes of correct members reach all in the end;
   until then a member may act as if it had not heard of them. What is written is on disk at once (PushedVotes has the
   writes that are not), and a member may withhold its prevote as it does not vouch for the data. *)
EXTENDS Naturals, FiniteSets, TLC
CONSTANTS Correct, T, Units, NoUnit, MaxCrashes,
          Proofs,    \* TRUE: a vote is checked before it counts, so it can be shown to all. FALSE: one that comes from its
                     \* own member counts unchecked, so one of a liar may not be shown to anyone (ADR-0024)
          Withhold,  \* whether a member may withhold its prevote
          Vouches,   \* TRUE: each that withholds comes to vouch in the end
          Also,      \* a member that commits without a prevote at this height gives its prevote with the commit: "never",
                     \* or "clean": unless it has blacklisted the creator
          Before,    \* TRUE: any member may have blacklisted the creator before, for units at another height
          Own,       \* a correct member that makes x, and prevotes and commits it at once, or NoUnit
          OneOnly    \* TRUE: the creator is correct, and makes x only
VARIABLES held, stage, black, prevoted, committed, out,
          shownP, shownC,  \* how many votes of liars for each unit all can count
          crashes
vars == <<held, stage, black, prevoted, committed, out, shownP, shownC, crashes>>
N == Cardinality(Correct) + T
Quorum == N - T
X == CHOOSE u \in Units : TRUE
Made == IF OneOnly THEN {X} ELSE Units
OwnUnit == [m \in Correct |-> IF m = Own THEN X ELSE NoUnit]
Init == /\ held = OwnUnit /\ prevoted = OwnUnit /\ committed = OwnUnit
        /\ out = [m \in Correct |-> {}] /\ stage = [m \in Correct |-> IF m = Own THEN "committed" ELSE "none"]
        /\ black \in (IF Before THEN [Correct -> BOOLEAN] ELSE {[m \in Correct |-> FALSE]})
        /\ shownP = [u \in Units |-> 0] /\ shownC = [u \in Units |-> 0] /\ crashes = 0
P(u) == Cardinality({m \in Correct : prevoted[m] = u})
C(u) == Cardinality({m \in Correct : committed[m] = u})
Max(a, b) == IF a > b THEN a ELSE b
Show(shown, u, l) == shown' = IF Proofs THEN [shown EXCEPT ![u] = Max(@, l)] ELSE shown
\* l: how many liars' votes the member counts
HonestCommit(u, l) == C(u) + l > T
Take(m, u, votes) == /\ held[m] = NoUnit /\ ~black[m]
                     /\ held' = [held EXCEPT ![m] = u]
                     /\ stage' = [stage EXCEPT ![m] = IF votes THEN "prevoted" ELSE "proposed"]
                     /\ prevoted' = IF votes THEN [prevoted EXCEPT ![m] = u] ELSE prevoted
                     /\ UNCHANGED <<black, committed, out, shownP, shownC, crashes>>
Vouch(m) == /\ stage[m] = "proposed" /\ ~black[m] /\ prevoted[m] = NoUnit
            /\ stage' = [stage EXCEPT ![m] = "prevoted"] /\ prevoted' = [prevoted EXCEPT ![m] = held[m]]
            /\ UNCHANGED <<held, black, committed, out, shownP, shownC, crashes>>
\* A second unit. The member drops the one that it holds for one that a correct member has committed
Second(m, u, l) == /\ held[m] # u /\ (held[m] # NoUnit \/ black[m])
                   /\ black' = [black EXCEPT ![m] = TRUE]
                   /\ IF HonestCommit(u, l) /\ (held[m] = NoUnit \/ stage[m] \in {"proposed", "prevoted"})
                      THEN /\ held' = [held EXCEPT ![m] = u] /\ stage' = [stage EXCEPT ![m] = "proposed"]
                           /\ Show(shownC, u, l)
                      ELSE UNCHANGED <<held, stage, shownC>>
                   /\ UNCHANGED <<prevoted, committed, out, shownP, crashes>>
Commit(m, l) == /\ stage[m] \in {"proposed", "prevoted"}
                /\ LET u == held[m] IN
                   /\ committed' = [committed EXCEPT ![m] = u]
                   /\ \/ P(u) + l >= Quorum /\ Show(shownP, u, l) /\ UNCHANGED shownC
                      \/ HonestCommit(u, l) /\ Show(shownC, u, l) /\ UNCHANGED shownP
                /\ stage' = [stage EXCEPT ![m] = "committed"]
                /\ prevoted' = IF prevoted[m] = NoUnit /\ Also = "clean" /\ ~black[m] THEN [prevoted EXCEPT ![m] = held[m]]
                                ELSE prevoted
                /\ UNCHANGED <<held, black, out, crashes>>
Output(m, l) == /\ stage[m] = "committed" /\ C(held[m]) + l >= Quorum /\ Show(shownC, held[m], l)
                /\ stage' = [stage EXCEPT ![m] = "output"] /\ out' = [out EXCEPT ![m] = @ \cup {held[m]}]
                /\ UNCHANGED <<held, black, prevoted, committed, shownP, crashes>>
\* It forgets the votes of others, and a unit for which it has no vote of its own
Crash(m) == /\ crashes < MaxCrashes /\ crashes' = crashes + 1
            /\ LET s == IF out[m] # {} THEN <<held[m], "output">> ELSE IF committed[m] # NoUnit THEN <<committed[m], "committed">>
                        ELSE IF prevoted[m] # NoUnit THEN <<prevoted[m], "prevoted">> ELSE <<NoUnit, "none">>
               IN held' = [held EXCEPT ![m] = s[1]] /\ stage' = [stage EXCEPT ![m] = s[2]]
            /\ UNCHANGED <<black, prevoted, committed, out, shownP, shownC>>
Liars == 0..T
Next == \E m \in Correct :
    \/ Vouch(m) \/ Crash(m)
    \/ \E u \in Made : \/ \E votes \in (IF Withhold THEN BOOLEAN ELSE {TRUE}) : Take(m, u, votes)
                       \/ \E l \in Liars : Second(m, u, l)
    \/ \E l \in Liars : Commit(m, l) \/ Output(m, l)
\* No step is left that a correct member takes without a vote that a liar may keep back. A unit is given by who holds it.
\* No step can be undone but by a crash, so each behaviour comes to such a state
AtRest == \A m \in Correct :
    /\ \A u \in Made : (\E p \in Correct : held[p] = u) =>
         /\ ~ENABLED Take(m, u, TRUE) /\ ~ENABLED <<Second(m, u, shownC[u])>>_vars
    /\ held[m] # NoUnit => /\ ~(stage[m] \in {"proposed", "prevoted"} /\ (P(held[m]) + shownP[held[m]] >= Quorum
                                                                         \/ HonestCommit(held[m], shownC[held[m]])))
                           /\ ~(stage[m] = "committed" /\ C(held[m]) + shownC[held[m]] >= Quorum)
    /\ Vouches => ~ENABLED Vouch(m)
OneUnit == \A m, p \in Correct : \A u \in out[m], w \in out[p] : u = w
OneCommit == \A m, p \in Correct : committed[m] # NoUnit /\ committed[p] # NoUnit => committed[m] = committed[p]
\* What one has output all output
AllAtRest == AtRest => \A u \in Units : (\E m \in Correct : u \in out[m]) => \A p \in Correct : u \in out[p]
\* The unit of a correct creator that all come to vouch for
Comes == AtRest /\ (\E m \in Correct : held[m] = X) => \A p \in Correct : X \in out[p]
\* Expected to be violated
NeverAtRest == ~(AtRest /\ \E m \in Correct : out[m] # {} /\ black[m])
Alike == Permutations(Correct) \cup Permutations(Units)
AlikeOwn == Permutations(Correct \ {Own})
=============================================================================
