-------------------------- MODULE CrashRecovery --------------------------
EXTENDS Naturals

CONSTANT Resume
VARIABLES head, missing, lateUp
vars == <<head, missing, lateUp>>
Off == 3

\* Post-restart slice. A is at 0, B serves through 1 and C holds 2.
\* With a single valid chain and no local production, every head is offered.
Init == head = 0 /\ missing = 0 /\ lateUp = FALSE

Return == /\ ~lateUp
          /\ lateUp' = TRUE
          /\ UNCHANGED <<head, missing>>

\* A successful round, consumer application and start of another round.
Fetch == /\ missing # Off
         /\ (head = 0 \/ (head = 1 /\ lateUp))
         /\ head' = head + 1
         /\ UNCHANGED <<missing, lateUp>>

\* Empty round after advancement. A failed retry with no advancement
\* leaves the abstract state unchanged, as do timer ticks.
Empty == /\ head = 1 /\ missing = 0 /\ ~lateUp
         /\ missing' = IF Resume THEN head ELSE Off
         /\ UNCHANGED <<head, lateUp>>

Next == Return \/ Fetch \/ Empty \/ UNCHANGED vars
Spec == Init /\ [][Next]_vars /\ WF_vars(Return) /\ WF_vars(Fetch)
Bounded == /\ head \in 0..2 /\ lateUp \in BOOLEAN
           /\ missing \in {Off, 0, 1}
           /\ (head = 2 => lateUp)
CatchUp == <>(head = 2)
=============================================================================
