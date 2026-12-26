----------------------------- MODULE LeaderVote -----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* The units above one candidate for leader vote on it, level by level, as
\* UnanimousVoter does. A member sees some of the units and decides from those.
\* No two units may lead to different decisions, and a member that has never seen
\* the candidate may pass over it only if nobody makes it the leader.
\* The coin of a unit comes from the values of its parents. A faulty member shows its
\* value to some only, so units of one level can have different coins. Any are tried.
EXTENDS Naturals, FiniteSets, TLC
CONSTANTS Members,
          Quorum,      \* parents a unit needs on the level below it. n - f
          Agreeing,    \* votes needed to take a vote over, and to decide. n - f
          FirstLevel,  \* a member looks for a leader once it has a unit this far up
          MaxLevel,    \* levels above the candidate that are looked at
          OldRule      \* TRUE: the rule before ADR-0021, in which the coin of a level also says
                       \* what can be decided on it, with coins from level 6 on
VARIABLES level,   \* above the level of the candidate
          below,   \* the units on the level below: vote, and whether they are above the candidate
          units,   \* the same for the units of this level
          found,   \* what has been decided by any unit
          absent   \* a member can be looking for a leader without having the candidate
vars == <<level, below, units, found, absent>>

Yes == "popular"
No == "unpopular"
Open == "undecided"
Votes == {Yes, No}
For(parents, v) == Cardinality({p \in parents : below[p].vote = v})
Agreed(parents) == {v \in Votes : For(parents, v) >= Agreeing}
\* The vote of a quorum of the parents, and of any parent
OfQuorum(parents) == IF Agreed(parents) = {} THEN Open ELSE CHOOSE v \in Agreed(parents) : TRUE
OfOne(parents, else) == IF \E v \in Votes : For(parents, v) > 0
                        THEN CHOOSE v \in Votes : For(parents, v) > 0 ELSE else

\* The table of ADR-0021, as <<vote, what is decided>>
InRounds(parents, coin) ==
    CASE level \in {2, 4}                 -> <<OfQuorum(parents), {}>>
      [] level \in {3, 5}                 -> <<OfOne(parents, Yes), Agreed(parents)>>
      [] level >= 6 /\ level % 3 = 0      -> <<OfQuorum(parents), {}>>
      [] level >= 6 /\ level % 3 = 1      -> <<OfOne(parents, Open), Agreed(parents)>>
      [] OTHER                            -> <<OfOne(parents, coin), {}>>

\* The rule before it. lower is the coin of the level below, as this unit sees it
OldCoins(d) == IF d <= 1 THEN {Open} ELSE IF d = 3 THEN {No} ELSE IF d <= 5 THEN {Yes} ELSE Votes
Before(parents, lower, coin) ==
    LET counted(p) == IF below[p].vote = Open THEN lower ELSE below[p].vote
        n(v) == Cardinality({p \in parents : counted(p) = v})
    IN <<IF \E v \in Votes : n(v) = Cardinality(parents)
         THEN counted(CHOOSE p \in parents : TRUE) ELSE Open,
         {v \in Votes : v = coin /\ n(v) >= Agreeing}>>

Coins(d) == IF OldRule THEN OldCoins(d) ELSE IF d >= 6 /\ d % 3 = 2 THEN Votes ELSE {Yes}

Init == /\ level = 1 /\ units = <<>> /\ found = {} /\ absent = FALSE
        /\ \E c \in Members, others \in SUBSET Members :
              /\ c \in others /\ Cardinality(others) >= Quorum
              /\ below = [p \in others |-> [vote |-> Open, has |-> p = c]]

\* A unit has its creator's unit of the level below among its parents
Make(m, parents, lower, coin) ==
    /\ m \in parents \ DOMAIN units /\ Cardinality(parents) >= Quorum
    /\ LET has == \E p \in parents : below[p].has
           result == IF level = 1 THEN <<IF has THEN Yes ELSE No, {}>>
                     ELSE IF OldRule THEN Before(parents, lower, coin)
                     ELSE InRounds(parents, coin)
       IN /\ units' = (m :> [vote |-> result[1], has |-> has]) @@ units
          /\ absent' = (absent \/ (level >= FirstLevel /\ ~has))
          /\ found' = found \cup result[2]
    /\ UNCHANGED <<level, below>>
Up == /\ level < MaxLevel /\ Cardinality(DOMAIN units) >= Quorum
      /\ level' = level + 1 /\ below' = units /\ units' = <<>>
      /\ UNCHANGED <<found, absent>>
Next == Up \/ \E m \in Members, q \in SUBSET DOMAIN below,
                 lower \in Coins(level - 1), coin \in Coins(level) : Make(m, q, lower, coin)
Spec == Init /\ [][Next]_vars
Alike == Permutations(Members)

OneDecision == found # Votes
NoneWithoutIt == ~(absent /\ Yes \in found)
\* Expected to be violated: these states are reached
NeverYes == Yes \notin found
NeverNo == No \notin found
=============================================================================
