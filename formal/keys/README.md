# Can a stolen key lead a replica to other keys?

[KeyHistory.tla](KeyHistory.tla) has the key events of one identifier, which replicas get in any order. The controller makes one chain of interactions and rotations. A thief has one of its keys and signs interactions with it, after any event for which that key is in force.

**Result.** The keys that a replica has for the identifier are always those of the controller (OnlyOwnKeys), it never goes back to earlier ones (NeverBack), and it adds nothing that was signed with a key no longer in force (RetiredKeys). The thief can have false interactions accepted while its key is in force. A rotation supersedes them.

A replica gets every rotation of the controller (GetsRotations) if a rotation is taken together with the interactions it follows (WholeChain). Otherwise one false interaction is enough to keep a replica on the old keys for good: it refuses the controller's interaction at that place, and then the rotation that follows it.

| Configuration | Changed | Result |
|---|---|---|
| KeysFirstStolen, KeysSecondStolen | the thief has the first key, or the second | OnlyOwnKeys, NeverBack and RetiredKeys hold |
| KeysNoThief | no thief | the same hold, and replicas get every rotation (GetsRotations) |
| KeysChain, KeysChainLater, KeysChainThree | the first key stolen, the second, or the first with three false events | GetsRotations holds |
| KeysChainSafe, KeysChainSafeLater | two replicas, the first key stolen or the second | OnlyOwnKeys, NeverBack and RetiredKeys hold |
| KeysStuck, KeysStuckOne | a rotation is taken by itself only | GetsRotations is violated |
| KeysNextStolen | the thief has the next key as well | OnlyOwnKeys is violated |
| KeysAnySupersedes | an interaction supersedes later events too | NeverBack is violated |
| KeysReachForged, KeysReachSuperseded | | show a false interaction in a log, and a rotation that takes some out |

Up to five events by the controller after the inception, three by the thief, and two replicas. GetsRotations is checked for one replica when there is a thief, as the replicas do not affect each other here.

Java at `261a527e`, in Stereotomy: TakeChain is `KeyEventProcessor.recovery`, the rule in [ADR-0018](../../docs/adr/0018-key-history-rules.md). Fits is `KeyEventProcessor.admit` and `process`, with the coordinates that two conflicting events can share. That a rotation needs the next key is `Validator.validateKeyEventData`, which compares the digest in the last establishment event.

Assumed: signatures and digests cannot be forged, and the controller makes one chain. A controller that signs two rotations for one place is not in the model. Neither are witnesses, delegation (below), attachments, and how Thoth stores the events and brings them to the replicas. The chain that TakeChain needs is assumed to reach the replica in one piece.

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

Left out: how receipts travel. For changes of the witnesses see below.

# What if a rotation changes the witnesses?

[WitnessChange.tla](WitnessChange.tla) has two rotations for the same place in the log, each naming its own witnesses. One is by the controller, and one by a thief that has the next keys.

**Result.** If only the witnesses that a rotation names are counted, both can be witnessed, and the thief can name witnesses of its own. That is the rule of KERI, and its [specification](https://trustoverip.github.io/kswg-keri-specification/) says so, in the part on live attacks: witnesses do not protect against a stolen next key. Stereotomy follows it. If the witnesses so far were counted as well, only one of two rotations could be witnessed.

| Configuration | Counted | Result |
|---|---|---|
| ChangeNewOnly | the witnesses named, all of the thief's its own | OnlyOne is violated |
| ChangeNewPartly | the same, and each rotation replaces only some | OnlyOne is violated |
| ChangeBoth, ChangeBothPartly | those named and those so far | OnlyOne holds |
| ChangeOldOnly | those so far | OnlyOne holds |
| ChangeReachFirst, ChangeReachThief | those named and those so far | show each of the two rotations witnessed |

There are four witnesses so far, one of which lies, and three receipts are needed.

# When does an event of a delegated identifier count?

A delegated identifier has its keys, and a delegator that seals its inception and rotations in the delegator's own log. Two rotations of a delegate can follow the same event, for example if somebody has stolen its next key. Three models look at the rules in [ADR-0018](../../docs/adr/0018-key-history-rules.md).

**Result.** If events count only with their seal, nobody else can make a delegate (NoOutsider), and every replica ends with the rotation of the controller (OwnInTheEnd). In [Delegation.tla](Delegation.tla) this holds also if the delegator was tricked into sealing the thief's rotation first, once it seals the controller's.

[DelegationSeals.tla](DelegationSeals.tla) has a thief with the current key of the delegator as well, who signs one false interaction with seals. The delegator's next rotation takes it out. All that was sealed in it then has to stop counting (CleanAfter, OutsiderGone), so a replica has to look for the seals again each time and not only when it takes the event.

[DelegationForks.tla](DelegationForks.tla) has six rotations of one delegate on three branches. Of two that follow the same event, the one sealed later counts, unless the other had a follower that was sealed before that. Replicas that tell each other their logs then end with the same one (Together) and stop changing (Settles), and an old key cannot undo a rotation that the delegate has gone on from (FollowedStays).

| Configuration | Changed | Result |
|---|---|---|
| DelegSeal, DelegRecovers | the seals are needed, and the delegator is tricked or not | all hold |
| DelegNoSeal, DelegNoSealStolen | an event counts without a seal | NoOutsider is violated, and OwnInTheEnd |
| DelegDrops | an event that comes before its seal is dropped for good | OwnInTheEnd is violated |
| DelegTricked | a sealed rotation is never replaced | OwnInTheEnd is violated |
| DelegReachStolen | | shows the thief's rotation in a log for a while |
| SealsBoth, SealsTwice | the false interaction seals one rotation, or two in a row | all hold |
| SealsNotRechecked | the seal is looked for only once | OutsiderGone is violated |
| SealsNotReplaced | a rotation whose seal is gone does not give way | OwnInTheEnd is violated |
| SealsTwiceLatest | it gives way only if it is the latest | OwnInTheEnd is violated |
| SealsReach | | shows a replica that has taken a false event for a while |
| ForksOrder, ForksOrder3 | two replicas, or three. The delegator's rotation takes seals out once | all three hold |
| ForksArrival | what a replica has when the later rotation comes decides, as in KERI | Together is violated |
| ForksLater | the later seal always counts | Together and Settles hold |
| ForksLaterOldKey | the same | FollowedStays is violated |
| ForksOrderContradicts | the delegator seals a follower of a rotation that it has replaced | Settles is violated |

ForksOrderContradicts is the limit that ADR-0018 accepts: a delegator that contradicts itself can keep the replicas of that delegate from agreeing.

Java at `29553ead`: GivesWay is `KeyEventProcessor.givesWay` in Stereotomy, Counted and Counts are `SealedLogs.counted` in Thoth. `DelegationSealTest`, `DelegationForkTest` and `DelegationSealDhtTest` test the rules in Java.

Assumed: signatures and digests cannot be forged, the log of the delegator reaches every replica in the end, and an event that came before its seal is offered again. A rotation is sealed once: sealing it once more, which makes it the later one, is not in the models. Neither are delegates that delegate in turn, and the interactions of the delegate.
