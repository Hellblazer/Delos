------------------------- MODULE DelegationForks -------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
(* Rotations of one delegate that exclude each other, all signed by whoever had the key, and which of them the       *)
(* replicas of the delegate end with. The log of the delegator gives the order of the seals. KERI: a delegated       *)
(* rotation takes the place of the latest one that was seen, if it was sealed later. Earlier ones stay. What was      *)
(* seen when differs between replicas. Rules:                                                                         *)
(*  arrival  as KERI, by what the replica has now                                                                     *)
(*  order    as KERI, by the seals: the earlier one stays if what follows it was sealed before the other one          *)
(*  later    where two logs part, the one that was sealed later counts, whatever follows the other                    *)
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS Replicas, Rule,
          Contradicts,  \* the delegator seals what follows a rotation that it has sealed a replacement of
          Drops         \* how often a rotation of the delegator takes seals out

(* f, h and k follow the inception, g follows f, m follows g, l follows h *)
Events == {"f", "g", "h", "k", "l", "m"}
Path == [f |-> <<"f">>, h |-> <<"h">>, k |-> <<"k">>, g |-> <<"f", "g">>, l |-> <<"h", "l">>, m |-> <<"f", "g", "m">>]

VARIABLES seals, logs, drops
vars == <<seals, logs, drops>>

SealedIn(s, e) == \E i \in 1..Len(s) : s[i] = e
Place(e) == CHOOSE i \in 1..Len(seals) : seals[i] = e

Min(a, b) == IF a < b THEN a ELSE b

(* The part of a log that counts: up to the first event without a seal *)
Counted(c) == LET n == CHOOSE i \in 0..Len(c) : /\ \A j \in 1..i : SealedIn(seals, c[j])
                                                /\ i = Len(c) \/ ~SealedIn(seals, c[i + 1])
              IN SubSeq(c, 1, n)

Common(c, d) == CHOOSE n \in 0..Min(Len(c), Len(d)) : /\ \A j \in 1..n : c[j] = d[j]
                                                      /\ n = Min(Len(c), Len(d)) \/ c[n + 1] # d[n + 1]

(* The delegator's own view: it knows what it has sealed, and applies KERI's rule in that order *)
RECURSIVE Own(_)
Own(s) == IF s = <<>> THEN <<>>
          ELSE LET c == Own(SubSeq(s, 1, Len(s) - 1))
                   p == Path[s[Len(s)]]
               IN IF SubSeq(p, 1, Len(p) - 1) = c \/ (Len(p) = Len(c) /\ SubSeq(p, 1, Len(p) - 1) = SubSeq(c, 1, Len(c) - 1))
                  THEN p ELSE c

FollowedBefore(c, n, other) == Len(c) > n /\ Place(c[n + 1]) < Place(other)

(* Whether a log c, of which the first n - 1 events are those of d too, gives way to d *)
GivesWay(c, d, n) ==
    CASE Rule = "arrival" -> Len(c) = n /\ Place(d[n]) > Place(c[n])
      [] Rule = "later"   -> Place(d[n]) > Place(c[n])
      [] Rule = "order"   -> IF Place(d[n]) > Place(c[n]) THEN ~FollowedBefore(c, n, d[n])
                                                          ELSE FollowedBefore(d, n, c[n])

Merge(stored, offered) ==
    LET c == Counted(stored)
        d == Counted(offered)
        n == Common(c, d)
    IN IF n = Len(d) THEN c
       ELSE IF n = Len(c) THEN d
       ELSE IF GivesWay(c, d, n + 1) THEN d ELSE c

Init == seals = <<>> /\ logs = [r \in Replicas |-> <<>>] /\ drops = 0

Seal(e) == /\ ~SealedIn(seals, e)
           /\ drops = Drops \/ Len(seals) < 5
           /\ \/ Contradicts
              \/ Len(Path[e]) = 1
              \/ LET p == Path[e] IN Common(p, Own(seals)) >= Len(p) - 1
           /\ seals' = Append(seals, e)
           /\ UNCHANGED <<logs, drops>>

(* The rotation of the delegator takes out what whoever had its key has sealed *)
Drop(n) == /\ drops < Drops
           /\ n < Len(seals)
           /\ seals' = SubSeq(seals, 1, n)
           /\ drops' = drops + 1
           /\ UNCHANGED logs

(* Someone gives a replica a log that he has *)
Inject(r, e) == /\ logs' = [logs EXCEPT ![r] = Merge(@, Path[e])]
                /\ logs' # logs
                /\ UNCHANGED <<seals, drops>>

Gossip(r, s) == /\ logs' = [logs EXCEPT ![r] = Merge(@, logs[s])]
                /\ logs' # logs
                /\ UNCHANGED <<seals, drops>>

Next == \/ \E e \in Events : Seal(e)
        \/ \E n \in 0..Cardinality(Events) : Drop(n)
        \/ \E r \in Replicas, e \in Events : Inject(r, e)
        \/ \E r, s \in Replicas : Gossip(r, s)

Spec == Init /\ [][Next]_vars

(* When gossip brings no replica anything, all have the same *)
Together == (\A r, s \in Replicas : Merge(logs[r], logs[s]) = logs[r]) => \A r, s \in Replicas : logs[r] = logs[s]

(* A rotation that was followed before the other was sealed is not undone: whoever has an old key gains nothing *)
FollowedStays == [][\A r \in Replicas : \A n \in 1..Len(logs[r]) :
                      (/\ drops' = drops
                       /\ Len(logs[r]) > n
                       /\ Counted(logs[r]) = logs[r]
                       /\ Len(logs'[r]) >= n
                       /\ logs'[r][n] # logs[r][n]
                       /\ \A j \in 1..(n - 1) : logs'[r][j] = logs[r][j])
                      => Place(logs[r][n + 1]) > Place(logs'[r][n])]_vars

(* The replicas do not go on changing for ever. Two logs always settle, three could go round *)
Settles == <>[][FALSE]_logs
==========================================================================
