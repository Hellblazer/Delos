-------------------------------- MODULE Joining --------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* A member without state picks the block to join from while the chain grows and
\* the others drop old blocks. It elects a checkpoint, climbs to the highest block
\* that enough members hold, elects the checkpoint below that, fetches what lies
\* between, and then follows. Blocks of the chain are written as their heights.
EXTENDS Naturals, FiniteSets, TLC
CONSTANTS Correct, Faulty, T,  \* one faulty member, which claims what it likes
          Top,       \* the last height
          Every,     \* a checkpoint is made each time so many blocks
          Kept,      \* blocks are kept from this many checkpoints before the latest on. 1
          Votes,     \* members that must say the same. T + 1
          Revote     \* the vote is taken again if the members have moved on
VARIABLES head,      \* of each correct member that has the chain
          phase, votes, held, claims, anchor, base,
          got        \* blocks the newcomer has fetched, or applied when it follows
vars == <<head, phase, votes, held, claims, anchor, base, got>>

Height == 0..Top
Forged == Top + 1          \* a block that is not of the chain
None == Top + 2
Most(s) == CHOOSE x \in s : \A y \in s : y <= x
Latest(h) == h - (h % Every)
Lowest(h) == IF Latest(h) >= Kept * Every THEN Latest(h) - Kept * Every ELSE 0
Holds(m) == Lowest(head[m])..head[m]
Blank == [m \in Correct |-> None]
Said(f) == {m \in Correct : f[m] # None}

Init == /\ head \in [Correct -> {0}] /\ phase = "vote" /\ votes = Blank
        /\ held = 0 /\ claims = Blank /\ anchor = None /\ base = None /\ got = {}
Grow(m) == /\ head[m] < Top
           /\ head' = [head EXCEPT ![m] = @ + 1]
           /\ UNCHANGED <<phase, votes, held, claims, anchor, base, got>>
Again == /\ phase' = "vote" /\ votes' = Blank /\ held' = 0 /\ claims' = Blank
         /\ anchor' = None /\ base' = None /\ got' = {} /\ UNCHANGED head

\* RecoveryCoordinator.buildSyncState: the latest checkpoint, not above the anchor
Vote(m) == /\ phase \in {"vote", "base"} /\ votes[m] = None
           /\ votes' = [votes EXCEPT ![m] = LET c == Latest(head[m])
                 IN IF phase = "base" /\ c > anchor THEN Latest(anchor) ELSE c]
           /\ UNCHANGED <<head, phase, held, claims, anchor, base, got>>
\* Votes.electCheckpoint, with x the checkpoint the faulty member names. A vote
\* counts for the checkpoint before the one it names too
For(c, x) == Cardinality({m \in Said(votes) : votes[m] \in {c, c + Every}})
             + (IF x \in {c, c + Every} THEN Cardinality(Faulty) ELSE 0)
Named(x) == {votes[m] : m \in Said(votes)} \cup {x}
Elected(x) == {c \in Named(x) : For(c, x) >= Votes}
Offers == {c \in Height : c % Every = 0} \cup {Forged}
Elect == /\ phase = "vote" /\ Said(votes) = Correct
         /\ \E x \in Offers :
              IF Elected(x) = {} THEN Again
              ELSE /\ phase' = "climb" /\ held' = Most(Elected(x)) /\ claims' = Blank
                   /\ votes' = Blank /\ UNCHANGED <<head, anchor, base, got>>
\* AnchorElection.climb. A member says what it holds from there on, and its latest
\* checkpoint. Both follow from its head
Claim(m) == /\ phase = "climb" /\ claims[m] = None /\ head[m] >= held
            /\ claims' = [claims EXCEPT ![m] = head[m]]
            /\ UNCHANGED <<head, phase, votes, held, anchor, base, got>>
Claimed(h) == {m \in Said(claims) : h \in Lowest(claims[m])..claims[m]}
\* y is the block the faulty member claims to hold
Highest(y) == Most({held} \cup {h \in Height : h > held /\
                 Cardinality(Claimed(h)) + (IF y = h THEN Cardinality(Faulty) ELSE 0) >= Votes}
                 \cup (IF y = Forged /\ Cardinality(Faulty) >= Votes THEN {Forged} ELSE {}))
\* z: the faulty member claims to have moved on
MovedOn(h, z) == Cardinality({m \in Said(claims) : Latest(claims[m]) > h})
                 + (IF z THEN Cardinality(Faulty) ELSE 0) > T
Climb == /\ phase = "climb" /\ Cardinality(Said(claims)) + Cardinality(Faulty) >= 2 * T + 1
         /\ \E y \in Height \cup {Forged}, z \in BOOLEAN :
              LET h == Highest(y)
              IN IF Revote /\ MovedOn(h, z) THEN Again
                 ELSE /\ phase' = "base" /\ anchor' = h /\ votes' = Blank
                      /\ UNCHANGED <<head, held, claims, base, got>>
\* Bootstrapper.resolve
Base == /\ phase = "base" /\ Said(votes) = Correct
        /\ \E x \in Offers :
             LET e == {c \in Elected(x) : c <= anchor}
             IN IF e = {} THEN Again
                ELSE /\ phase' = "fetch" /\ base' = Most(e) /\ got' = {Most(e)}
                     /\ UNCHANGED <<head, votes, held, claims, anchor>>
Between == base..anchor
Fetch(h) == /\ phase = "fetch" /\ h \in Between \ got /\ \E m \in Correct : h \in Holds(m)
            /\ got' = got \cup {h} /\ UNCHANGED <<head, phase, votes, held, claims, anchor, base>>
\* It gives up what no member has any more, and starts from the beginning
GiveUp == /\ phase = "fetch" /\ \E h \in Between \ got : \A m \in Correct : h \notin Holds(m)
          /\ Again
Join == /\ phase = "fetch" /\ Between \subseteq got /\ phase' = "joined"
        /\ UNCHANGED <<head, votes, held, claims, anchor, base, got>>
\* MissedBlocks
Follow == /\ phase = "joined" /\ Most(got) < Top
          /\ \E m \in Correct : Most(got) + 1 \in Holds(m)
          /\ got' = got \cup {Most(got) + 1}
          /\ UNCHANGED <<head, phase, votes, held, claims, anchor, base>>
Mine == \/ \E m \in Correct : Vote(m) \/ Claim(m)
        \/ Elect \/ Climb \/ Base \/ \E h \in Height : Fetch(h)
        \/ GiveUp \/ Join \/ Follow
Next == Mine \/ \E m \in Correct : Grow(m)
Steps == Init /\ [][Next]_vars
Grows == \A m \in Correct : WF_vars(Grow(m))
Spec == Steps /\ WF_vars(Mine) /\ Grows
WithoutMine == Steps /\ Grows
WithoutGrow == Steps /\ WF_vars(Mine)
Alike == Permutations(Correct)

OfTheChain == anchor # Forged /\ base # Forged /\ held # Forged
\* What it applies has no gap, from a checkpoint on
NoGap == phase = "joined" => got = base..Most(got) /\ base % Every = 0
\* What it fetches had not been dropped by all members when they were asked. One
\* that has yet to come to a block will hold it
CanBeFetched == phase = "fetch" => \A h \in Between : \E m \in Correct :
                   claims[m] = None \/ h >= Lowest(claims[m])
Joins == <>(phase = "joined")
Behind == phase = "joined" /\ \A m \in Correct : Most(got) + 1 < Lowest(head[m])
LevelOrBehind == <>(phase = "joined" /\ (Most(got) = Top \/ Behind))
\* Expected to be violated
NeverBehind == ~Behind
NeverAgain == [][phase' = "vote" => phase = "vote"]_vars
=============================================================================
