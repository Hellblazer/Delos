----------------------------- MODULE UnitVotes -----------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* One faulty member of a committee makes two units for one height. The others
\* prevote, commit and output units as Adder does, and may stop at any point and
\* start again from their logs. They must not output different units.
EXTENDS Naturals, Sequences, FiniteSets, TLC
CONSTANTS Correct, Faulty, Units, NoUnit, F, MaxCrashes,
          PrevoteQuorum, \* prevotes needed to commit. n - f
          GiveWay,       \* a unit gives way to one more than f have committed
          CatchUp,       \* more than f commits are enough to commit
          KindsApart,    \* a prevote does not count as a commit (ADR-0015)
          UseLog         \* a member that starts again reads its log
VARIABLES log,     \* what each member wrote: E(quivocator), U(nit), P, C, O
          synced,  \* how much of it is on disk. Only that is shown to others
          held, stage, black,
          given,   \* all a member ever output, also what a crash took back
          crashes
vars == <<log, synced, held, stage, black, given, crashes>>

N == Cardinality(Correct) + Cardinality(Faulty)
Quorum == N - F
E == <<"E", NoUnit>>
Wrote(m, k, e) == \E i \in 1..k : log[m][i] = e
Shown(m, e) == Wrote(m, synced[m], e)
\* The correct members whose vote m has or can have. Its own needs no disk.
From(m, kind, u) == {p \in Correct : \/ Shown(p, <<kind, u>>)
                                     \/ p = m /\ Wrote(m, Len(log[m]), <<kind, u>>)}
Prevotes(m, u) == From(m, "P", u)
Commits(m, u) == From(m, "C", u) \cup (IF KindsApart THEN {} ELSE Prevotes(m, u))
\* help: the votes of faulty members, which may come to one and not to another
HonestCommit(m, u, help) == Cardinality(Commits(m, u) \cup help) > F

Init == /\ log = [m \in Correct |-> <<>>] /\ synced = [m \in Correct |-> 0]
        /\ held = [m \in Correct |-> NoUnit] /\ stage = [m \in Correct |-> "none"]
        /\ black = [m \in Correct |-> FALSE]
        /\ given = [m \in Correct |-> {}] /\ crashes = 0

Write(m, entries) == log' = [log EXCEPT ![m] = @ \o entries]
Hold(m, u, s) == held' = [held EXCEPT ![m] = u] /\ stage' = [stage EXCEPT ![m] = s]

\* Adder.propose. A second unit shows that its creator is faulty.
First(m, u) == /\ held[m] = NoUnit /\ ~black[m]
               /\ Hold(m, u, "prevoted")
               /\ Write(m, <<<<"U", u>>, <<"P", u>>>>)
               /\ UNCHANGED <<synced, black, given, crashes>>
Second(m, u, help) ==
    /\ held[m] # u /\ (held[m] # NoUnit \/ black[m])
    /\ LET giveWay == /\ HonestCommit(m, u, help)
                      /\ \/ held[m] = NoUnit
                         \/ GiveWay /\ stage[m] \in {"proposed", "prevoted"}
       IN /\ giveWay \/ ~black[m]
          /\ IF giveWay THEN Hold(m, u, "proposed") ELSE UNCHANGED <<held, stage>>
    /\ black' = [black EXCEPT ![m] = TRUE]
    /\ IF black[m] THEN UNCHANGED log ELSE Write(m, <<E>>)
    /\ UNCHANGED <<synced, given, crashes>>

\* Adder.linkThenCommit, for a unit whose parents have all been output
Commit(m, help) ==
    /\ stage[m] \in {"proposed", "prevoted"}
    /\ LET u == held[m]
       IN /\ \/ Cardinality(Prevotes(m, u) \cup help) >= PrevoteQuorum
             \/ CatchUp /\ HonestCommit(m, u, help)
          /\ Write(m, IF Wrote(m, Len(log[m]), <<"U", u>>)
                      THEN <<<<"C", u>>>> ELSE <<<<"U", u>>, <<"C", u>>>>)
    /\ stage' = [stage EXCEPT ![m] = "committed"]
    /\ UNCHANGED <<synced, held, black, given, crashes>>
Output(m, help) ==
    /\ stage[m] = "committed"
    /\ Cardinality(Commits(m, held[m]) \cup help) >= Quorum
    /\ Write(m, <<<<"O", held[m]>>>>)
    /\ stage' = [stage EXCEPT ![m] = "output"]
    /\ given' = [given EXCEPT ![m] = @ \cup {held[m]}]
    /\ UNCHANGED <<synced, held, black, crashes>>

\* The log is synced before a message leaves that depends on it
Sync(m) == /\ synced[m] < Len(log[m])
           /\ synced' = [synced EXCEPT ![m] = Len(log[m])]
           /\ UNCHANGED <<log, held, stage, black, given, crashes>>

\* Adder.restore. A unit without a vote is dropped.
RECURSIVE Restored(_, _)
Restored(l, s) ==
    IF l = <<>> THEN (IF s[2] = "proposed" THEN <<NoUnit, "none">> ELSE s)
    ELSE LET e == Head(l)
             t == CASE e[1] = "U" -> <<e[2], "proposed">>
                    [] e[1] = "P" /\ e[2] = s[1] -> <<s[1], "prevoted">>
                    [] e[1] = "C" /\ e[2] = s[1] -> <<s[1], "committed">>
                    [] e[1] = "O" -> <<e[2], "output">>
                    [] OTHER -> s
         IN Restored(Tail(l), t)
\* A crash may keep some of what had not been synced
Crash(m) ==
    /\ crashes < MaxCrashes /\ crashes' = crashes + 1
    /\ \E k \in synced[m]..Len(log[m]) :
        LET l == SubSeq(log[m], 1, k)
            s == IF UseLog THEN Restored(l, <<NoUnit, "none">>) ELSE <<NoUnit, "none">>
        IN /\ log' = [log EXCEPT ![m] = l] /\ synced' = [synced EXCEPT ![m] = k]
           /\ Hold(m, s[1], s[2])
           /\ black' = [black EXCEPT ![m] = UseLog /\ \E i \in 1..k : l[i] = E]
    /\ UNCHANGED given

Next == \E m \in Correct :
    \/ Sync(m) \/ Crash(m) \/ \E u \in Units : First(m, u)
    \/ \E help \in {{}, Faulty} : \/ Commit(m, help) \/ Output(m, help)
                                 \/ \E u \in Units : Second(m, u, help)

\* A correct member that holds a unit offers it until the other has it. Nothing
\* is owed by the faulty ones, so these steps count the correct votes only.
Offered(u) == \E p \in Correct : held[p] = u
Steps == Init /\ [][Next]_vars
Syncs == \A m \in Correct : WF_vars(Sync(m))
Gets == \A m \in Correct, u \in Units :
          WF_vars(Offered(u) /\ (First(m, u) \/ Second(m, u, {})))
CommitsAll == \A m \in Correct : WF_vars(Commit(m, {}))
OutputsAll == \A m \in Correct : WF_vars(Output(m, {}))
Spec == Steps /\ Syncs /\ Gets /\ CommitsAll /\ OutputsAll
WithoutSync == Steps /\ Gets /\ CommitsAll /\ OutputsAll
WithoutGet == Steps /\ Syncs /\ CommitsAll /\ OutputsAll
WithoutCommit == Steps /\ Syncs /\ Gets /\ OutputsAll
WithoutOutput == Steps /\ Syncs /\ Gets /\ CommitsAll

\* For invariants only: the members are alike, and so are the two units
Alike == Permutations(Correct) \cup Permutations(Units)

TypeOK == /\ held \in [Correct -> Units \cup {NoUnit}]
          /\ stage \in [Correct -> {"none", "proposed", "prevoted", "committed", "output"}]
          /\ \A m \in Correct : synced[m] <= Len(log[m])
OneUnit == \A m, p \in Correct : \A u \in given[m], w \in given[p] : u = w
\* The comment of Adder.committedByAnHonestMember
OneCommit == \A m, p \in Correct : \A u, w \in Units :
               Shown(m, <<"C", u>>) /\ Shown(p, <<"C", w>>) => u = w
OnePrevote == \A m \in Correct : \A u, w \in Units :
                Shown(m, <<"P", u>>) /\ Shown(m, <<"P", w>>) => u = w
\* What one has output for good, all output
AllOutput == \A u \in Units :
    (\E m \in Correct : Shown(m, <<"O", u>>)) ~> (\A p \in Correct : Shown(p, <<"O", u>>))

\* Expected to be violated: these states are reached
NeverGaveWay == \A m \in Correct : \A u, w \in Units :
    ~(u # w /\ Shown(m, <<"P", u>>) /\ Shown(m, <<"O", w>>))
NeverTakenBack == \A m \in Correct : \A u \in given[m] : Wrote(m, Len(log[m]), <<"O", u>>)
=============================================================================
