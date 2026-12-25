------------------------------ MODULE LogReplay ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* A member of a committee that starts again goes through its consensus log, entry by
\* entry. It can crash during that too, and others go on sending it units. Does it ever
\* make two units for one height, or vote for two units of another member?
\*
\* Entries: <<"unit", h, v>> and <<"out", h, 0>> of its own unit for height h, made and
\* finished, <<"peer", 0, v>> and <<"vote", 0, v>> of the unit of a faulty member, held
\* and voted for.
EXTENDS Naturals, Sequences, FiniteSets
CONSTANTS H, Crashes,
          Silent,         \* it takes and sends nothing until it is through
          Finishes,       \* it finishes a unit of its own that it had begun
          Keeps           \* a crash during the replay leaves the log as it is
VARIABLES mode,           \* "up", "down", "replay", "finish"
          pos,            \* entries of the log it has gone through
          known,          \* what it has in memory
          log, synced,    \* its log, and how much of it is on disk
          sent,           \* units and votes that others have seen
          crashes
vars == <<mode, pos, known, log, synced, sent, crashes>>
Versions == {1, 2}
Init == /\ mode = "up" /\ pos = 0 /\ known = {} /\ log = <<>> /\ synced = 0 /\ sent = {}
        /\ crashes = 0
Has(kind, h) == \E e \in known : e[1] = kind /\ e[2] = h
Took(e) == IF e[1] = "peer" THEN {k \in known : k[1] # "peer"} \cup {e} ELSE known \cup {e}
Write(e) == log' = Append(log, e) /\ known' = Took(e)
\* A unit for the height after the last that it finished
Make(v) == /\ mode = "up" /\ \E h \in 1..H : /\ ~Has("unit", h) /\ (h = 1 \/ Has("out", h - 1))
                                            /\ Write(<<"unit", h, v>>)
           /\ UNCHANGED <<mode, pos, synced, sent, crashes>>
Out(h) == Has("unit", h) /\ ~Has("out", h) /\ Write(<<"out", h, 0>>)
Output == /\ mode = "up" /\ \E h \in 1..H : Out(h)
          /\ UNCHANGED <<mode, pos, synced, sent, crashes>>
Talks == mode = "up" \/ (~Silent /\ mode = "replay")
Hold(v) == /\ Talks /\ ~Has("peer", 0) /\ ~Has("vote", 0) /\ Write(<<"peer", 0, v>>)
           /\ UNCHANGED <<mode, pos, synced, sent, crashes>>
Vote(v) == /\ Talks /\ <<"peer", 0, v>> \in known /\ ~Has("vote", 0) /\ Write(<<"vote", 0, v>>)
           /\ UNCHANGED <<mode, pos, synced, sent, crashes>>
\* The log is synced before anything leaves
Said == {e \in known : e[1] \in {"unit", "vote"}}
Send == /\ Talks /\ ~(Said \subseteq sent) /\ sent' = sent \cup Said /\ synced' = Len(log)
        /\ UNCHANGED <<mode, pos, known, log, crashes>>
Crash == /\ mode # "down" /\ crashes < Crashes /\ crashes' = crashes + 1
         /\ mode' = "down" /\ known' = {} /\ pos' = 0
         /\ \E n \in (IF ~Keeps /\ mode = "replay" THEN pos ELSE synced)..Len(log) :
               log' = SubSeq(log, 1, n) /\ synced' = IF n < synced THEN n ELSE synced
         /\ UNCHANGED sent
Start == /\ mode = "down" /\ mode' = "replay"
         /\ UNCHANGED <<pos, known, log, synced, sent, crashes>>
Read == /\ mode = "replay" /\ pos < Len(log) /\ pos' = pos + 1 /\ known' = Took(log[pos + 1])
        /\ UNCHANGED <<mode, log, synced, sent, crashes>>
ReadAll == /\ mode = "replay" /\ pos = Len(log) /\ mode' = "finish"
           /\ UNCHANGED <<pos, known, log, synced, sent, crashes>>
Begun == {h \in 1..H : Has("unit", h) /\ ~Has("out", h)}
\* It is free to vote for another than the one it only held
Finish == /\ mode = "finish"
          /\ IF Finishes /\ Begun # {} THEN (\E h \in Begun : Out(h)) /\ UNCHANGED mode
             ELSE /\ mode' = "up" /\ UNCHANGED log
                  /\ known' = {e \in known : /\ e[1] = "peer" => Has("vote", 0)
                                             /\ e[1] = "unit" => Has("out", e[2])}
          /\ UNCHANGED <<pos, synced, sent, crashes>>
Own == \E v \in Versions : Make(v)
Step == Read \/ ReadAll \/ Finish \/ Start
Next == Own \/ Output \/ (\E v \in Versions : Hold(v) \/ Vote(v)) \/ Send \/ Crash \/ Step
Spec == Init /\ [][Next]_vars /\ WF_vars(Own) /\ WF_vars(Output) /\ WF_vars(Send) /\ WF_vars(Step)
\* No two units for one height, and no two votes
NoContradiction == \A s, t \in sent : s[1] = t[1] /\ s[2] = t[2] => s = t
\* Once it is through, it knows all that it has said
KnowsWhatItSaid == mode = "up" => sent \subseteq known
\* It goes on to its last unit
GoesOn == <>(\E v \in Versions : <<"unit", H, v>> \in sent)
\* Expected to be violated
NeverTwice == ~(mode = "replay" /\ crashes = 2 /\ pos > 0 /\ sent # {})
NeverFinishes == [][~(mode = "finish" /\ Len(log') > Len(log))]_vars
NeverVotesForOther == \A i, j \in 1..Len(log) : ~(i < j /\ log[i] = <<"peer", 0, 1>> /\ log[j] = <<"vote", 0, 2>>)
=============================================================================
