-------------------------- MODULE CommitteeRestart --------------------------
EXTENDS Naturals, FiniteSets

\* A whole committee stops during a change of view and starts again in any
\* order. Block 1 (V) ends the old view and had been signed by a quorum. Some
\* members hold it. Block 2 shows that the new committee makes blocks again.
CONSTANTS Members, Seats, Quorum, MaxLost,
          OneAhead,    \* only one member holds V, as in RestartStallTest
          KeepAsking,  \* MissedBlocks.resume. FALSE: stop once enough peers
                       \* have answered without a block (Delos-m0um)
          Reseat,      \* a member without its records votes all the same
          Recoverable  \* only starts from which recovery is possible

VARIABLES loss,    \* "none", "records" or "store" per member
          signedV, \* who had signed V before the stop
          next,    \* the seats of the new view
          up, block, top, asking
vars == <<loss, signedV, next, up, block, top, asking>>
fixed == <<loss, signedV, next>>

Lost == {m \in Members : loss[m] # "none"}
Holders == {m \in Members : block[m] # "none"}
Able(seats) == {m \in seats : loss[m] = "none"}

Init ==
  /\ loss \in [Members -> {"none", "records", "store"}]
  /\ Cardinality(Lost) <= MaxLost
  /\ signedV \in {s \in SUBSET Seats : Cardinality(s) = Quorum}
  /\ next \in {s \in SUBSET Members : Cardinality(s) = Cardinality(Seats)}
  /\ \E ahead \in SUBSET Members :
       /\ ahead # {} /\ (OneAhead => Cardinality(ahead) = 1)
       /\ block = [m \in Members |-> IF m \in ahead /\ loss[m] # "store"
                                     THEN "V" ELSE "none"]
  /\ up = {} /\ top = {} /\ asking = Members
  /\ Recoverable => /\ Holders # {} \/ Cardinality(Able(Seats)) >= Quorum
                    /\ Cardinality(Able(next)) >= Quorum

Start(m) == /\ m \notin up /\ up' = up \cup {m}
            /\ UNCHANGED <<fixed, block, top, asking>>

\* Who can still sign b in the old view: a member that has gone on to the new
\* view does not, nor one whose notes name another block.
CanSign(m, b) == /\ m \in Seats \cap up /\ block[m] = "none"
                 /\ (loss[m] = "none" \/ Reseat)
                 /\ ~(loss[m] = "none" /\ m \in signedV /\ b # "V")

\* The rest of the committee ends the old view. Nothing here makes them reach
\* the same block as before the stop, so W stands for any other.
EndView == \E b \in {"V", "W"} : \E q \in SUBSET Members :
             /\ Cardinality(q) >= Quorum /\ \A m \in q : CanSign(m, b)
             /\ block' = [m \in Members |-> IF m \in q THEN b ELSE block[m]]
             /\ UNCHANGED <<fixed, up, top, asking>>

\* The new committee certifies block 2. The key of a seat is in the records.
NewView == /\ top = {}
           /\ LET q == {m \in Able(next) \cap up : block[m] = "V"}
              IN Cardinality(q) >= Quorum /\ top' = q
           /\ UNCHANGED <<fixed, up, block, asking>>

Has(p, m) == \/ block[m] = "none" /\ block[p] # "none"
             \/ block[m] = "V" /\ m \notin top /\ p \in top
Fetch(m) == /\ m \in up /\ m \in asking
            /\ \E p \in up : /\ Has(p, m)
                             /\ IF block[m] = "none"
                                THEN /\ block' = [block EXCEPT ![m] = block[p]]
                                     /\ UNCHANGED top
                                ELSE top' = top \cup {m} /\ UNCHANGED block
            /\ UNCHANGED <<fixed, up, asking>>

GiveUp(m) == /\ ~KeepAsking /\ m \in up /\ m \in asking
             /\ Cardinality(up \ {m}) >= Quorum - 1
             /\ \A p \in up : ~Has(p, m)
             /\ asking' = asking \ {m}
             /\ UNCHANGED <<fixed, up, block, top>>

Next == \/ \E m \in Members : Start(m) \/ Fetch(m) \/ GiveUp(m)
        \/ EndView \/ NewView \/ UNCHANGED vars
Spec == /\ Init /\ [][Next]_vars /\ WF_vars(EndView) /\ WF_vars(NewView)
        /\ \A m \in Members : WF_vars(Start(m)) /\ WF_vars(Fetch(m))

\* Each of these leaves out one condition of Spec, to show that GoesOn needs it.
Starts == \A m \in Members : WF_vars(Start(m))
Fetches == \A m \in Members : WF_vars(Fetch(m))
Steps == Init /\ [][Next]_vars
WithoutEndView == Steps /\ WF_vars(NewView) /\ Starts /\ Fetches
WithoutNewView == Steps /\ WF_vars(EndView) /\ Starts /\ Fetches
WithoutStart == Steps /\ WF_vars(EndView) /\ WF_vars(NewView) /\ Fetches
WithoutFetch == Steps /\ WF_vars(EndView) /\ WF_vars(NewView) /\ Starts

TypeOK == /\ block \in [Members -> {"none", "V", "W"}] /\ up \subseteq Members
          /\ top \subseteq Members /\ asking \subseteq Members
\* V was certified before the stop, whether or not a holder is left.
OneChain == \A m \in Members : block[m] # "W"
GoesOn == <>(top = Members)
\* Expected to fail with OneAhead: the others end the view and go on while the
\* member that was ahead is still down.
NeverWithoutTheOneAhead == ~(top # {} /\ \E m \in Members \ up : block[m] = "V")
=============================================================================
