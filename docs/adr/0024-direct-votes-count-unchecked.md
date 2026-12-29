# ADR-0024: A vote that comes from its own member counts before its signature is checked

## Status

Proposed on 2026-12-28.

## Context

Each member of an Ethereal committee signs a prevote and a commit for each unit, and each other member checked every one. In a committee of 13 that writes, and in an idle one of 31, half of the processor time went to these checks. Since members send their votes to all others at once, nearly every vote arrives over the connection of the member that cast it, and that connection already proves who that is. The signature is needed only to show the vote to a third member.

## Decision

1. A vote whose source is the member at the other end of the connection counts at once. Its signature is not checked, and it is kept as unproven (`Adder.updateFrom(Missing, short)`, `Adder.unproven`). A signature larger than any that the algorithms make is checked at once, so that nobody can fill the memory of others with them.
2. A vote that comes from any other member is checked before it counts, as before.
3. An unproven vote is not passed on before its signature is checked. That is done when another member lacks the vote and it came at least `Config.passOnAfter` ago, 250 ms by default. A vote that has just come is on its way to the others too. If the signature is not valid, the vote still counts here, since its member did cast it, and it is never offered or checked again.
4. A vote counts once for its source and unit, whichever way it came.
5. A member that commits a unit, and has given no prevote at that creator and height, gives its prevote for this unit too. It is written to the consensus log before the commit. It does not do so for a unit of a creator that it has blacklisted.

Rule 5 is needed because of rule 1. A member withholds its prevote from a unit whose data it cannot vouch for. Faulty members can bring it to commit that unit with votes that it cannot show to the others. These then lack one prevote, and the unit of an honest member might never be output by them. In a committee of seven, two faulty members and two that withhold are enough for that. It remains one prevote for each creator and height, so two units at one height still cannot both get a quorum.

The indexes of the members come from `Config.Builder.setSeats`. `Producer` sets them only where the connections prove the identity of the other in both directions (`ClientIdentity.isProven`): with MTLS and a validator of the certificates, and within one process. In an enclave the caller names itself, so there every vote is checked. Without seats every vote is checked.

A member's own votes are signed, logged and synced as before. The signatures of units, epoch proofs and blocks are checked as before.

## Consequences

Two members without a connection between them get the votes of each other through the others, and later by the wait of rule 3. One between them passes on those that it has. A vote that did not reach it before it output the unit it no longer asks for, see ADR-0014.

Faulty members can make one honest member output a unit with votes that no other member can be shown. The others get there with the votes of the honest members, which each of them can show: an honest member commits a unit once more than f have.

A vote with a signature that is not valid stays named in what a member says it has. The sums over the votes of its level (`Have`) then stay different from those of members that lack it, so a faulty member can take away what the sums save there. That costs time only.

There is a limit to that. An epoch is dropped after `epochsHeld` later ones. If up to f members have dropped an epoch, the commit of one of them for some unit never reached any member that still holds the epoch, and these do not have a quorum of prevotes for the unit either, then members that are behind in that epoch lack one commit. It takes someone that keeps the messages of one honest member from all that are behind, for all these epochs, and f faulty members besides. Once more than f members are past the epoch by as much, those behind take its order from them. Until then they wait.

An identity key is now enough to cast the vote of its member at whoever it connects to, where the consensus key was needed before. That holds too for a key that was replaced, as long as the other has not learned of it.

## Measurements

One run each with 25 ms added to each call, all members in one process on 15 cores, each member writing.

| Members | Checks per direct vote, passed on at once | after 250 ms | Cores before | after | ms per write before | after |
|---|---|---|---|---|---|---|
| 4 | 0.53 | 0 | 0.5 | 0.4 | 670 | 670 |
| 7 | 0.87 | 0 | 1.1 | 0.7 | 860 | 750 |
| 13 | 0.99 | 0 | 3.8 | 2.2 | 1020 | 960 |
| 31 | 0.98 | 0.0001 | 13.7 | 12.1 | 2510 | 1400 |

## Invariants

1. A vote without a valid signature counts only at a member that got it from its source.
2. A vote is passed on only if its signature is valid.
3. A member gives at most one prevote at each creator and height. It gives one before its commit there, unless it has blacklisted the creator.

## Tests

`DirectVotesTest`: `countsWithoutACheckOnlyFromItsOwnMember`, `onlyFromTheMemberThatHasTheSeat` and `aLargeSignatureIsChecked` (invariant 1), `whatCannotBeShownIsNotPassedOnAndCheckedOnce` (2), `aNewVoteIsLeftToItsOwnMemberToSend`, `givesOnePrevoteAtAHeight`, `prevotesOnceAndBeforeItsCommit`, `oneThatCommitsGivesItsPrevoteToo` and `HostileMessageTest.aBlacklistedMembersUnitIsTakenOnceTheOthersCommitIt` (3), and `thoseCutOffComeAlongWithoutTheVotesOfLiars`.
