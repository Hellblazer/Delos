----------------------------- MODULE ComingBack -----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* How late may a live member answer an accusation, before an observer votes for a view without it? Time goes in steps, for
\* one observer. The others hear the same a little later or sooner, which is part of Return.
EXTENDS Naturals, FiniteSets
CONSTANTS Answer,   \* time that an accused member has
          Half,     \* time after which the vote no longer waits for those that may still answer, twice Answer in the code
          QuietS, QuietJ, \* without another shunning before the vote; without another join
          Return,   \* from the accusation until the new note of the live member is here. Its outage, the asking, the spread
          Outages,  \* how often the live member is accused
          Deaths,   \* other members that die, at any time
          Young,    \* one shunned for less than this is not left out by the vote. 0: no such rule
          End
VARIABLES now, acc,     \* when the live member was accused, or None
          shunned, last,     \* whether it is shunned, and the last shunning of any
          left,     \* outages to come
          dead, dying,  \* the others that are shunned; when those accused were accused
          alive, start, answered, voted
vars == <<now, acc, shunned, last, left, dead, dying, alive, start, answered, voted>>
None == End + 100
Init == /\ now = 0 /\ acc = None /\ shunned = FALSE /\ last = 0 /\ left = Outages /\ dead = {} /\ dying = {} /\ alive = Deaths
        /\ start = None /\ answered = None /\ voted = "no"
Pending == (acc # None /\ ~shunned) \/ dying # {}
Quiet == IF (shunned \/ dead # {}) /\ last + QuietS > now THEN last + QuietS - now ELSE 0
Knows == shunned \/ dead # {}
Cap == answered + QuietS + QuietJ
\* The vote names only those shunned for Young, and there is none without one of these
Old == (shunned /\ now >= acc + Answer + Young) \/ \E d \in dead : now >= d + Young
Due == /\ voted = "no" /\ Old
       /\ IF answered = None THEN ~Pending /\ Quiet = 0 ELSE Quiet = 0 \/ now >= Cap
Overdue == \/ acc # None /\ (now >= acc + Return \/ (~shunned /\ now >= acc + Answer))
           \/ \E d \in dying : now >= d + Answer
           \/ start = None /\ (Pending \/ Knows)
           \/ start # None /\ answered = None /\ now >= start + Half
           \/ Due
\* Time starts with the first event
Tick == (start # None) /\ voted = "no" /\ now < End /\ ~Overdue /\ now' = now + 1
        /\ UNCHANGED <<acc, shunned, last, left, dead, dying, alive, start, answered, voted>>
\* What comes later meets the same state as what comes earlier: the wait is over by then
Latest == Half + QuietS + QuietJ + Answer
Accuse == /\ voted = "no" /\ now <= Latest /\ left > 0 /\ acc = None /\ acc' = now /\ left' = left - 1
          /\ UNCHANGED <<now, shunned, last, dead, dying, alive, start, answered, voted>>
Dies == /\ voted = "no" /\ now <= Latest /\ alive > 0 /\ now \notin dying /\ alive' = alive - 1 /\ dying' = dying \cup {now}
        /\ UNCHANGED <<now, acc, shunned, last, left, dead, start, answered, voted>>
Shun == /\ voted = "no" /\ acc # None /\ ~shunned /\ now = acc + Answer /\ now < acc + Return /\ shunned' = TRUE /\ last' = now
        /\ UNCHANGED <<now, acc, left, dead, dying, alive, start, answered, voted>>
Gone == /\ voted = "no" /\ \E d \in dying : now = d + Answer /\ dying' = dying \ {d}
        /\ dead' = dead \cup {now} /\ last' = now /\ UNCHANGED <<now, acc, shunned, left, alive, start, answered, voted>>
TakenBack == /\ voted = "no" /\ acc # None /\ now = acc + Return /\ acc' = None /\ shunned' = FALSE
             /\ UNCHANGED <<now, last, left, dead, dying, alive, start, answered, voted>>
Waits == /\ voted = "no" /\ start = None /\ (Pending \/ Knows) /\ start' = now
         /\ UNCHANGED <<now, acc, shunned, last, left, dead, dying, alive, answered, voted>>
Over == /\ voted = "no" /\ start # None /\ answered = None /\ now >= start + Half /\ answered' = now
        /\ UNCHANGED <<now, acc, shunned, last, left, dead, dying, alive, start, voted>>
Vote == /\ Due /\ voted' = IF shunned /\ now >= acc + Answer + Young THEN "without it" ELSE "with it"
        /\ UNCHANGED <<now, acc, shunned, last, left, dead, dying, alive, start, answered>>
Next == Tick \/ Accuse \/ Dies \/ Shun \/ Gone \/ TakenBack \/ Waits \/ Over \/ Vote
Spec == Init /\ [][Next]_vars
\* The live member comes back in time
Kept == voted # "without it"
\* Expected to be violated
NoVote == voted = "no"
\* The horizon is long enough: without a vote nothing is left to vote on
Enough == now = End => ~Knows
=============================================================================
