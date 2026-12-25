------------------------------ MODULE Checkpoints ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* A view begins with a checkpoint of the state after the block that began the view. Each
\* member of the committee makes it by itself, and signs it. It can be slower than the
\* others, who then go on, and it can be killed or lose power and start again. Does it sign
\* only that checkpoint, and one only?
\*
\* A checkpoint is <<blocks after the one that began the view, bytes>>.
EXTENDS Naturals, Sequences, FiniteSets
CONSTANTS Members,        \* those that follow the protocol
          Faulty,         \* so many others, who sign anything, or nothing
          Majority, Crashes,
          Differs,        \* a state that is rebuilt can give a checkpoint of other bytes
          LooksAgain,     \* once it has made one, it looks whether it has the block by now
          Notes,          \* it notes the checkpoint it made, and uses that after a restart
          Refuses         \* it signs no other than it has signed before
VARIABLES at,             \* blocks each has after the one that began the view
          bytes,          \* of a checkpoint that it makes
          phase, value,   \* what it does, and the checkpoint it does that with
          log, synced,    \* its log, and how much of it is on disk
          sent,           \* signatures of Members
          block,          \* the checkpoint block of the chain, or None
          crashes
vars == <<at, bytes, phase, value, log, synced, sent, block, crashes>>
None == <<>>
Init == /\ at = [m \in Members |-> 0] /\ bytes = [m \in Members |-> 0]
        /\ phase = [m \in Members |-> "begin"] /\ value = [m \in Members |-> None]
        /\ log = [m \in Members |-> <<>>] /\ synced = [m \in Members |-> 0]
        /\ sent = {} /\ block = None /\ crashes = 0
Logged(m, kind) == {log[m][i][2] : i \in {j \in 1..Len(log[m]) : log[m][j][1] = kind}}
Go(m, p, v) == phase' = [phase EXCEPT ![m] = p] /\ value' = [value EXCEPT ![m] = v]
Look(m) == /\ phase[m] = "begin"
           /\ IF at[m] > 0 THEN Go(m, "chosen", block) ELSE Go(m, "make", None)
           /\ UNCHANGED <<at, bytes, log, synced, sent, block, crashes>>
\* No block is taken while it makes one
Make(m) == /\ phase[m] = "make" /\ Go(m, "made", <<at[m], bytes[m]>>)
           /\ UNCHANGED <<at, bytes, log, synced, sent, block, crashes>>
Choose(m) == /\ phase[m] = "made"
             /\ IF LooksAgain /\ at[m] > 0 THEN Go(m, "chosen", block) /\ UNCHANGED log
                ELSE IF Notes /\ Logged(m, "made") # {}
                     THEN Go(m, "chosen", CHOOSE v \in Logged(m, "made") : TRUE) /\ UNCHANGED log
                     ELSE /\ Go(m, "chosen", value[m])
                          /\ log' = [log EXCEPT ![m] = Append(@, <<"made", value[m]>>)]
             /\ UNCHANGED <<at, bytes, synced, sent, block, crashes>>
Sign(m) == /\ phase[m] = "chosen"
           /\ IF Refuses /\ Logged(m, "signed") \ {value[m]} # {}
              THEN Go(m, "refused", value[m]) /\ UNCHANGED log
              ELSE /\ Go(m, "signed", value[m])
                   /\ log' = [log EXCEPT ![m] = Append(@, <<"signed", value[m]>>)]
           /\ UNCHANGED <<at, bytes, synced, sent, block, crashes>>
Send(m) == /\ phase[m] = "signed" /\ Go(m, "sent", value[m])
           /\ synced' = [synced EXCEPT ![m] = Len(log[m])] /\ sent' = sent \cup {<<m, value[m]>>}
           /\ UNCHANGED <<at, bytes, log, block, crashes>>
Certified(v, others) == Cardinality({m \in Members : <<m, v>> \in sent}) + others >= Majority
Certify(others) ==
           /\ block = None
           /\ \E v \in {s[2] : s \in sent} : v[1] = 0 /\ Certified(v, others) /\ block' = v
           /\ UNCHANGED <<at, bytes, phase, value, log, synced, sent, crashes>>
\* It takes the checkpoint block, and the one after that
Take(m) == /\ block # None /\ at[m] < 2 /\ at' = [at EXCEPT ![m] = @ + 1]
           /\ UNCHANGED <<bytes, phase, value, log, synced, sent, block, crashes>>
Crash(m) == /\ crashes < Crashes /\ crashes' = crashes + 1 /\ Go(m, "begin", None)
            /\ \E n \in synced[m]..Len(log[m]) : /\ log' = [log EXCEPT ![m] = SubSeq(@, 1, n)]
                                                /\ synced' = [synced EXCEPT ![m] = n]
            /\ \E b \in (IF Differs THEN {0, 1} ELSE {0}) : bytes' = [bytes EXCEPT ![m] = b]
            /\ UNCHANGED <<at, sent, block>>
Step(m) == Look(m) \/ Make(m) \/ Choose(m) \/ Sign(m) \/ Send(m) \/ Take(m)
Next == Certify(Faulty) \/ \E m \in Members : Step(m) \/ Crash(m)
\* It does not wait for the others to sign
Spec == Init /\ [][Next]_vars /\ WF_vars(Certify(0)) /\ \A m \in Members : WF_vars(Step(m))
Signed(m) == {s[2] : s \in {t \in sent : t[1] = m}}
\* Of the state after the block that began the view
RightState == \A s \in sent : s[2][1] = 0
SignsOne == \A m \in Members : Cardinality(Signed(m)) <= 1
\* No two can be the checkpoint block
OneBlock == Cardinality({v \in {s[2] : s \in sent} : Certified(v, Faulty)}) <= 1
\* It is not kept from signing by what it signed before
NotRefused == \A m \in Members : phase[m] # "refused"
AllHaveIt == <>(\A m \in Members : at[m] > 0)
\* Expected to be violated
NeverGoneOn == \A m \in Members : ~(phase[m] = "made" /\ at[m] > 0)
NeverNoted == [][\A m \in Members : phase[m] = "made" /\ phase'[m] = "chosen" => value'[m] = value[m]]_vars
=============================================================================
