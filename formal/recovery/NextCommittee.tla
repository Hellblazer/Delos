--------------------------- MODULE NextCommittee ---------------------------
EXTENDS Naturals, FiniteSets, Sequences

\* Do two members choose the same next committee from the same ordered input
\* when they know different members and views? Each action is one ordered input,
\* read by both. Observer 1 knows all, observer 2 may have just restarted.
CONSTANTS Roster, Faulty, Majority, MaxNumber,
          Part,          \* "views": the choice of the view. "joins": the slate,
                         \* after all have proposed the same view. The two
                         \* share only the view chosen
          CountUnknown,  \* a view counts also if the observer does not know it
          RelayedJoins,  \* a join counts by who passed it on. FALSE: if the
                         \* observer can verify it by the members it knows
          EnoughRelays,  \* passed on by more than can be faulty. FALSE: by one
          Numbered       \* an older proposal does not replace a newer one
Observers == {1, 2}
Views == {1, 2}          \* in the order of their diadems
Joiners == {"x", "y"}    \* two of the members of the next committee
Keys == {"own", "forged"}
Correct == Roster \ Faulty
Faults == (Cardinality(Roster) - 1) \div 3
None == 0

VARIABLES knowsViews, knowsJoiners,  \* what observer 2 knows
          props, newest,             \* proposals held, and the newest ordered
          selected, relays, taken, closed
vars == <<knowsViews, knowsJoiners, props, newest, selected, relays, taken, closed>>
known == <<knowsViews, knowsJoiners>>

KnowsView(o, v) == o = 1 \/ v \in knowsViews
KnowsJoiner(o, j) == o = 1 \/ j \in knowsJoiners
Lists == IF Part = "views" THEN {<<>>, <<1>>, <<2>>, <<1, 2>>, <<2, 1>>}
         ELSE {<<1>>}
Nothing == [number |-> 0, list |-> <<>>]
In(l) == {l[i] : i \in 1..Len(l)}
Least(s) == CHOOSE v \in s : \A w \in s : v <= w

\* ViewAssembly.vote
Count(p, v) == Cardinality({m \in Roster : v \in In(p[m].list)})
Majorities(o, p) == {v \in Views : Count(p, v) >= Majority
                                   /\ (CountUnknown \/ KnowsView(o, v))}
LastOf(l, s) == LET at == {i \in 1..Len(l) : l[i] \in s}
                IN IF at = {} THEN None
                   ELSE l[CHOOSE i \in at : \A k \in at : k <= i]
Votes(p, s, v) == Cardinality({m \in Roster : LastOf(p[m].list, s) = v})
Choice(o, p) ==
  LET s == Majorities(o, p)
      ratified == {v \in s : Votes(p, s, v) >= Majority}
      most == {v \in s : \A w \in s : Votes(p, s, v) >= Votes(p, s, w)}
  IN IF s = {} THEN None ELSE IF ratified # {} THEN Least(ratified) ELSE Least(most)
Proposed(p) == {m \in Roster : p[m].number > 0}

Init == /\ knowsViews \in (IF Part = "views" THEN SUBSET Views ELSE {Views})
        /\ knowsJoiners \in (IF Part = "joins" THEN SUBSET Joiners ELSE {Joiners})
        /\ props = [o \in Observers |-> [m \in Roster |-> Nothing]]
        /\ newest = [m \in Roster |-> Nothing]
        /\ selected = [o \in Observers |-> None]
        /\ relays = {} /\ closed = FALSE
        /\ taken = [o \in Observers |-> [j \in Joiners |-> "none"]]

Merge(o, m, new) == IF ~Numbered \/ new.number > props[o][m].number
                    THEN [props[o] EXCEPT ![m] = new] ELSE props[o]

\* Views of m are ordered. All of the roster having proposed, a vote follows.
Order(m, new) ==
  /\ selected = [o \in Observers |-> None]
  /\ props' = [o \in Observers |-> Merge(o, m, new)]
  /\ newest' = IF new.number > newest[m].number
               THEN [newest EXCEPT ![m] = new] ELSE newest
  /\ selected' = [o \in Observers |-> IF Proposed(props'[o]) = Roster
                                      THEN Choice(o, props'[o]) ELSE None]
  /\ UNCHANGED <<known, relays, taken, closed>>
\* A correct member lists the views in the order it came to know them.
Propose(m) == \E l \in Lists :
  /\ newest[m].number < MaxNumber /\ (m \in Correct => l # <<2, 1>>)
  /\ Order(m, [number |-> newest[m].number + 1, list |-> l])
\* Anyone can have an old proposal ordered again. Of a member with number 2
\* the first is taken to have been empty, which is the worst for the choice.
Repeat(m) == newest[m].number = 2 /\ Order(m, [number |-> 1, list |-> <<>>])

\* The end of an epoch, with a vote once a majority has proposed.
Epoch == /\ selected = [o \in Observers |-> None]
         /\ selected' = [o \in Observers |->
              IF Cardinality(Proposed(props[o])) >= Majority
              THEN Choice(o, props[o]) ELSE None]
         /\ UNCHANGED <<known, props, newest, relays, taken, closed>>

\* A join of j is ordered, passed on by m. One ordered before the choice is
\* dropped by all. Correct members pass on only what they have verified.
Join(m, j, k) ==
  /\ Part = "joins" /\ ~closed /\ <<m, j, k>> \notin relays
  /\ \A o \in Observers : selected[o] # None
  /\ m \in Correct => k = "own"
  /\ relays' = {r \in relays : ~(r[1] = m /\ r[2] = j)} \cup {<<m, j, k>>}
  /\ taken' = [o \in Observers |->
       IF taken[o][j] # "none" THEN taken[o]
       ELSE LET by == Cardinality({r \in relays' : r[2] = j /\ r[3] = k})
                counts == IF RelayedJoins
                          THEN by > (IF EnoughRelays THEN Faults ELSE 0)
                          ELSE k = "own" /\ KnowsJoiner(o, j)
            IN IF counts THEN [taken[o] EXCEPT ![j] = k] ELSE taken[o]]
  /\ UNCHANGED <<known, props, newest, selected, closed>>
\* Epochs are counted from the choice on, and then the slate is closed.
Close == /\ Part = "joins" /\ ~closed /\ \A o \in Observers : selected[o] # None
         /\ closed' = TRUE
         /\ UNCHANGED <<known, props, newest, selected, relays, taken>>

Next == \/ \E m \in Roster : Propose(m) \/ Repeat(m)
        \/ \E m \in Roster, j \in Joiners, k \in Keys : Join(m, j, k)
        \/ Epoch \/ Close
Spec == Init /\ [][Next]_vars

TypeOK == /\ selected \in [Observers -> Views \cup {None}]
          /\ taken \in [Observers -> [Joiners -> Keys \cup {"none"}]]
SameView == selected[1] = selected[2]
SameSlate == closed => taken[1] = taken[2]
GenuineKeys == \A o \in Observers, j \in Joiners : taken[o][j] # "forged"
NewestCounts == \A o \in Observers, m \in Roster : props[o][m] = newest[m]
\* A correct member has found the view chosen.
FoundByCorrect == \A o \in Observers : selected[o] # None =>
                    \E m \in Correct : selected[o] \in In(props[o][m].list)
\* Expected to fail: a full slate is reached, and so is a split vote.
NeverFull == ~(closed /\ \A j \in Joiners : taken[2][j] = "own")
NeverSplit == selected[1] = None \/
  Votes(props[1], Majorities(1, props[1]), selected[1]) >= Majority
=============================================================================
