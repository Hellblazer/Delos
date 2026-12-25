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
