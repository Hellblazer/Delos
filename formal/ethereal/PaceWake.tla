---------------------------- MODULE PaceWake ----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
(* Who makes the next unit once the least time is over? A thread that takes the units of the others has the creator look
   (Creator.consume). If there is a reason for a unit, but it is too early, that thread wakes the pacer, which then sleeps
   until the least time is over. Without that the pacer sleeps for the slowest pace. *)
EXTENDS Naturals
CONSTANT Rule    \* "rested": wake it if the look found it too early. "early": if it is too early when asked after the look
VARIABLES reason, due, made, taker, found, pacer, permit
vars == <<reason, due, made, taker, found, pacer, permit>>
Init == /\ reason = FALSE /\ due = FALSE /\ made = FALSE /\ taker = "idle" /\ found = FALSE
        /\ pacer = "looks" /\ permit = FALSE
Passes == ~due /\ due' = TRUE /\ UNCHANGED <<reason, made, taker, found, pacer, permit>>
Looks == /\ taker = "idle" /\ ~reason /\ reason' = TRUE /\ made' = due /\ found' = ~due /\ taker' = "asks"
         /\ UNCHANGED <<due, pacer, permit>>
AsksEarly == /\ taker = "asks" /\ taker' = "idle"
             /\ permit' = (permit \/ (IF Rule = "early" THEN ~due ELSE found))
             /\ UNCHANGED <<reason, due, made, found, pacer>>
PacerLooks == /\ pacer = "looks" /\ made' = (made \/ (reason /\ due))
              /\ pacer' = IF reason /\ ~due THEN "short" ELSE "long"
              /\ UNCHANGED <<reason, due, taker, found, permit>>
PacerWakes == /\ pacer # "looks" /\ (permit \/ (pacer = "short" /\ due)) /\ pacer' = "looks" /\ permit' = FALSE
              /\ UNCHANGED <<reason, due, made, taker, found>>
Next == Passes \/ Looks \/ AsksEarly \/ PacerLooks \/ PacerWakes
Spec == Init /\ [][Next]_vars
\* A unit is due and nothing but the slowest pace will make it
NotForgotten == ~(reason /\ due /\ ~made /\ taker = "idle" /\ pacer = "long" /\ ~permit)
=============================================================================
