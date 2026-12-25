# Can a stolen key lead a replica to other keys?

[KeyHistory.tla](KeyHistory.tla) has the key events of one identifier, which replicas get in any order. The controller makes one chain of interactions and rotations. A thief has one of its keys and signs interactions with it, after any event for which that key is in force.

**Result.** The keys that a replica has for the identifier are always those of the controller (OnlyOwnKeys), it never goes back to earlier ones (NeverBack), and it adds nothing that was signed with a key no longer in force (RetiredKeys). The thief can have false interactions accepted while its key is in force. A rotation supersedes them.

| Configuration | Changed | Result |
|---|---|---|
| KeysFirstStolen, KeysSecondStolen | the thief has the first key, or the second | OnlyOwnKeys, NeverBack and RetiredKeys hold |
| KeysNoThief | no thief | the same hold, and replicas get every rotation (GetsRotations) |
| KeysNextStolen | the thief has the next key as well | OnlyOwnKeys is violated |
| KeysAnySupersedes | an interaction supersedes later events too | NeverBack is violated |
| KeysReachForged, KeysReachSuperseded | | show a false interaction in a log, and a rotation that takes some out |

Up to four events by the controller after the inception, two by the thief, and two replicas.

Java at `0149f59e`, in Stereotomy: Fits is `KeyEventProcessor.admit` and `process`, with the coordinates that two conflicting events can share. That a rotation needs the next key is `Validator.validateKeyEventData`, which compares the digest in the last establishment event.

Assumed: signatures and digests cannot be forged, and the controller makes one chain. A controller that signs two rotations for one place is not in the model. Neither are witnesses, delegation, attachments, and how Thoth stores the events and brings them to the replicas. GetsRotations is checked without a thief only.

# How many witnesses does an event need?

[Witnesses.tla](Witnesses.tla) has the witnesses of an identifier, some of which lie, and a controller that can be a thief and sign two different events for the same place in the log. An event is witnessed once enough witnesses have given a receipt for it.

**Result.** With n witnesses of which f lie, two different events are never both witnessed (OnlyOne) if more than (n + f)/2 receipts are needed. An event that has no rival is always witnessed (Comes) if at most n − f are needed. Both are possible only if n is more than 3f. With four witnesses and one that lies, three receipts do both. With three witnesses and one that lies no number does: two receipts let both events through, and three let the liar stop everything.

An honest witness has to give one receipt for a place, for what it saw first, and has to remember that across a crash.

| Configuration | Changed | Result |
|---|---|---|
| WitnessFour, WitnessFourComes | four witnesses, three receipts | OnlyOne holds, and Comes |
| WitnessTwoOfFour | two receipts | OnlyOne is violated |
| WitnessThreeLow | three witnesses, two receipts | OnlyOne is violated |
| WitnessThreeHigh, WitnessThreeStops | three witnesses, three receipts | OnlyOne holds, Comes is violated |
| WitnessAnySeen | an honest witness gives receipts for both events | OnlyOne is violated |
| WitnessForgets | it forgets what it saw in a crash | OnlyOne is violated |
| WitnessBothSplit | the controller signs both events | Comes is violated, as the honest witnesses can be split |
| WitnessReach | | shows a witnessed event |

This is the rule that a collection of receipts has to keep. Delos has no complete one yet. In Stereotomy at `0149f59e`, Witnessed is `KerlValidator.validateWitnessEndorsements` and `KeyEventVerifier.verifyEndorsements`, which count each place in the list of witnesses once, for a signature over the event itself.

Left out: changes of the witnesses, and how receipts travel.
