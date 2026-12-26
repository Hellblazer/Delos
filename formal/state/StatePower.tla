------------------------------ MODULE StatePower ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* A member executes the blocks of the chain in its database. It is stopped, killed, or
\* loses power, and starts again from its database and its block store. Is its state
\* always that of a member that never stopped?
\*
\* A database that was not closed has lost the values that sequences had reserved. If
\* it is gone on with, its state is not that of the others.
EXTENDS Naturals, FiniteSets
CONSTANTS Blocks, Txns,   \* blocks of the chain, and transactions in each
          Ends,           \* so many times it is stopped or killed, or loses power
          Power,          \* power is lost too, not only the process
          SyncAtStop,     \* the block store is on disk before the mark is
          MarkRemoved,    \* the mark is removed before the database is opened
          NeedsMark       \* a database without the mark is replaced
VARIABLES up,             \* "up", "down", or "refuses" to start
          stored, synced, \* the last block in the block store, and on its disk
          points,         \* the blocks whose checkpoint the store has. 0 is the genesis
          done,           \* transactions executed by the open database
          disk, intact,   \* what the closed one has, and whether it was closed
          mark,           \* the mark that says so
          same,           \* the state is that of a member that never stopped
          ends
vars == <<up, stored, synced, points, done, disk, intact, mark, same, ends>>
Init == /\ up = "up" /\ stored = 0 /\ synced = 0 /\ points = {0} /\ done = 0 /\ disk = 0
        /\ intact = FALSE /\ mark = FALSE /\ same = TRUE /\ ends = 0
Last(s) == CHOOSE p \in s : \A x \in s : x <= p
\* A block is stored, and then executed
Take == /\ up = "up" /\ stored < Blocks /\ done = stored * Txns /\ stored' = stored + 1
        /\ UNCHANGED <<up, synced, points, done, disk, intact, mark, same, ends>>
Execute == /\ up = "up" /\ done < stored * Txns /\ done' = done + 1
           /\ UNCHANGED <<up, stored, synced, points, disk, intact, mark, same, ends>>
\* The blocks before the last checkpoint but one are dropped
Checkpoint == /\ up = "up" /\ done = stored * Txns /\ stored \notin points
              /\ points' = {Last(points), stored}
              /\ UNCHANGED <<up, stored, synced, done, disk, intact, mark, same, ends>>
Sync == /\ up = "up" /\ synced # stored /\ synced' = stored
        /\ UNCHANGED <<up, stored, points, done, disk, intact, mark, same, ends>>
\* Within a block the database is closed without the mark
Stop == /\ up = "up" /\ ends < Ends /\ ends' = ends + 1 /\ up' = "down" /\ disk' = done
        /\ intact' = (done = stored * Txns) /\ mark' = (mark \/ intact')
        /\ synced' = IF SyncAtStop THEN stored ELSE synced
        /\ UNCHANGED <<stored, points, done, same>>
\* What the database had not written is lost
Kill == /\ up = "up" /\ up' = "down" /\ disk' \in 0..done /\ intact' = FALSE
        /\ UNCHANGED <<stored, synced, points, done, mark, same>>
Loss == /\ Power /\ up # "refuses" /\ up' = "down"
        /\ IF up = "up" THEN disk' \in 0..done /\ intact' = FALSE ELSE UNCHANGED <<disk, intact>>
        /\ stored' \in synced..stored /\ points' = {p \in points : p <= stored'} \cup (IF \E p \in points : p <= stored' THEN {} ELSE {0})
        /\ UNCHANGED <<synced, done, mark, same>>
Crash == ends < Ends /\ ends' = ends + 1 /\ (Kill \/ Loss)
\* StoredChain.restore. Execute then does the blocks that the database lacks
Start == /\ up = "down"
         /\ IF mark \/ ~NeedsMark
            THEN /\ done' = disk /\ up' = IF disk > stored * Txns THEN "refuses" ELSE "up"
                 /\ same' = (same /\ intact)
            ELSE done' = Last(points) * Txns /\ up' = "up" /\ same' = TRUE
         /\ mark' = (mark /\ ~MarkRemoved) /\ intact' = FALSE
         /\ UNCHANGED <<stored, synced, points, disk, ends>>
Next == Take \/ Execute \/ Checkpoint \/ Sync \/ Stop \/ Crash \/ Start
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
