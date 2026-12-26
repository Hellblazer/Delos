------------------------------ MODULE Retry ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* A client submits one write, and submits it again when an attempt is cancelled by a change
\* of view or times out. Each attempt is a transaction of its own, and one that was given up
\* can still be ordered. How often is the write applied, and is the client told the truth?
EXTENDS Naturals, FiniteSets
CONSTANTS Attempts, Blocks,
          Within,         \* an attempt is ordered or given up within so many blocks, or never
          Retention,      \* a key is kept for so many blocks
          Keyed,          \* each attempt has the key of the write
          Copies          \* a faulty member submits an old attempt again, at any time
VARIABLES height, at,     \* the last block, and the one at which each attempt was submitted
          open,           \* attempts that can still be ordered
          waiting,        \* the attempt the client waits for, or 0
          recorded,       \* the block that has the key, or 0
          applied, told   \* how often, and "", "applied" or "unknown"
vars == <<height, at, open, waiting, recorded, applied, told>>
Tries == 1..Attempts
Made == {a \in Tries : at[a] < Blocks + 1}
Init == /\ height = 1 /\ at = [a \in Tries |-> Blocks + 1] /\ open = {} /\ waiting = 0
        /\ recorded = 0 /\ applied = 0 /\ told = ""
\* The first attempt, and another one as soon as one is given up
Submit == /\ told = "" /\ waiting = 0 /\ Cardinality(Made) < Attempts /\ height < Blocks
          /\ waiting' = Cardinality(Made) + 1 /\ at' = [at EXCEPT ![waiting'] = height]
          /\ open' = open \cup {waiting'} /\ UNCHANGED <<height, recorded, applied, told>>
Submits == told = "" /\ waiting = 0 /\ Made # {}
\* A change of view, or the time is up
GiveUp == /\ waiting # 0 /\ waiting' = 0
          /\ told' = IF waiting = Attempts THEN "unknown" ELSE told
          /\ UNCHANGED <<height, at, open, recorded, applied>>
Drop == /\ \E a \in open : open' = open \ {a}
        /\ UNCHANGED <<height, at, waiting, recorded, applied, told>>
Timely == \A a \in (open \cup {waiting}) \ {0} : height + 1 <= at[a] + Within
\* The key is forgotten when the block begins, if it is too old. A client that lags behind
\* the chain does not see its transaction in the block yet, and may give it up
Block(t) == /\ height < Blocks /\ height' = height + 1 /\ ~Submits
            /\ Timely
            /\ LET kept == IF recorded # 0 /\ recorded + Retention < height' THEN 0 ELSE recorded
                   new  == t # 0 /\ (~Keyed \/ kept = 0)
               IN /\ applied' = IF new THEN applied + 1 ELSE applied
                  /\ recorded' = IF new THEN height' ELSE kept
            /\ \/ t # 0 /\ t = waiting /\ waiting' = 0 /\ told' = "applied"
               \/ UNCHANGED <<waiting, told>>
            /\ open' = open \ {t} /\ UNCHANGED at
Next == Submit \/ GiveUp \/ Drop \/ \E t \in {0} \cup open \cup (IF Copies THEN Made ELSE {}) : Block(t)
Spec == Init /\ [][Next]_vars
AtMostOnce == applied <= 1
\* If the client is told that the write is applied, it is
ToldRight == told = "applied" => applied >= 1
\* Expected to be violated
UnknownIsNot == told = "unknown" => applied >= 1
UnknownIsNever == told = "unknown" => applied = 0
NeverRefused == [][told = "" /\ told' = "applied" => applied' > applied]_vars
=============================================================================
