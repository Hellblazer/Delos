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
EXTENDS Naturals, FiniteSets, TLC
CONSTANTS Members,
          Quorum,      \* parents a unit needs on the level below it. n - f
          Agreeing,    \* votes needed to decide. n - f
          FirstLevel,  \* a member looks for a leader once it has a unit this far up
          MaxLevel     \* levels above the candidate that are looked at
VARIABLES level,   \* above the level of the candidate
          below,   \* the units on the level below: vote, and whether they are above the candidate
          units,   \* the same for the units of this level
          found,   \* what has been decided by any unit
          absent   \* a member can be looking for a leader without having the candidate
vars == <<level, below, units, found, absent>>

Yes == "popular"
No == "unpopular"
Open == "undecided"
\* UnanimousVoter.commonVote
Common(d) == IF d <= 1 THEN Open ELSE IF d = 3 THEN No
             ELSE IF d <= 10 \/ d % 2 = 1 THEN Yes ELSE No
Counted(p) == IF below[p].vote = Open THEN Common(level - 1) ELSE below[p].vote
Vote(parents) == IF \E v \in {Yes, No} : \A p \in parents : Counted(p) = v
                 THEN Counted(CHOOSE p \in parents : TRUE) ELSE Open
\* What a unit with these parents decides, for a member that has it
Decides(parents) ==
    {v \in {Yes, No} : /\ level > 1 /\ v = Common(level)
                       /\ Cardinality({p \in parents : Counted(p) = v}) >= Agreeing}

Init == /\ level = 1 /\ units = <<>> /\ found = {} /\ absent = FALSE
        /\ \E c \in Members, others \in SUBSET Members :
              /\ c \in others /\ Cardinality(others) >= Quorum
              /\ below = [p \in others |-> [vote |-> Open, has |-> p = c]]

\* A unit has its creator's unit of the level below among its parents
Make(m, parents) ==
    /\ m \in parents \ DOMAIN units /\ Cardinality(parents) >= Quorum
    /\ LET has == \E p \in parents : below[p].has
           vote == IF level = 1 THEN (IF has THEN Yes ELSE No) ELSE Vote(parents)
       IN /\ units' = (m :> [vote |-> vote, has |-> has]) @@ units
          /\ absent' = (absent \/ (level >= FirstLevel /\ ~has))
    /\ found' = found \cup Decides(parents)
    /\ UNCHANGED <<level, below>>
Up == /\ level < MaxLevel /\ Cardinality(DOMAIN units) >= Quorum
      /\ level' = level + 1 /\ below' = units /\ units' = <<>>
      /\ UNCHANGED <<found, absent>>
Next == Up \/ \E m \in Members, q \in SUBSET DOMAIN below : Make(m, q)
Spec == Init /\ [][Next]_vars
Alike == Permutations(Members)

OneDecision == found # {Yes, No}
NoneWithoutIt == ~(absent /\ Yes \in found)
\* Expected to be violated: these states are reached
NeverYes == Yes \notin found
NeverNo == No \notin found
=============================================================================
