------------------------------ MODULE SeatKeys ------------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* One member through changes of the view, that can crash between any two steps.
\* Does it still have the key by which the next committee knows it?
\* Keys and logs are synced as they are written, the block store only by Sync.
EXTENDS Naturals, Sequences, FiniteSets
CONSTANTS Last, Crashes,
          SyncFirst,   \* the store is synced before a new key is made
          TrimAll      \* on entering a view all keys but the newest go. FALSE: those offered in this view stay
VARIABLES keys, logs, disk,   \* on disk. disk is the view of the last synced block
          view, next, pc,     \* in memory
          given,              \* the keys the member has offered in each view
          named,              \* the key that the block of each view names, 0 if there is none yet
          seat,               \* how it came out: "", "yes", "no"
          started,            \* the keys that a log was started with, one entry for each log
          made, crashes
vars == <<keys, logs, disk, view, next, pc, given, named, seat, started, made, crashes>>
Views == 0..Last
In(s) == {s[i] : i \in 1..Len(s)}
Newest(s) == s[Len(s)]
Init == /\ keys = <<2>> /\ logs = {0} /\ disk = 0 /\ view = 0 /\ next = 2 /\ pc = "run"
        /\ given = [v \in Views |-> {}] /\ named = [v \in Views |-> IF v = 0 THEN 1 ELSE 0]
        /\ seat = [v \in Views |-> IF v = 0 THEN "yes" ELSE ""] /\ started = <<1>> /\ made = 2 /\ crashes = 0
Offer == /\ pc = "run" /\ view < Last /\ named[view + 1] = 0 /\ given' = [given EXCEPT ![view] = @ \cup {next}]
         /\ UNCHANGED <<keys, logs, disk, view, next, pc, named, seat, started, made, crashes>>
\* The committee ends the view, whether or not this member runs. It has had one of the keys offered
End(v) == /\ v < Last /\ named[v + 1] = 0 /\ named[v] # 0
          /\ \E k \in given[v] : named' = [named EXCEPT ![v + 1] = k]
          /\ UNCHANGED <<keys, logs, disk, view, next, pc, given, seat, started, made, crashes>>
Store == /\ pc = "run" /\ view < Last /\ named[view + 1] # 0 /\ view' = view + 1 /\ pc' = "rotate"
         /\ disk' = IF SyncFirst THEN view + 1 ELSE disk
         /\ UNCHANGED <<keys, logs, next, given, named, seat, started, made, crashes>>
Flush == /\ pc # "down" /\ disk < view /\ disk' = view
         /\ UNCHANGED <<keys, logs, view, next, pc, given, named, seat, started, made, crashes>>
NewKey == /\ made' = made + 1 /\ keys' = Append(keys, made + 1) /\ next' = made + 1
Rotate == /\ pc = "rotate" /\ NewKey /\ pc' = "take"
          /\ UNCHANGED <<logs, disk, view, given, named, seat, started, crashes>>
Without(s, k) == SelectSeq(s, LAMBDA x : x # k)
Take == /\ pc \in {"take", "retake"}
        /\ LET k == named[view]
               can == view \in logs \/ k \in In(keys)
           IN /\ seat' = [seat EXCEPT ![view] = IF can THEN "yes" ELSE "no"]
              /\ logs' = IF can THEN logs \cup {view} ELSE logs
              /\ started' = IF can /\ view \notin logs THEN Append(started, k) ELSE started
              /\ keys' = Without(keys, k)
        /\ pc' = IF pc = "take" THEN "enter" ELSE "reenter"
        /\ UNCHANGED <<disk, view, next, given, named, made, crashes>>
Enter == /\ pc \in {"enter", "reenter"} /\ disk' = view /\ logs' = logs \cap {view}
         /\ keys' = IF Len(keys) <= 1 THEN keys
                    ELSE SelectSeq(keys, LAMBDA x : x = Newest(keys) \/ (~TrimAll /\ x \in given[view]))
         /\ pc' = IF pc = "reenter" /\ next = named[view] THEN "spare" ELSE "run"
         /\ UNCHANGED <<view, next, given, named, seat, started, made, crashes>>
Spare == /\ pc = "spare" /\ NewKey /\ pc' = "run"
         /\ UNCHANGED <<logs, disk, view, given, named, seat, started, crashes>>
Crash == /\ pc # "down" /\ crashes < Crashes /\ crashes' = crashes + 1 /\ pc' = "down"
         /\ UNCHANGED <<keys, logs, disk, view, next, given, named, seat, started, made>>
Restart == /\ pc = "down" /\ view' = disk
           /\ IF keys = <<>> THEN NewKey ELSE next' = Newest(keys) /\ UNCHANGED <<keys, made>>
           /\ pc' = "retake"
           /\ UNCHANGED <<logs, disk, given, named, seat, started, crashes>>
Next == Offer \/ Store \/ Flush \/ Rotate \/ Take \/ Enter \/ Spare \/ Crash \/ Restart \/ \E v \in Views : End(v)
Spec == Init /\ [][Next]_vars
\* It gets its seat whenever the committee names a key that it offered
AlwaysSeated == \A v \in Views : seat[v] # "no"
\* A key never starts two logs, as the member could contradict what it signed
OneLog == \A i, j \in 1..Len(started) : i # j => started[i] # started[j]
=============================================================================
