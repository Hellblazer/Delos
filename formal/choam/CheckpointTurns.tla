-------------------------- MODULE CheckpointTurns --------------------------
\* One member makes one checkpoint at a time. Every view begins with one, and views go on while it makes one.
EXTENDS Naturals
CONSTANTS Views,       \* the views, 1..Views
          Errors,      \* whether an error can occur while a producer starts
          Waits,       \* a producer waits while the member makes the checkpoint of another one
          InOne,       \* finding the member operational and beginning is one step
          LooksAgain,  \* one that waits looks whether its checkpoint is still wanted
          ErrorsFail   \* an error while a producer starts fails the member
VARIABLES view, member, phase, taken, erred
vars == <<view, member, phase, taken, erred>>
V == 1..Views
Init == /\ view = 1 /\ member = "operational" /\ taken = {} /\ erred = FALSE
        /\ phase = [v \in V |-> IF v = 1 THEN "starts" ELSE "none"]
\* The producer has been stopped, though its thread can still be at work
Stopped(v) == v < view \/ member = "failed"
Go(v, p) == phase' = [phase EXCEPT ![v] = p]
\* An exception in the start of the producer of v
Throws(v) == IF Stopped(v) THEN Go(v, "ended") /\ UNCHANGED member
             ELSE IF ErrorsFail THEN Go(v, "ended") /\ member' = "failed"
             ELSE Go(v, "stuck") /\ UNCHANGED member
\* Not once it has that of the others, or has been stopped
IsWanted(v) == ~Stopped(v) /\ v \notin taken
\* The members have made the block, with or without this one
Take == /\ view \notin taken /\ member # "failed" /\ taken' = taken \cup {view}
        /\ UNCHANGED <<view, member, phase, erred>>
NextView == /\ view \in taken /\ view < Views /\ member # "failed" /\ view' = view + 1
            /\ Go(view + 1, "starts") /\ UNCHANGED <<member, taken, erred>>
\* The thread of the producer goes on without making one
Without(v) == /\ phase[v] = "starts"
              /\ ~IsWanted(v)
              /\ Go(v, IF Stopped(v) THEN "ended" ELSE "produces")
              /\ UNCHANGED <<view, member, taken, erred>>
Ready(v) == phase[v] = "starts" /\ (LooksAgain => IsWanted(v)) /\ member # "failed"
Begins(v) == IF member = "operational" THEN member' = "checkpointing" /\ Go(v, "makes") ELSE Throws(v)
\* Without the wait it begins whatever the member does
Begin(v) == /\ InOne /\ Ready(v) /\ (Waits => member = "operational")
            /\ Begins(v) /\ UNCHANGED <<view, taken, erred>>
Finds(v) == /\ ~InOne /\ Ready(v) /\ member = "operational" /\ Go(v, "found")
            /\ UNCHANGED <<view, member, taken, erred>>
BeginFound(v) == /\ phase[v] = "found" /\ Begins(v) /\ UNCHANGED <<view, taken, erred>>
Finish(v) == /\ phase[v] = "makes" /\ Go(v, IF Stopped(v) THEN "ended" ELSE "produces")
             /\ member' = (IF member = "failed" THEN "failed" ELSE "operational")
             /\ UNCHANGED <<view, taken, erred>>
Error(v) == /\ Errors /\ ~erred /\ erred' = TRUE /\ phase[v] = "starts" /\ Throws(v)
            /\ UNCHANGED <<view, taken>>
Step(v) == Without(v) \/ Begin(v) \/ Finds(v) \/ BeginFound(v) \/ Finish(v)
Next == Take \/ NextView \/ \E v \in V : Step(v) \/ Error(v)
\* No fairness for what the others do
Spec == Init /\ [][Next]_vars /\ \A v \in V : WF_vars(Step(v))
Makes == {v \in V : phase[v] = "makes"}
OneAtATime == /\ \A v, w \in Makes : v = w
              /\ member = "checkpointing" <=> (Makes # {} /\ member # "failed")
\* A member fails only of an error, not because two checkpoints meet
FailsOfAnError == member = "failed" => erred
\* The checkpoint of a view that is over keeps nobody waiting
OnlyWanted == [][\A v \in V : phase[v] = "starts" /\ phase'[v] = "makes" => v = view]_vars
\* The seat takes part, or is given up, and its thread ends
Starts == \A v \in V : phase[v] = "starts" ~> phase[v] = "produces" \/ phase[v] = "ended"
\* Expected to be violated
NeverMeets == \A v \in V : ~(phase[v] = "starts" /\ v = view /\ Makes \ {v} # {})
=============================================================================
