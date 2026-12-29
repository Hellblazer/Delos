----------------------------- MODULE PushedVotes ---------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* UnitVotes, with what each member has been told. A member sends its units and votes
\* to all others as it makes them (Push). Such a message may be lost, and may come in
\* any order. Gossip brings all that the partner has, but no votes for a unit that the member has output
\* (Adder.needsVotes). What was told is gone after a crash.
EXTENDS Naturals, Sequences, FiniteSets, TLC
CONSTANTS Correct, Faulty, Units, NoUnit, F, MaxCrashes,
          PrevoteQuorum, \* prevotes needed to commit. n - f
          GiveWay,       \* a unit gives way to one more than f have committed
          SyncFirst,     \* the log is on disk before a message leaves
          Gossips,       \* when a member gossips: "always", "unfinished" or "never"
          Each,          \* TRUE: what each has been told. FALSE: only what has been said to anyone. A
                         \* member may then use any of it or not, which is more than it could do
          Dealer         \* a correct member that makes x, or NoUnit if a faulty one makes all
VARIABLES got,     \* the votes of other correct members that each has been told
          log,     \* what each member wrote: E(quivocator), U(nit), P, C, O
          synced,  \* how much of it is on disk. Only that is shown to others
          held, stage, black,
          given,   \* all a member ever output, also what a crash took back
          crashes
vars == <<got, log, synced, held, stage, black, given, crashes>>

N == Cardinality(Correct) + Cardinality(Faulty)
Quorum == N - F
E == <<"E", NoUnit>>
Wrote(m, k, e) == \E i \in 1..k : log[m][i] = e
Shown(m, e) == Wrote(m, synced[m], e)
From(m, kind, u) == {p \in Correct :  \/ <<kind, p, u>> \in got[m] /\ (Each \/ p # m)
                                     \/ (p = m /\ Wrote(m, Len(log[m]), <<kind, u>>))}
Prevotes(m, u) == From(m, "P", u)
Commits(m, u) == From(m, "C", u)
\* help: the votes of faulty members, which may come to one and not to another
HonestCommit(m, u, help) == Cardinality(Commits(m, u) \cup help) > F

Init == /\ got = [m \in Correct |-> {}] /\ log = [m \in Correct |-> <<>>] /\ synced = [m \in Correct |-> 0]
        /\ held = [m \in Correct |-> NoUnit] /\ stage = [m \in Correct |-> "none"]
        /\ black = [m \in Correct |-> FALSE]
        /\ given = [m \in Correct |-> {}] /\ crashes = 0

Write(m, entries) == log' = [log EXCEPT ![m] = @ \o entries]
Hold(m, u, s) == held' = [held EXCEPT ![m] = u] /\ stage' = [stage EXCEPT ![m] = s]

\* Adder.propose. A second unit shows that its creator is faulty.
First(m, u) == /\ held[m] = NoUnit /\ ~black[m]
               /\ Hold(m, u, "prevoted")
               /\ Write(m, <<<<"U", u>>, <<"P", u>>>>)
               /\ UNCHANGED <<got, synced, black, given, crashes>>
Second(m, u, help) ==
    /\ held[m] # u /\ (held[m] # NoUnit \/ black[m])
    /\ \E uses \in (IF Each THEN {TRUE} ELSE BOOLEAN) :
       LET giveWay == /\ uses /\ HonestCommit(m, u, help)
                      /\ \/ held[m] = NoUnit
                         \/ GiveWay /\ stage[m] \in {"proposed", "prevoted"}
       IN /\ giveWay \/ ~black[m]
          /\ IF giveWay THEN Hold(m, u, "proposed") ELSE UNCHANGED <<held, stage>>
    /\ black' = [black EXCEPT ![m] = TRUE]
    /\ IF black[m] THEN UNCHANGED log ELSE Write(m, <<E>>)
    /\ UNCHANGED <<got, synced, given, crashes>>

\* Adder.linkThenCommit, for a unit whose parents have all been output
Commit(m, help) ==
    /\ stage[m] \in {"proposed", "prevoted"}
    /\ LET u == held[m]
       IN /\ \/ Cardinality(Prevotes(m, u) \cup help) >= PrevoteQuorum
             \/ HonestCommit(m, u, help)
          /\ Write(m, IF Wrote(m, Len(log[m]), <<"U", u>>)
                      THEN <<<<"C", u>>>> ELSE <<<<"U", u>>, <<"C", u>>>>)
    /\ stage' = [stage EXCEPT ![m] = "committed"]
    /\ UNCHANGED <<got, synced, held, black, given, crashes>>
Output(m, help) ==
    /\ stage[m] = "committed"
    /\ Cardinality(Commits(m, held[m]) \cup help) >= Quorum
    /\ Write(m, <<<<"O", held[m]>>>>)
    /\ stage' = [stage EXCEPT ![m] = "output"]
    /\ given' = [given EXCEPT ![m] = @ \cup {held[m]}]
    /\ UNCHANGED <<got, synced, held, black, crashes>>

\* The log is synced before a message leaves that depends on it
Sync(m) == /\ synced[m] < Len(log[m])
           /\ synced' = [synced EXCEPT ![m] = Len(log[m])]
           /\ UNCHANGED <<got, log, held, stage, black, given, crashes>>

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
            s == Restored(l, <<NoUnit, "none">>)
        IN /\ log' = [log EXCEPT ![m] = l] /\ synced' = [synced EXCEPT ![m] = k]
           /\ Hold(m, s[1], s[2])
           /\ black' = [black EXCEPT ![m] = \E i \in 1..k : l[i] = E]
    /\ got' = (IF Each THEN [got EXCEPT ![m] = {}] ELSE got) /\ UNCHANGED given

\* What p may have told of itself
Own(p) == {<<e[1], p, e[2]>> : e \in {log[p][i] : i \in {j \in 1..Len(log[p]) :
              log[p][j][1] \in {"P", "C"} /\ (SyncFirst => j <= synced[p])}}}
Told(m, votes) == /\ ~(votes \subseteq got[m]) /\ got' = (IF Each THEN [got EXCEPT ![m] = @ \cup votes]
                                                             ELSE [p \in Correct |-> got[p] \cup votes])
                  /\ UNCHANGED <<log, synced, held, stage, black, given, crashes>>
\* One message that was sent as the vote was made. It need not come: nothing says it will
Arrives(m, p) == p # m /\ \E v \in Own(p) : Told(m, {v})
Asks(m) == CASE Gossips = "always" -> TRUE
             [] Gossips = "never" -> FALSE
             [] Gossips = "unfinished" -> (held[m] # NoUnit \/ got[m] # {}) /\ stage[m] # "output"
Gossip(m, p) == Asks(m) /\ p # m /\ Told(m, {v \in Own(p) \cup got[p] : v[2] # m /\ ~(stage[m] = "output" /\ v[3] = held[m])})
Deals(m, u) == Dealer \in Correct => m = Dealer \/ \E p \in Correct : Shown(p, <<"U", u>>)
Next == \E m \in Correct :
    \/ Sync(m) \/ Crash(m) \/ \E u \in Units : Deals(m, u) /\ First(m, u)
    \/ \E p \in Correct : Arrives(m, p) \/ Gossip(m, p)
    \/ \E help \in {{}, Faulty} : \/ Commit(m, help) \/ Output(m, help)
                                 \/ \E u \in Units : Second(m, u, help)

\* A partner that holds a unit gives it with its gossip
Offered(m, u) == Asks(m) /\ \E p \in Correct : held[p] = u /\ Shown(p, <<"U", u>>)
Steps == Init /\ [][Next]_vars
Spec == /\ Steps
        /\ \A m \in Correct :
             /\ WF_vars(Sync(m)) /\ WF_vars(Commit(m, {})) /\ WF_vars(Output(m, {}))
             /\ WF_vars(m = Dealer /\ \E u \in Units : First(m, u))
             /\ WF_vars(\E p \in Correct : Gossip(m, p))
             /\ \A u \in Units : WF_vars(Offered(m, u) /\ (First(m, u) \/ Second(m, u, {})))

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

\* For the control PushNoSync only, to find it sooner: a crash comes after an output, and none has seen a second unit
Narrow == /\ crashes = 0 \/ \E m \in Correct : given[m] # {}
          /\ \A m \in Correct : ~black[m]

\* The unit of a correct member is output by all
Comes == <>(\A u \in Units, p \in Correct : Shown(p, <<"O", u>>))
\* The same as AllOutput, as an invariant, so that members and units may be taken as alike. No step can be undone but by a
\* crash: logs and what was told only grow, and a unit gives way once, as OneCommit holds. So each behaviour comes to a
\* state in which no fair step is left, and what is output stays output. It is enough to look at those states.
AtRest == \A m \in Correct :
    /\ ~ENABLED <<Sync(m)>>_vars /\ ~ENABLED <<Commit(m, {})>>_vars /\ ~ENABLED <<Output(m, {})>>_vars
    /\ ~ENABLED <<\E p \in Correct : Gossip(m, p)>>_vars
    /\ \A u \in Units : ~ENABLED <<Offered(m, u) /\ (First(m, u) \/ Second(m, u, {}))>>_vars
AllAtRest == AtRest => \A u \in Units : (\E m \in Correct : Shown(m, <<"O", u>>)) => \A p \in Correct : Shown(p, <<"O", u>>)
=============================================================================
