--------------------------- MODULE ResumedFetch ---------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
EXTENDS Naturals

\* When does a restarted member stop asking for blocks, and can it still be
\* behind then? A is at height 0. B serves through Early, C holds all N blocks
\* and starts later. Which blocks begin a view is chosen freely in Init.
CONSTANTS N, Early,
          Rule,        \* "old" 06834cf1, "offered" 307bdaf6, "view" since 0149f59e
                       \* "viewOnly" is "view" without the test of foundTo
          RecordViews, \* a block that begins a view can reach A with no quorum
          Detector     \* A asks again by itself, idle or stalled, when it is not asking

VARIABLES isView, head, foundTo, offered, missing, resuming, up, live
vars == <<isView, head, foundTo, offered, missing, resuming, up, live>>
Off == N + 1

ViewOf(h) == IF \E v \in 1..h : isView[v]
             THEN CHOOSE v \in 1..h : isView[v] /\ \A w \in (v+1)..h : ~isView[w]
             ELSE 0
Held == IF up THEN N ELSE Early
Queued == foundTo > head

Init == /\ isView \in [1..N -> BOOLEAN]
        /\ head = 0 /\ foundTo = 0 /\ offered = 0
        /\ missing = 0 /\ resuming = 0
        /\ up = FALSE /\ live = FALSE

Return == ~up /\ up' = TRUE
          /\ UNCHANGED <<isView, head, foundTo, offered, missing, resuming, live>>

\* Enough members agree to make blocks again, and gossip them to A.
Quorum == up /\ ~live /\ live' = TRUE
          /\ UNCHANGED <<isView, head, foundTo, offered, missing, resuming, up>>

\* A round that is answered, with one or more blocks.
Fetch == /\ missing # Off /\ ~Queued /\ head < Held
         /\ \E k \in (head+1)..Held : foundTo' = k
         /\ UNCHANGED <<isView, head, offered, missing, resuming, up, live>>

\* The consumer takes the next block found.
Apply == /\ Queued /\ head' = head + 1 /\ offered' = head + 1
         /\ UNCHANGED <<isView, foundTo, missing, resuming, up, live>>

\* A block that A did not ask for.
FromQuorum == /\ live /\ head < N /\ head' = head + 1
              /\ UNCHANGED <<isView, foundTo, offered, missing, resuming, up, live>>
FromRecords == /\ up /\ ~live /\ head < N
               /\ (isView[head+1] => RecordViews)
               /\ head' = head + 1
               /\ UNCHANGED <<isView, foundTo, offered, missing, resuming, up, live>>

Passed == /\ resuming # Off /\ ViewOf(head) > resuming
          /\ (Rule = "viewOnly" \/ foundTo = 0 \/ ViewOf(head) > foundTo)
Stops == CASE Rule = "old" -> TRUE
           [] Rule = "offered" -> offered # head
           [] OTHER -> resuming = Off \/ Passed

\* A round with no block. Members are sampled, so this can happen at any time.
Empty == /\ missing # Off /\ ~Queued /\ head > missing
         /\ missing' = IF Stops THEN Off ELSE head
         /\ resuming' = IF Stops THEN Off ELSE resuming
         /\ UNCHANGED <<isView, head, foundTo, offered, up, live>>

Ask == /\ Detector /\ missing = Off /\ missing' = head
       /\ UNCHANGED <<isView, head, foundTo, offered, resuming, up, live>>

Next == Return \/ Quorum \/ Fetch \/ Apply \/ FromQuorum \/ FromRecords
        \/ Empty \/ Ask \/ UNCHANGED vars
Spec == /\ Init /\ [][Next]_vars
        /\ WF_vars(Return) /\ WF_vars(Fetch) /\ WF_vars(Apply)
        /\ WF_vars(FromQuorum) /\ WF_vars(Ask)

TypeOK == /\ head \in 0..N /\ foundTo \in 0..N /\ offered \in 0..N
          /\ missing \in 0..Off /\ resuming \in {0, Off}
\* A stops for good only when others are making blocks.
StopsOnlyWhenLive == (missing = Off /\ ~Detector) => (live \/ head = N)
\* Expected to be violated: shows that the rule does stop in some run.
NeverStops == missing # Off
CatchUp == <>(head = N)
=============================================================================
