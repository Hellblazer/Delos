------------------------------ MODULE LateBack ------------------------------
(* Observers of a view stop, and come back with what they have said, perhaps after others have voted for a view without them.
   Each of the others answers for itself whether it takes one back, and gives it time. A view of fewer than Q members never
   changes again, and nobody can join it. The votes are those of ViewAttempts. A lying member is one that is silent here. *)
EXTENDS Naturals, FiniteSets, TLC
CONSTANTS Obs, Weak,     \* the observers, and those of them that can stop
          Dead,          \* those that never come back
          Forgets,       \* those that come back as another run, whose votes do not count
          Others,        \* how many members are no observers. They stay, and take whatever view is installed
          T, Q, Need,    \* Need: that many others have to let one in that comes back
          Last, Crashes,
          Rule,          \* "none": whoever has said that one leaves does not take it back. "needed": see above
          Counts,        \* whom an observer counts on: "heard": all but those it has given up on or waits for. "shunned": all
                         \* but those it has given up on
          Clock,         \* whether one that is refused is given its time too, so that whoever refuses has a reason to vote
          Small          \* whether an observer votes for a view that could never change again
VARIABLES st, shun, waits, over, ans, votes, conf, crashes
vars == <<st, shun, waits, over, ans, votes, conf, crashes>>
Ballots == SUBSET Weak
No == {"no vote"}
None == {"none"}
Rounds == 0..Last
Lives(b) == Cardinality(Obs) + Others - Cardinality(b) >= Q
Init == /\ st = [i \in Obs |-> "in"] /\ crashes = 0
        /\ shun = [i \in Obs |-> {}] /\ waits = shun /\ over = shun /\ ans = shun
        /\ votes = [i \in Obs |-> [r \in Rounds |-> No]] /\ conf = votes
Crash(i) == /\ i \in Weak /\ st[i] = "in" /\ crashes < Crashes /\ crashes' = crashes + 1
            /\ st' = [st EXCEPT ![i] = "down"]
            /\ shun' = [shun EXCEPT ![i] = {}] /\ waits' = [waits EXCEPT ![i] = {}] /\ over' = [over EXCEPT ![i] = {}]
            /\ ans' = [k \in Obs |-> IF k = i THEN {} ELSE ans[k] \ {i}] /\ UNCHANGED <<votes, conf>>
Return(i) == /\ i \notin Dead /\ st[i] = "down" /\ st' = [st EXCEPT ![i] = "back"]
             /\ UNCHANGED <<shun, waits, over, ans, votes, conf, crashes>>
Mute(i) == i \in Forgets /\ crashes > 0 /\ i \in Weak
\* One that asks to come back answers that it is not in yet, and is not accused. But its time runs, where it was answered
Shuns(j, i) == /\ st[j] = "in" /\ st[i] = "down" /\ i \notin shun[j] \cup waits[j]
               /\ shun' = [shun EXCEPT ![j] = @ \cup {i}] /\ UNCHANGED <<st, waits, over, ans, votes, conf, crashes>>
SaidLeaves(j, i) == \E r \in Rounds : i \in votes[j][r] \/ i \in conf[j][r]
\* Those without i that j expects something of
Left(j, i) == (Obs \ Forgets) \ ({i} \cup shun[j] \cup (IF Counts = "heard" THEN waits[j] ELSE {}))
Needed(j, i) == Rule = "needed" /\ Cardinality(Left(j, i)) < Q
LetsIn(j, i) == st[j] = "in" /\ (Needed(j, i) \/ (~SaidLeaves(j, i) /\ i \notin over[j]))
Answer(j, i) == /\ j # i /\ st[i] = "back" /\ j \notin ans[i] /\ LetsIn(j, i)
                /\ ans' = [ans EXCEPT ![i] = @ \cup {j}] /\ shun' = [shun EXCEPT ![j] = @ \ {i}]
                /\ waits' = [waits EXCEPT ![j] = @ \cup {i}] /\ over' = [over EXCEPT ![j] = @ \ {i}]
                /\ UNCHANGED <<st, votes, conf, crashes>>
\* Whoever has started again itself may have voted against i, and not know why
Refuse(j, i) == /\ Clock /\ j # i /\ st[j] = "in" /\ st[i] = "back" /\ ~LetsIn(j, i) /\ i \notin shun[j] \cup waits[j]
                /\ waits' = [waits EXCEPT ![j] = @ \cup {i}] /\ UNCHANGED <<st, shun, over, ans, votes, conf, crashes>>
TakenBack(i) == /\ st[i] = "back" /\ Cardinality(ans[i]) >= Need /\ st' = [st EXCEPT ![i] = "in"]
                /\ UNCHANGED <<shun, waits, over, ans, votes, conf, crashes>>
\* It is heard as a member. Whoever else has given up on it takes it back too
Heard(j, i) == /\ st[j] = "in" /\ st[i] = "in" /\ i \in shun[j] \cup waits[j]
               /\ shun' = [shun EXCEPT ![j] = @ \ {i}] /\ waits' = [waits EXCEPT ![j] = @ \ {i}]
               /\ over' = [over EXCEPT ![j] = @ \ {i}] /\ UNCHANGED <<st, ans, votes, conf, crashes>>
\* The time is long enough for one that gets enough answers
RunsOut(j, i) == /\ st[j] = "in" /\ i \in waits[j] /\ st[i] # "in"
                 /\ st[i] = "back" => Cardinality(ans[i] \cup {k \in Obs \ {i} : LetsIn(k, i)}) < Need
                 /\ waits' = [waits EXCEPT ![j] = @ \ {i}] /\ shun' = [shun EXCEPT ![j] = @ \cup {i}]
                 /\ over' = [over EXCEPT ![j] = @ \cup {i}] /\ ans' = [ans EXCEPT ![i] = @ \ {j}]
                 /\ UNCHANGED <<st, votes, conf, crashes>>
Takes(i) == st[i] = "in" /\ ~Mute(i)
Voters(r) == {j \in Obs : votes[j][r] # No}
Confirmers(r) == {j \in Obs : conf[j][r] # No}
Sees(from, k) == {s \in SUBSET from : Cardinality(s) >= k}
Own(i) == IF shun[i] = {} \/ (~Small /\ ~Lives(shun[i])) THEN {} ELSE {shun[i]}
Has(i, r) == votes[i][r] # No \/ conf[i][r] # No
Vote(i, b, r) == votes' = [votes EXCEPT ![i][r] = b] /\ UNCHANGED <<st, shun, waits, over, ans, conf, crashes>>
First(i) == Takes(i) /\ ~Has(i, 0) /\ waits[i] = {} /\ \E b \in Own(i) : Vote(i, b, 0)
Confirm(i, r) == /\ Takes(i) /\ conf[i][r] = No
                 /\ \E s \in Sees(Voters(r), Q) :
                      conf' = [conf EXCEPT ![i][r] = IF \E b \in Ballots : \A j \in s : votes[j][r] = b
                                                     THEN CHOOSE b \in Ballots : \A j \in s : votes[j][r] = b ELSE None]
                 /\ UNCHANGED <<st, shun, waits, over, ans, votes, crashes>>
\* As View.finalizeViewChange: the leading ballot if it can still have Q, else what Q of the votes have in common, else its own
Lead(r, s) == {b \in Ballots : LET n == Cardinality({j \in s : votes[j][r] = b}) IN
                 /\ n > 0 /\ \A o \in Ballots : Cardinality({j \in s : votes[j][r] = o}) <= n
                 /\ n + Cardinality(Obs \ s) >= Q}
Common(r, s) == {m \in Weak : Cardinality({j \in s : m \in votes[j][r]}) >= Q}
Again(i, r) == /\ Takes(i) /\ r > 0 /\ ~Has(i, r) /\ conf[i][r - 1] # No
               /\ \E s \in Sees(Confirmers(r - 1), Q) :
                    LET bs == {conf[j][r - 1] : j \in s} \ {None} IN
                    IF bs # {} THEN \E b \in bs : Vote(i, b, r)
                    ELSE \E v \in Sees(Voters(r - 1), Q) :
                           \E b \in (IF Lead(r - 1, v) # {} THEN Lead(r - 1, v)
                                     ELSE IF Common(r - 1, v) # {} THEN {Common(r - 1, v)} ELSE Own(i)) : Vote(i, b, r)
Installs(b) == \E r \in Rounds : Cardinality({j \in Obs : conf[j][r] = b}) >= Q
\* One that is a view behind is given the confirmations, and one that is not in that view is told so
Learn(i) == /\ st[i] \in {"in", "back"} /\ \E b \in Ballots : Installs(b) /\ st' = [st EXCEPT ![i] = IF i \in b THEN "out" ELSE "new"]
            /\ UNCHANGED <<shun, waits, over, ans, votes, conf, crashes>>
\* A new View joins the next view, if that can change
Joins(i) == /\ st[i] = "out" /\ (\E b \in Ballots : Installs(b) /\ Lives(b)) /\ st' = [st EXCEPT ![i] = "new"]
            /\ UNCHANGED <<shun, waits, over, ans, votes, conf, crashes>>
Next == \E i \in Obs : \/ Crash(i) \/ Return(i) \/ TakenBack(i) \/ First(i) \/ Learn(i) \/ Joins(i)
                       \/ \E j \in Obs : Shuns(i, j) \/ Answer(i, j) \/ Heard(i, j) \/ RunsOut(i, j) \/ Refuse(i, j)
                       \/ \E r \in Rounds : Confirm(i, r) \/ Again(i, r)
Spec == /\ Init /\ [][Next]_vars
        /\ \A i \in Obs : /\ WF_vars(Return(i)) /\ WF_vars(TakenBack(i)) /\ WF_vars(First(i)) /\ WF_vars(Learn(i))
                          /\ WF_vars(Joins(i))
                          /\ \A j \in Obs : /\ WF_vars(Shuns(i, j)) /\ WF_vars(Answer(i, j)) /\ WF_vars(Heard(i, j))
                                            /\ WF_vars(RunsOut(i, j)) /\ WF_vars(Refuse(i, j))
                          /\ \A r \in Rounds : WF_vars(Confirm(i, r)) /\ WF_vars(Again(i, r))
\* The bound of the model, not a rule
UsedUp == Cardinality(Confirmers(Last)) >= Q /\ ~\E b \in Ballots : Installs(b)
AllIn == \A i \in Obs \ Dead : st[i] \in {"in", "new"}
NobodyLeft == <>[](AllIn \/ UsedUp)
\* Where nothing more happens by itself, all are in. With Symmetry, which a temporal property does not allow
Fair == \E i \in Obs : \/ Return(i) \/ TakenBack(i) \/ First(i) \/ Learn(i) \/ Joins(i)
                       \/ \E j \in Obs : Shuns(i, j) \/ Answer(i, j) \/ Heard(i, j) \/ RunsOut(i, j) \/ Refuse(i, j)
                       \/ \E r \in Rounds : Confirm(i, r) \/ Again(i, r)
AtRest == AllIn \/ UsedUp \/ ENABLED <<Fair>>_vars
OneView == Cardinality({b \in Ballots : Installs(b)}) <= 1
CanGoOn == \A b \in Ballots : Installs(b) => Lives(b)
Symmetry == Permutations(Weak) \cup Permutations(Obs \ Weak)
Safe == Init /\ [][Next]_vars
\* Expected to be violated
NeverUsedUp == ~UsedUp
NeverVotedOut == \A i \in Obs : st[i] # "out"
NeverVotedAgainst == \A i \in Obs : st[i] = "in" => \A j \in Obs : ~(i \in waits[j] /\ SaidLeaves(j, i))
=============================================================================
