----------------------------- MODULE Delegation -----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* A delegated identifier. Its controller sends an inception and later a rotation. A thief has
\* its next keys and signs another rotation for the same place, and an outsider makes an
\* identifier that names the same delegator. The delegator seals events in its own log, which
\* the replicas get in order. The events themselves come in any order.
EXTENDS Naturals, Sequences, FiniteSets
CONSTANTS Replicas,
          Sealed,      \* an event is accepted only with its seal
          Waits,       \* one whose seal is not known yet is kept. Otherwise it is dropped for good
          Supersedes,  \* a rotation takes the place of one that was sealed earlier
          Tricked      \* the delegator can seal the thief's rotation
VARIABLES seals,       \* in the delegator's log, in order
          known,       \* how many of them each replica has
          sent, came,  \* events not yet delivered to a replica, and those it keeps
          log, false   \* the identifier in each replica, and whether it took the outsider's
vars == <<seals, known, sent, came, log, false>>
Events == {"inception", "own", "stolen", "outsider"}
Rotations == {"own", "stolen"}
At(e) == IF \E i \in 1..Len(seals) : seals[i] = e THEN CHOOSE i \in 1..Len(seals) : seals[i] = e ELSE 0
Init == /\ seals = <<>> /\ known = [r \in Replicas |-> 0] /\ sent = [r \in Replicas |-> Events]
        /\ came = [r \in Replicas |-> {}] /\ log = [r \in Replicas |-> <<>>] /\ false = [r \in Replicas |-> FALSE]
\* The controller asks again if the thief's was sealed first. A thief's is not sealed after it
Seal(e) == /\ At(e) = 0 /\ e # "outsider"
           /\ e \in Rotations => At("inception") # 0
           /\ e = "stolen" => Tricked /\ At("own") = 0
           /\ seals' = Append(seals, e) /\ UNCHANGED <<known, sent, came, log, false>>
Learn(r) == /\ known[r] < Len(seals) /\ known' = [known EXCEPT ![r] = @ + 1]
            /\ UNCHANGED <<seals, sent, came, log, false>>
SealKnown(r, e) == At(e) # 0 /\ At(e) <= known[r]
Come(r, e) == /\ e \in sent[r] /\ sent' = [sent EXCEPT ![r] = @ \ {e}]
              /\ came' = IF Waits \/ ~Sealed \/ SealKnown(r, e) THEN [came EXCEPT ![r] = @ \cup {e}] ELSE came
              /\ UNCHANGED <<seals, known, log, false>>
Fits(r, e) == \/ e = "inception" /\ log[r] = <<>>
              \/ e \in Rotations /\ Len(log[r]) = 1
              \/ /\ e \in Rotations /\ Len(log[r]) = 2 /\ Supersedes /\ Sealed
                 /\ log[r][2] # e /\ At(e) > At(log[r][2])
Accept(r, e) == /\ e \in came[r] /\ (Sealed => SealKnown(r, e))
                /\ \/ /\ e = "outsider" /\ ~false[r] /\ false' = [false EXCEPT ![r] = TRUE] /\ UNCHANGED log
                   \/ Fits(r, e) /\ log' = [log EXCEPT ![r] = <<"inception">> \o (IF e = "inception" THEN <<>> ELSE <<e>>)]
                                 /\ UNCHANGED false
                /\ UNCHANGED <<seals, known, sent, came>>
Next == \/ \E e \in Events : Seal(e) \/ \E r \in Replicas : Come(r, e) \/ Accept(r, e)
        \/ \E r \in Replicas : Learn(r)
Spec == /\ Init /\ [][Next]_vars /\ WF_vars(Seal("inception")) /\ WF_vars(Seal("own"))
        /\ \A r \in Replicas : WF_vars(Learn(r)) /\ \A e \in Events : WF_vars(Come(r, e)) /\ WF_vars(Accept(r, e))
NoOutsider == \A r \in Replicas : ~false[r]
\* Every replica ends with the keys of the controller
OwnInTheEnd == \A r \in Replicas : <>[](log[r] = <<"inception", "own">>)
\* The thief has the identifier nowhere, not even for a while
NeverStolen == \A r \in Replicas : log[r] # <<"inception", "stolen">>
=============================================================================
