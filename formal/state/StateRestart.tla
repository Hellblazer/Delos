------------------------------ MODULE StateRestart ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* A member executes the blocks of the chain in its database. It is stopped or killed,
\* and starts again from its database and its block store. Is its state
\* always that of a member that never stopped?
\*
\* A database that was not closed has lost the values that sequences had reserved. If
\* it is gone on with, its state is not that of the others.
EXTENDS Naturals, FiniteSets
CONSTANTS Blocks, Txns,   \* blocks of the chain, and transactions in each
          Ends,           \* so many times it is stopped or killed
          MarkRemoved,    \* the mark is removed before the database is opened
          NeedsMark       \* a database without the mark is replaced
VARIABLES up,             \* "up", "down", or "refuses" to start
          stored,         \* the last block in the block store
          points,         \* the blocks whose checkpoint the store has. 0 is the genesis
          done,           \* transactions executed by the open database
          disk, intact,   \* what the closed one has, and whether it was closed
          mark,           \* the mark that says so
          same,           \* the state is that of a member that never stopped
          ends
vars == <<up, stored, points, done, disk, intact, mark, same, ends>>
Init == /\ up = "up" /\ stored = 0 /\ points = {0} /\ done = 0 /\ disk = 0
        /\ intact = FALSE /\ mark = FALSE /\ same = TRUE /\ ends = 0
Last(s) == CHOOSE p \in s : \A x \in s : x <= p
\* A block is stored, and then executed
Take == /\ up = "up" /\ stored < Blocks /\ done = stored * Txns /\ stored' = stored + 1
        /\ UNCHANGED <<up, points, done, disk, intact, mark, same, ends>>
Execute == /\ up = "up" /\ done < stored * Txns /\ done' = done + 1
           /\ UNCHANGED <<up, stored, points, disk, intact, mark, same, ends>>
\* The blocks before the last checkpoint but one are dropped
Checkpoint == /\ up = "up" /\ done = stored * Txns /\ stored \notin points
              /\ points' = {Last(points), stored}
              /\ UNCHANGED <<up, stored, done, disk, intact, mark, same, ends>>
\* Within a block the database is closed without the mark
Stop == /\ up = "up" /\ ends < Ends /\ ends' = ends + 1 /\ up' = "down" /\ disk' = done
        /\ intact' = (done = stored * Txns) /\ mark' = (mark \/ intact')
        /\ UNCHANGED <<stored, points, done, same>>
\* What the database had not written is lost
Kill == /\ up = "up" /\ up' = "down" /\ disk' \in 0..done /\ intact' = FALSE
        /\ UNCHANGED <<stored, points, done, mark, same>>
Crash == ends < Ends /\ ends' = ends + 1 /\ Kill
\* StoredChain.restore. Execute then does the blocks that the database lacks
Start == /\ up = "down"
         /\ IF mark \/ ~NeedsMark
            THEN /\ done' = disk /\ up' = IF disk > stored * Txns THEN "refuses" ELSE "up"
                 /\ same' = (same /\ intact)
            ELSE done' = Last(points) * Txns /\ up' = "up" /\ same' = TRUE
         /\ mark' = (mark /\ ~MarkRemoved) /\ intact' = FALSE
         /\ UNCHANGED <<stored, points, disk, ends>>
Next == Take \/ Execute \/ Checkpoint \/ Stop \/ Crash \/ Start
Spec == Init /\ [][Next]_vars /\ WF_vars(Start) /\ SF_vars(Take) /\ SF_vars(Execute)
SameState == up = "up" => same
\* It gets to the end of the chain
Finishes == <>(up = "up" /\ done = Blocks * Txns)
\* It starts after every stop
Starts == up # "refuses"
\* Expected to be violated
NeverReplaced == [][up = "down" /\ up' = "up" /\ done > 0 => mark]_vars
NeverGoneOnWith == [][up = "down" /\ up' = "up" => ~mark]_vars
=============================================================================
