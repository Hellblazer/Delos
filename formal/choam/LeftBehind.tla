---------------------------- MODULE LeftBehind ----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* CHOAM. A member goes on from its store and needs block Need. The others keep only their
\* last blocks. It asks a sample of them, and all of them once one has said that it dropped
\* the block. When does it tell its application that the others have left it behind?
EXTENDS Naturals, FiniteSets, TLC
CONSTANTS Size, Correct, L, Q, T, Top, Need,
          Crashes,   \* how often a member may stop
          AskAll     \* FALSE: the sample is enough, and all others are not asked
VARIABLES low, high, up, stops, says, got, signal,
          all, sample   \* the kind of round, and whom it asks
vars == <<low, high, up, stops, says, got, signal, all, sample>>
Samples == {s \in SUBSET Correct : Cardinality(s) >= Size}
Init == /\ low = [i \in Correct |-> 1] /\ high = [i \in Correct |-> 1] /\ up = Correct /\ stops = 0
        /\ says = [i \in Correct |-> "open"] /\ got = FALSE /\ signal = FALSE
        /\ all = FALSE /\ sample \in Samples
Has(i, h) == low[i] <= h /\ h <= high[i]
\* The liars help to make blocks or do not
Made(h) == Cardinality({i \in up : high[i] >= h - 1}) + L >= Q
Advance(i) == /\ i \in up /\ high[i] < Top
              /\ Made(high[i] + 1) \/ \E j \in up : Has(j, high[i] + 1)
              /\ high' = [high EXCEPT ![i] = @ + 1] /\ UNCHANGED <<low, up, stops, says, got, signal>>
Drop(i) == /\ i \in up /\ low[i] < high[i]
           /\ low' = [low EXCEPT ![i] = @ + 1] /\ UNCHANGED <<high, up, stops, says, got, signal>>
Stop(i) == /\ stops < Crashes /\ i \in up /\ up' = up \ {i} /\ stops' = stops + 1
           /\ UNCHANGED <<low, high, says, got, signal>>
Start(i) == /\ i \notin up /\ up' = up \cup {i} /\ UNCHANGED <<low, high, stops, says, got, signal>>
Ask(i) == /\ ~got /\ i \in sample /\ says[i] = "open"
          /\ IF i \in up /\ Has(i, Need)
             THEN got' = TRUE /\ signal' = FALSE /\ says' = [j \in Correct |-> "open"]
             ELSE /\ says' = [says EXCEPT ![i] = IF i \notin up THEN "silent" ELSE IF low[i] > Need THEN "gone" ELSE "behind"]
                  /\ UNCHANGED <<got, signal>>
          /\ UNCHANGED <<low, high, up, stops, all, sample>>
Gone == Cardinality({i \in Correct : says[i] = "gone"})
Over == \A i \in sample : says[i] # "open"
\* nothingFound, and round. lie: what the liars say in this round
End(lie) == /\ ~got /\ Over
            /\ LET dropped == Gone + (IF lie THEN L ELSE 0)
               IN /\ signal' = (signal \/ ((all \/ ~AskAll) /\ dropped > T))
                  /\ all' = (dropped > 0 /\ ~all)
            /\ IF all' THEN sample' = Correct ELSE sample' \in Samples
            /\ says' = [i \in Correct |-> "open"]
            /\ UNCHANGED <<low, high, up, stops, got>>
Steps == \E i \in Correct : Advance(i) \/ Drop(i) \/ Stop(i) \/ Start(i)
Next == (Steps /\ UNCHANGED <<all, sample>>) \/ (\E i \in Correct : Ask(i)) \/ (\E l \in BOOLEAN : End(l))
\* A sample is drawn anew each time, so one with a member that is up comes in the end
Drawn(i) == \E l \in BOOLEAN : End(l) /\ i \in sample'
Spec == Init /\ [][Next]_vars /\ (\A i \in Correct : WF_vars(Ask(i)) /\ SF_vars(Drawn(i))) /\ WF_vars(\E l \in BOOLEAN : End(l))
Holder == \E i \in up : Has(i, Need)
\* At the time it is told, no correct member that can answer has the block
NotWhileHeld == [][signal' /\ ~signal => ~Holder]_vars
\* Weaker: one that still has it said in this round that it was behind itself, or was down
OnlyLaggards == [][signal' /\ ~signal => \A i \in up : Has(i, Need) => says[i] \in {"behind", "silent"}]_vars
Lost == \A i \in Correct : low[i] > Need
\* Once every correct member has dropped it, and enough of them stay
Comes == (<>[](Lost /\ Cardinality(up) > T)) => <>(signal \/ got)
\* A false one is taken back, if one that has the block stays
Back == (<>[](\E i \in Correct : i \in up /\ Has(i, Need))) => <>[](~signal)
OneCorrect == signal /\ L <= T => \E i \in Correct : low[i] > Need
\* Violated, which shows that the signal comes
NeverTold == ~signal
Alike == Permutations(Correct)
=============================================================================
