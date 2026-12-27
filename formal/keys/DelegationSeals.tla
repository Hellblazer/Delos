-------------------------- MODULE DelegationSeals --------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* Delegation with the repair, where the delegator's current key is stolen too. That thief
\* signs one interaction with a seal for a false event. Replicas that take it refuse the
\* delegator's own interaction there, until its rotation comes with the interactions before
\* it and takes the place of the false one. The seal is then gone. What of the event?
EXTENDS Naturals, Sequences, FiniteSets
CONSTANTS Replicas,
          Rechecks,   \* a delegated event counts only while its seal is in the delegator's log
          Replaces,   \* a sealed rotation takes the place of one whose seal is gone, or is earlier
          Twice,      \* the thief seals two false rotations in a row, "stolen" and "stolen2"
          Back        \* a rotation whose seal is gone gives way also if it is not the latest
VARIABLES chain,      \* the delegator's events: seals, and one rotation "R"
          false,      \* the thief's interaction: after how many of these, and what it seals. <<>> if none
          dlog,       \* the delegator's log at each replica: how much of the chain, and TRUE if then the false one
          log, other  \* the delegate's log at each replica, and whether it has taken the outsider's identifier
vars == <<chain, false, dlog, log, other>>
Seals == {"inception", "own"}
In(e, s) == \E i \in 1..Len(s) : s[i] = e
Init == /\ chain = <<>> /\ false = <<>> /\ dlog = [r \in Replicas |-> <<0, FALSE>>]
        /\ log = [r \in Replicas |-> <<>>] /\ other = [r \in Replicas |-> FALSE]
Seal(e) == /\ ~In(e, chain) /\ (e = "own" => In("inception", chain)) /\ chain' = Append(chain, e)
           /\ UNCHANGED <<false, dlog, log, other>>
Rotate == /\ ~In("R", chain) /\ chain' = Append(chain, "R") /\ UNCHANGED <<false, dlog, log, other>>
\* With the key from before the rotation, after any event signed with it
Forge(e) == /\ false = <<>>
            /\ \E n \in 0..Len(chain) : ~In("R", SubSeq(chain, 1, n)) /\ false' = <<n, e>>
            /\ UNCHANGED <<chain, dlog, log, other>>
Learn(r) == /\ \/ ~dlog[r][2] /\ dlog[r][1] < Len(chain) /\ dlog' = [dlog EXCEPT ![r] = <<@[1] + 1, FALSE>>]
               \/ ~dlog[r][2] /\ false # <<>> /\ dlog[r][1] = false[1] /\ dlog' = [dlog EXCEPT ![r] = <<@[1], TRUE>>]
               \/ /\ dlog[r][2]
                  /\ \E n \in 1..Len(chain) : chain[n] = "R" /\ dlog' = [dlog EXCEPT ![r] = <<n, FALSE>>]
            /\ UNCHANGED <<chain, false, log, other>>
\* The place of the seal in the delegator's log at the replica, 0 if it is not there
Place(r, e) == IF In(e, SubSeq(chain, 1, dlog[r][1])) THEN CHOOSE i \in 1..dlog[r][1] : chain[i] = e
               ELSE IF dlog[r][2] /\ (false[2] = e \/ (Twice /\ <<false[2], e>> = <<"stolen", "stolen2">>))
                    THEN dlog[r][1] + 1 ELSE 0
Rotations == {"own", "stolen"}
Accept(r, e) ==
  /\ Place(r, e) # 0
  /\ \/ e = "outsider" /\ ~other[r] /\ other' = [other EXCEPT ![r] = TRUE] /\ UNCHANGED log
     \/ /\ \/ e = "inception" /\ log[r] = <<>>
           \/ e \in Rotations /\ Len(log[r]) = 1
           \/ e \in Rotations /\ Len(log[r]) = 2 /\ Replaces /\ log[r][2] # e /\ Place(r, e) > Place(r, log[r][2])
           \/ e = "own" /\ Len(log[r]) = 3 /\ Replaces /\ Back /\ Place(r, log[r][2]) = 0
           \/ e = "stolen2" /\ log[r] = <<"inception", "stolen">>
        /\ log' = [log EXCEPT ![r] = IF e = "inception" THEN <<e>> ELSE IF e = "stolen2" THEN Append(@, e)
                                     ELSE <<"inception", e>>] /\ UNCHANGED other
  /\ UNCHANGED <<chain, false, dlog>>
Events == {"inception", "own", "stolen", "stolen2", "outsider"}
Next == \/ (\E e \in Seals : Seal(e)) \/ Rotate \/ (\E e \in {"stolen", "outsider"} : Forge(e))
        \/ \E r \in Replicas : Learn(r) \/ \E e \in Events : Accept(r, e)
Spec == /\ Init /\ [][Next]_vars /\ WF_vars(Rotate) /\ \A e \in Seals : WF_vars(Seal(e))
        /\ \A r \in Replicas : WF_vars(Learn(r)) /\ \A e \in Events : WF_vars(Accept(r, e))
\* What a replica tells others
Counts(r, e) == ~Rechecks \/ Place(r, e) # 0
Told(r) == IF Len(log[r]) >= 2 /\ ~Counts(r, log[r][2]) THEN SubSeq(log[r], 1, 1) ELSE log[r]
OwnInTheEnd == \A r \in Replicas : <>[](Told(r) = <<"inception", "own">>)
OutsiderGone == \A r \in Replicas : <>[](~(other[r] /\ Counts(r, "outsider")))
\* Once the replica has the delegator's rotation, nothing that was sealed falsely counts
CleanAfter == \A r \in Replicas : In("R", SubSeq(chain, 1, dlog[r][1])) =>
                 ~(other[r] /\ Counts(r, "outsider")) /\ ~In("stolen", Told(r))
\* Expected to be violated
NeverFooled == \A r \in Replicas : ~other[r] /\ ~In("stolen", log[r])
=============================================================================
