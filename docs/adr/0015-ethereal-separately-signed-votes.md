# ADR-0015: Ethereal Separately Signed Votes

## Status

Implemented; provisionally accepted by the owner on 2026-12-25, review to come.

The owner decided three parts on 2026-12-24: prevotes and commits are signed differently, the fault bound and quorum are defined once in `Config`, and a vote map admits new digests per voting member up to a share of the room. The fork rule and the size limits were not put to the owner as decisions.

## Context

Ethereal (`ethereal/src/main/java/com/hellblazer/delos/ethereal/`) exchanges three kinds of signed statements between members. A unit is created and signed by its creator. A prevote says that a member has accepted a unit's data and parents. A commit says that a member will output the unit.

Before this change, a prevote and a commit for the same unit were signed over the same bytes. A signature on one could therefore be presented as a signature on the other. The fork rule, which decides between two units at one height, counts commits. A count of commits is only evidence about honest members if a commit cannot be a prevote.

The fault bound and quorum were computed in several places from different formulas. The creator built units on f+2 parents, the DAG checked more than 2n/3, and the adder used (n-1)/3. On the earlier code a committee of five ordered no units in 60 rounds, and the DAG split at n = 8 and n = 10. Config now computes both values, and every part of Ethereal reads them from there.

Gossip responses were not bounded to what gRPC accepts by default (4 MiB), and the vote maps were not bounded per member. A response that is too large is refused, and a refused response is as large on the next attempt (commit d685d283).

## Decision

### Separate signing prefixes

A prevote is signed over `"ethereal.prevote:"` followed by the serialized `PreVote`. A commit is signed over `"ethereal.commit:"` followed by the serialized `Commit` (`Adder.PREVOTE`, `Adder.COMMIT`, `Adder.prevote`, `Adder.commit`). `Signer.sign(ByteString...)` concatenates its parts before signing, so the prefix is part of what is signed. `Adder.validate(SignedCommit)` and `Adder.validate(SignedPreVote)` check each signature with its own prefix.

A signature made for one kind therefore never verifies as the other. Members which sign with the prefixes and members which do not refuse each other's votes. A committee has to be upgraded together.

### Fork rule

Two units at the same creator and height are a fork. Equivocation is detected when a second, different unit arrives for a height (`Adder.propose`).

A unit is treated as one an honest member has committed only when more than f distinct members have sent a signed commit for it (`Adder.committedByAnHonestMember`, `commits.get(digest).size() > toleranceLevel`). The code comment states the basis: an honest member commits only after it has seen a quorum of prevotes for the unit, or was brought to commit by a member that had. The code comment states that the unit with more than f commits is the one every honest member will output at that height. Commits are only counted once their signatures verify under the commit prefix, or when they come from the member that made them (ADR-0024), so the count is not inflated by prevotes.

When a second unit at a height has more than f commits and the held unit is still in `PROPOSED`, `PREVOTED` or `WAITING_ON_ROUND`, the held unit is removed (`Adder.giveWay`). The new unit is then taken. If the held unit is already past that, the new unit is refused and `Equivocation` is thrown, so a unit that only faulty members commit is refused (`aForkWhichOnlyTheFaultyMemberCommitsIsRefused`).

A unit of a blacklisted creator is taken once more than f members have committed it. It is never prevoted by this member (`Adder.committedByAnHonestMember`, `withholdPrevote`).

A unit that is refused on arrival is not marked failed. A unit that was held and then fails is marked (`Adder.removeFailed`). The digest covers only the signature, so an altered copy of a good unit has the same digest. The marks are forgotten with their epoch.

### Fault bound and quorum from Config

`Config` defines the committee parameters once. The fault bound is `f = Context.toleranceLevel(nProc, bias)`, which is `(nProc - 1) / bias`. The quorum is `nProc - f`. `Config.toleranceLevel()` and `Config.quorum()` return them for a configuration. Config refuses a bias below 2 and sizes that `Dag.validate` rejects. For bias 3 those are the multiples of 3 from 6 on, and the check message names the valid sizes as `bias * f + 1` or `bias * f + 2`.

Each place that used the quorum reads it from Config: `Creator` (the number of parents of a unit), `Dag.isQuorum`, `Adder` (`quorum` and the parent count checked in `validateParents`), `Unit` (the level computed from parents), and the default `NoOpWeakThresholdKey`, which is sized by the same quorum.

With bias 3 and n = 4, the values match the previous ones. From n = 5 up, and for bias 2, they differ. Units that the previous code accepted or built can now be refused, so a committee must upgrade together.

### Size limits

A unit is refused when its serialized size exceeds `maxSize`, which CHOAM sets from the batch size, with a fixed overhead on the producer paths (`Producer`, `EtherealConsensusOracleFactory`). The size is checked on the signed part of the unit. If the unit is too large only because of a sequence number that the signature does not cover, its copies are not forgotten, since a copy without that number may be valid.

A vote is compared with a copy rebuilt from the fields it should have, so one with extra fields is refused. A digest whose length does not match the configured algorithm is refused (`aVoteForADigestOfAnotherSizeIsRefused`).

Votes of another epoch are refused before they are counted (`Adder.ofAnotherEpoch`).

Gossip responses are built within `Room` (`Room.java`):

the whole response is limited to `RESPONSE = 7 * 512 KiB`, which is 3,670,016 bytes and under gRPC's 4 MiB default;

votes within a response are limited to `VOTES = 1 MiB`;

each field carries 8 bytes of framing for its tag and length;

the first unit in a response is always taken, so a unit too large for any response is still sent alone.

Offers are shuffled, so a partner that refuses some items each time does not keep the rest out for good (`Room.offer`).

Each filter that names the votes a member holds is at most `VOTE_FILTER_BYTES = 160 KiB`, and its false-positive rate is set to fit that size (`Adder.voteFpr`). Each epoch a response answers carries two such filters, one for commits and one for prevotes, so at most 320 KiB per epoch.

### Vote map bounds

Prevote and commit maps hold, per digest, the members that voted for it. A digest whose unit is held, or which is already recorded, takes any vote. A digest that is not held is charged to the member whose vote first named it, and a member is charged for at most its share of the room, `MAX_COLLECTION_SIZE / nProc = 100,000 / nProc` (`Adder.Charges`). The cap is checked after the lookup, so votes for digests already in a map are not dropped by a full map.

A member's own votes are never evicted from the signature caches (`BoundedLRUCache` exempts entries whose source is this member). The caches hold `replayCacheSize` entries, which can be set from 1 to 1,000,000. The default is `4 * nProc^2 * epochLength`, but 10,000 at least and 1,000,000 at most: 10,000 was too few for the votes of 31 members in one epoch.

A charge is released when the unit arrives, and when the votes for a refused unit are forgotten. `Adder.close` clears the maps and the charges.

## Invariants

A change must keep these true.

1. A prevote signature does not verify as a commit, and a commit signature does not verify as a prevote.
2. A unit is treated as honestly committed only with the commits of more than f distinct members, each signed or got from its member (ADR-0024).
3. A unit of a blacklisted creator is never prevoted by this member.
4. The fault bound and quorum come from `Config` alone, and every quorum check in Ethereal uses the same numbers.
5. A digest that is not held costs its voter one unit of that voter's share, and a held digest never does.
6. A member's own votes are not evicted from the signature caches.
7. A response does not exceed `RESPONSE` bytes, except that its first unit is always taken, and its votes do not exceed `VOTES` bytes.
8. A vote of another epoch is not counted.

## Tests that would fail if an invariant broke

Invariant 1: `HostileMessageTest.aVoteOfOneKindIsNotTakenForTheOther`, which passes a prevote's signature as a commit and a commit's signature as a prevote, and asserts that neither is kept.

Invariant 2: `HostileMessageTest.aForkGivesWayOnlyToMoreCommitsThanCanBeFaulty`, `aForkWhichOnlyTheFaultyMemberCommitsIsRefused`, `aForkHeldGivesWayToTheOneTheOthersCommitted`.

Invariant 3: `HostileMessageTest.aBlacklistedMembersUnitIsTakenOnceTheOthersCommitIt`, `WithheldPrevoteTest.unitOfACreatorBlacklistedSinceIsNotPrevoted`.

Invariant 4: `QuorumTest.everyPartHasTheSameQuorum`, `QuorumTest.sizesBetween`, `QuorumTest.aUnitWithoutAQuorumOfParentsIsRefused`, `QuorumTest.aUnitWithAParentThatIsNotBelowItIsRefused`, `ethereal/.../linear/CommitteeSizeTest`, and the choam test `CommitteeSizesTest`.

Invariant 5: `VoteBoundsTest.aMemberNamesOnlyItsShareOfDigestsNotHeld`, `aVoteForARecordedDigestOrAHeldUnitAlwaysCounts`, `oneMembersVotesDoNotStopAnotherUnitFromBeingOutput`.

Invariant 6: `HostileMessageTest.aFloodOfVotesLeavesThisMembersOwnToOffer`.

Invariant 7: `ResponseSizeTest.aFloodOfVotesLeavesRoomForItsOwnVotesAndAUnit`, `allEpochsOfAResponseShareTheRoom`, `theFiltersNamingVotesAreBounded`, `aUnitTooLargeForAnyResponseIsStillSentAndNothingWithIt`.

Invariant 8: `HostileMessageTest.votesOfAnotherEpochAreNotTaken`.

The test uses signatures made by the real signing functions with each prefix. No test checks a signature made over a prefix that is neither of the two.

## Measurements

These were measured on earlier branches before the code was merged. They were not re-run for this ADR.

Quorum: with each site put back to the previous number, and all sites changed together, 41 of 47 quorum test runs failed. Changing the Creator alone failed 21 runs, `Dag.isQuorum` 14, the `Adder` counts 16, the parent count 12, the parent-not-below check 3, the level rule 14, and the default key 12.

Hostile input: on the draft before commit d6a9257d, 11 tests in `HostileMessageTest` failed without the fixes and passed with them.

Memory use of the vote maps was not measured.

## Consequences

Committees may now use any size that the bias admits, from five members up. The f+2 parent count and the fixed fault bound are gone. At n of five and up, units built under the previous parent count are refused, so a mixed committee cannot agree on units.

The prefixes change the bytes that every vote signature covers. A member that does not sign with the prefixes refuses all votes from members that do, and the reverse holds too.

A refused vote is not marked as received, so it is offered again on a later exchange.

A digest that is not held is charged to the first voter who named it, and each voter has one share. A held digest takes votes from any member.

## Upgrade effect

Every member of a committee must run the new prefixes and the new quorum together. Mixed committees refuse each other's votes. At n of five or more they may also disagree on which units are valid.

No `.proto` file changes in the commits listed below. The change is in the bytes that are signed and the rules applied to them.

## Alternatives considered

Same bytes for prevote and commit, as before. Rejected: a signature on one could be passed off as a signature on the other, so a count of commits could include prevotes. The commit message of d6a9257d records this.

A separate message type or field tag in the body instead of a prefix. Nothing in the repository says it was considered. Inferred: a prefix changes the signed bytes and leaves the message format alone.

Hard-coded quorum of `n - n/3`. Rejected by the owner, who held that different quorums are needed, so the value must come from `nProc` and `bias`.

Refusing committees above four members. Rejected by the owner.

Checking the vote cap before the lookup. Rejected: a full map then dropped votes for digests it already held, so one member voting for digests that do not exist could block the honest votes.

A global cap on new digests with no per-member share. Not the owner's choice; the owner approved a limit on new digests per voting member. Inferred reason: a global cap lets one member use up the room.

Offering votes and units in a fixed order in responses. Rejected. A partner that refuses some items every time could keep the rest out for good, so `Room.offer` shuffles each offer.

Refusing the unit of a blacklisted creator outright, as before. Rejected: other members output such a unit and build on it, so refusing it leaves this member without units the others have. The unit is now taken once more than f members commit it.

## References

Commits on this branch, oldest first:

- `09cf2ed3` fault bound and quorum taken from Config
- `55545233` new digests in the vote maps limited per voting member
- `d6a9257d` prevote and commit signed apart; refused units not marked failed; fixed unit shape; fork rule; own votes kept; failed units forgotten with their epoch
- `d685d283` gossip responses kept within what gRPC takes (`Room`)
- `46c77de6` cache size named for the response limit
- `afd75fbf` wire size of filters naming votes counted, and tested with full ones
- `8bc9a097` a waiting unit is kept until its epoch closes (see ADR-0014)

Code: `Adder.java` (`PREVOTE`, `COMMIT`, `prevote`, `commit`, `committedByAnHonestMember`, `giveWay`, `validateParents`, `Charges`, `voteFpr`, `VOTE_FILTER_BYTES`), `Room.java`, `Config.java` (`toleranceLevel`, `quorum`, `NoOpWeakThresholdKey` sizing), `Dag.java` (`isQuorum`), `Creator.java`, `BoundedLRUCache.java`.

Tests: `HostileMessageTest`, `VoteBoundsTest`, `ResponseSizeTest`, `QuorumTest`, `WithheldPrevoteTest`, `EquivocationDetectionTest`.

Related: ADR-0014 (window and epoch hand-over), ADR-0004 (CHOAM consensus design), ADR-0007 (Byzantine detection, which consumes the signals these checks raise).
