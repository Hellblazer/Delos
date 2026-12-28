---------------------------- MODULE DirectSignatures ----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
(* The seats of a view make the same blocks, 1 .. Top, and send each other their signatures directly (BlockSignatures).
   A message may be lost. A seat asks the others for what it lacks. The first to have the last block certified leaves the
   view, and does not answer any more. After that the others get the block from its chain. *)
EXTENDS Naturals, FiniteSets, TLC
CONSTANTS Correct, Faulty, Quorum, Top, Crashes,
          Asks,      \* a seat asks for the signatures it lacks
          FromChain  \* a member can get certified blocks from the chain of another
VARIABLES made, sig, chain, crashes
vars == <<made, sig, chain, crashes>>
Init == /\ made = [m \in Correct |-> 0] /\ sig = [m \in Correct |-> {}]
        /\ chain = [m \in Correct |-> 0] /\ crashes = 0
Gone(m) == chain[m] = Top
Of(m, h) == {p \in Correct : <<p, h>> \in sig[m]} \cup (IF made[m] >= h THEN {m} ELSE {})
Make(m) == /\ made[m] < Top /\ ~Gone(m) /\ made' = [made EXCEPT ![m] = @ + 1]
           /\ UNCHANGED <<sig, chain, crashes>>
Told(m, s) == /\ ~(s \subseteq sig[m]) /\ sig' = [sig EXCEPT ![m] = @ \cup s] /\ UNCHANGED <<made, chain, crashes>>
\* Sent when the block was made. Nothing says that it comes
Arrives(m, p) == m # p /\ ~Gone(m) /\ \E h \in 1..made[p] : Told(m, {<<p, h>>})
Answers(p, hs) == UNION {{<<q, h>> : q \in Of(p, h)} : h \in hs}
Ask(m, p) == /\ Asks /\ m # p /\ ~Gone(m) /\ ~Gone(p)
             /\ Told(m, {s \in Answers(p, (chain[m] + 1)..made[m]) : s[1] # m})
Certify(m, help) == LET h == chain[m] + 1 IN
                    /\ h <= made[m] /\ Cardinality(Of(m, h) \cup help) >= Quorum
                    /\ chain' = [chain EXCEPT ![m] = h] /\ UNCHANGED <<made, sig, crashes>>
Fetch(m, p) == /\ FromChain /\ chain[p] > chain[m] /\ chain' = [chain EXCEPT ![m] = chain[p]]
               /\ UNCHANGED <<made, sig, crashes>>
\* It makes the blocks again from its log, and has forgotten what the others signed
Crash(m) == /\ crashes < Crashes /\ crashes' = crashes + 1 /\ sig' = [sig EXCEPT ![m] = {}]
            /\ UNCHANGED <<made, chain>>
Next == \E m \in Correct : \/ Make(m) \/ Crash(m)
                           \/ \E p \in Correct : Arrives(m, p) \/ Ask(m, p) \/ Fetch(m, p)
                           \/ \E help \in {{}, Faulty} : Certify(m, help)
Spec == /\ Init /\ [][Next]_vars
        /\ \A m \in Correct : /\ WF_vars(Make(m)) /\ WF_vars(Certify(m, {}))
                              /\ \A p \in Correct : WF_vars(Ask(m, p)) /\ WF_vars(Fetch(m, p))
AllHaveIt == <>(\A m \in Correct : chain[m] = Top)
=============================================================================
