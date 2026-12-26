---------------------------- MODULE SignedNotes ----------------------------
EXTENDS Naturals, Sequences

\* Can one member of a committee sign two blocks for one height if it crashes
\* between any two steps? One view, one key. A crash loses memory and any part
\* of the end of the log that was not synced. After a restart the member goes
\* through the view again and may be led to a different block at any height.
CONSTANTS H, Blocks, MaxCrashes, MaxDamage,
          SyncFirst,    \* sync the log before a reply leaves (Ethereal.Processor)
          CheckNotes,   \* ConsensusNotes.maySign refuses a different block
          RefuseDamaged \* no seat when a part of the log that was synced is bad

VARIABLES log, synced,           \* on disk, the first `synced` entries for good
          up, before, height, differs, offered, reply,  \* in memory
          sent,                  \* what others may have seen, kept for ever
          early,                 \* something was sent before it was on disk
          crashes, damages, seat
vars == <<log, synced, up, before, height, differs, offered, reply, sent,
          early, crashes, damages, seat>>
mem == <<up, before, height, differs, offered, reply>>

Statements == (1..H) \X Blocks
Entries(s) == {s[i] : i \in 1..Len(s)}
Durable == Entries(SubSeq(log, 1, synced))

Init == /\ log = <<>> /\ synced = 0 /\ up = TRUE /\ before = {}
        /\ height = 0 /\ differs = FALSE /\ offered = {} /\ reply = {}
        /\ sent = {} /\ early = FALSE /\ crashes = 0 /\ damages = 0 /\ seat = TRUE

\* Producer.sign. `before` has the notes from before the restart only.
Sign(b) ==
  /\ up /\ seat /\ height < H
  /\ LET h == height + 1
         noted == {s \in before : s[1] = h}
         may == \/ ~CheckNotes
                \/ ~differs /\ (noted = {} \/ <<h, b>> \in noted)
     IN /\ height' = h
        /\ differs' = (differs \/ (CheckNotes /\ ~may))
        /\ offered' = IF may THEN offered \cup {<<h, b>>} ELSE offered
        /\ log' = IF may /\ <<h, b>> \notin before
                  THEN Append(log, <<h, b>>) ELSE log
  /\ UNCHANGED <<synced, up, before, reply, sent, early, crashes, damages, seat>>

\* A reply to a peer is put together, then the log is synced, then it leaves.
Compose == /\ up /\ reply = {} /\ \E r \in SUBSET offered : r # {} /\ reply' = r
           /\ UNCHANGED <<log, synced, up, before, height, differs, offered,
                          sent, early, crashes, damages, seat>>
Sync == /\ up /\ synced < Len(log) /\ synced' = Len(log)
        /\ UNCHANGED <<log, mem, sent, early, crashes, damages, seat>>
Send == /\ up /\ reply # {} /\ (SyncFirst => reply \subseteq Durable)
        /\ sent' = sent \cup reply /\ reply' = {}
        /\ early' = (early \/ ~(reply \subseteq Durable))
        /\ UNCHANGED <<log, synced, up, before, height, differs, offered,
                       crashes, damages, seat>>

Crash == /\ up /\ crashes < MaxCrashes /\ crashes' = crashes + 1
         /\ \E n \in synced..Len(log) : log' = SubSeq(log, 1, n)
         /\ up' = FALSE /\ before' = {} /\ height' = 0 /\ differs' = FALSE
         /\ offered' = {} /\ reply' = {}
         /\ UNCHANGED <<synced, sent, early, damages, seat>>

\* The disk loses entries that had been synced. Later whole records tell of it.
Damage == /\ ~up /\ damages < MaxDamage /\ synced > 0
          /\ damages' = damages + 1
          /\ \E n \in 0..(synced-1) : log' = SubSeq(log, 1, n) /\ synced' = n
          /\ seat' = (seat /\ ~RefuseDamaged)
          /\ UNCHANGED <<mem, sent, early, crashes>>

Restart == /\ ~up /\ up' = TRUE /\ before' = Entries(log) /\ synced' = Len(log)
           /\ UNCHANGED <<log, height, differs, offered, reply, sent, early,
                          crashes, damages, seat>>

Next == (\E b \in Blocks : Sign(b)) \/ Compose \/ Sync \/ Send \/ Crash
        \/ Damage \/ Restart \/ UNCHANGED vars
Spec == Init /\ [][Next]_vars

TypeOK == /\ Entries(log) \subseteq Statements /\ synced \in 0..Len(log)
          /\ sent \subseteq Statements /\ height \in 0..H
DurableBeforeSend == ~early
NoContradiction == \A s, t \in sent : s[1] = t[1] => s = t
\* Expected to fail, to show that the runs of interest are reached.
NeverRefuses == ~differs
NeverSendsAfterCrash == ~(crashes = MaxCrashes /\ up /\ reply # {} /\ sent # {})
=============================================================================
