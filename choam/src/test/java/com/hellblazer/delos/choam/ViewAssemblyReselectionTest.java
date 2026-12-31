/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.fsm.Reconfiguration;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.ImmutablePendingViews;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.SecureRandom;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * The next committee when so many of the members chosen for it are dead that it cannot be formed. The group has more
 * members than a committee has seats, so there are others to choose. Four seats, and three keys are needed.
 *
 * @author hal.hildebrand
 */
public class ViewAssemblyReselectionTest {
    private static final int GROUP = 12;

    private final Digest                      diadem     = DigestAlgorithm.DEFAULT.getOrigin().prefix("view");
    private final Digest                      nextViewId = DigestAlgorithm.DEFAULT.getOrigin().prefix("next view");
    private final Map<Digest, SigningMember>  members    = new LinkedHashMap<>();
    private final Map<Digest, KeyPair>        keys       = new HashMap<>();
    private       List<SigningMember>         committee; // the current one
    private       PendingViews                pending;
    private       long                        number;
    private final Set<Digest>                 gone       = new HashSet<>();

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        for (var i = 0; i < GROUP; i++) {
            var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
            members.put(member.getId(), member);
            keys.put(member.getId(), SignatureAlgorithm.DEFAULT.generateKeyPair(entropy));
        }
        committee = List.copyOf(members.values()).subList(0, 4);
        pending = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, group()));
    }

    @Test
    public void choosesAnotherCommitteeWhenTooFewJoin() {
        var one = new Assembly(committee.get(0));
        var other = new Assembly(committee.get(1));
        elect(one, other);
        var first = one.chosen.getFirst().assembly();
        assertEquals(4, first.size());

        // Two of four, however long it takes
        first.stream().sorted().limit(2).forEach(id -> join(id, one, other));
        epochs(ViewAssembly.FIRST_WAIT, one, other);
        elect(one, other);

        assertEquals(2, one.chosen.size());
        var second = one.chosen.getLast().assembly();
        assertEquals(4, second.size());
        assertNotEquals(first, second);
        assertEquals(one.chosen, other.chosen);

        second.forEach(id -> join(id, one, other));
        epochs(10, one, other);
        assertTrue(one.completed);
        assertTrue(other.completed);
        assertEquals(second, one.getSlate().keySet());
        assertEquals(one.getSlate(), other.getSlate());
    }

    /** Nobody can know the next choice while the one before still waits for its keys: the members draw for it first */
    @Test
    public void proposesAgainOnlyOnceTheMembersHaveDrawn() {
        var one = new Assembly(committee.getFirst());
        elect(one);
        for (var i = 0; one.chosen.size() == 1 && one.waits() && i < ViewAssembly.FIRST_WAIT; i++) {
            one.newEpoch();
        }
        assertFalse(one.waits(), "the attempt has not begun");
        assertEquals(0, one.proposal().getAttempt(), "proposed before there was a draw");

        one.newEpoch();
        one.drawn(() -> null);
        assertEquals(0, one.proposal().getAttempt(), "proposed though nothing was drawn");

        var draw = DigestAlgorithm.DEFAULT.digest("a draw");
        one.drawn(() -> draw);
        var again = one.proposal();
        assertEquals(1, again.getAttempt());
        var cut = CommitteeDraw.cut(draw, DigestAlgorithm.DEFAULT);
        assertEquals(group().bftSubset(cut).stream().map(Member::getId).collect(Collectors.toSet()),
                     again.getViews(0).getCommitteeList().stream().map(Digest::from).collect(Collectors.toSet()));

        one.drawn(() -> DigestAlgorithm.DEFAULT.digest("a later draw"));
        assertEquals(again, one.proposal(), "the cut of an attempt has changed");
    }

    /** Members with a key are not passed over: the first committee is complete enough before the wait ends */
    @Test
    public void keepsTheCommitteeWhenEnoughJoin() {
        var one = new Assembly(committee.getFirst());
        elect(one);
        var first = one.chosen.getFirst().assembly();
        first.stream().sorted().limit(3).forEach(id -> join(id, one));
        epochs(3 * ViewAssembly.FIRST_WAIT, one);

        assertTrue(one.completed);
        assertEquals(1, one.chosen.size());
        assertEquals(first, one.getSlate().keySet());
    }

    /** It was cut off, or got the block that tells of the choice by gossip. Without its key the committee tolerates less */
    @Test
    public void waitsForAMemberThatIsLate() {
        var one = new Assembly(committee.getFirst());
        elect(one);
        var first = one.chosen.getFirst().assembly().stream().sorted().toList();
        first.stream().limit(3).forEach(id -> join(id, one));
        epochs(ViewAssembly.KEYS_WAIT - 1, one);
        assertFalse(one.completed, "did not wait");

        join(first.getLast(), one);
        assertTrue(one.completed, "waits for nobody");
        assertTrue(one.getSlate().get(first.getLast()).getMember().getVm().hasConsensusKey());
    }

    /** Slow and not dead: the last key comes while the members vote again */
    @Test
    public void theFirstCommitteeCanCompleteUntilThereIsAnother() {
        var one = new Assembly(committee.getFirst());
        elect(one);
        var first = one.chosen.getFirst().assembly();
        first.stream().sorted().limit(2).forEach(id -> join(id, one));
        epochs(ViewAssembly.FIRST_WAIT, one);
        var again = one.proposal();
        assertEquals(1, again.getAttempt());

        first.stream().sorted().skip(2).limit(1).forEach(id -> join(id, one));
        everyMemberProposes(again, one);
        epochs(ViewAssembly.KEYS_WAIT + 4, one);

        assertTrue(one.completed);
        assertEquals(1, one.chosen.size());
        assertEquals(first, one.getSlate().keySet());
    }

    /** No member keeps as many views as that, so whoever proposes them only makes the others hold them */
    @Test
    public void aProposalOfTooManyViewsDoesNotCount() {
        var one = new Assembly(committee.getFirst());
        var views = one.proposal();
        var many = views.toBuilder();
        while (many.getViewsCount() <= ImmutablePendingViews.MAX_VIEWS) {
            many.addViews(views.getViews(0));
        }
        everyMemberProposes(many.build(), one);
        epochs(4, one);
        assertTrue(one.chosen.isEmpty());

        elect(one);
        assertEquals(1, one.chosen.size());
    }

    /** Anyone can send a proposal of the first vote again. It would have the same committee chosen */
    @Test
    public void aProposalOfAnEarlierVoteDoesNotCount() {
        var one = new Assembly(committee.getFirst());
        var earlier = one.proposal();
        elect(one);
        epochs(ViewAssembly.FIRST_WAIT, one);
        var again = one.proposal();

        everyMemberProposes(earlier, one);
        epochs(5, one);
        assertEquals(1, one.chosen.size());

        everyMemberProposes(again, one);
        epochs(1, one);
        assertEquals(2, one.chosen.size());
    }

    /** Its join goes on from the first time, and consensus has the key already */
    @Test
    public void aMemberChosenAgainNeedNotJoinAgain() {
        var one = new Assembly(committee.getFirst());
        elect(one);
        var seen = new HashSet<Digest>();
        Set<Digest> both = Set.of();
        while (both.isEmpty()) {
            assertTrue(one.chosen.size() < 10, "no member is chosen twice");
            var current = one.chosen.getLast().assembly();
            // One of each, so that none of the committees can be formed
            var joining = current.stream().sorted().findFirst().orElseThrow();
            join(joining, one);
            seen.add(joining);
            epochsUntilAnotherVote(one);
            elect(one);
            both = new HashSet<>(one.chosen.getLast().assembly());
            both.retainAll(seen);
        }
        var last = one.chosen.getLast().assembly();
        var has = both;
        last.stream().filter(id -> !has.contains(id)).sorted().limit(3 - Math.min(3, has.size())).forEach(
        id -> join(id, one));
        epochs(ViewAssembly.KEYS_WAIT + 4, one);

        assertTrue(one.completed);
        has.forEach(id -> assertTrue(one.getSlate().get(id).getMember().getVm().hasConsensusKey()));
    }

    /**
     * Two of the four members of the older view are gone, so it cannot have a committee. One member leaves the newer view
     * out of what it proposes, and the proposals of another are ordered after each vote. All but the first know the newer
     * view.
     */
    @Test
    public void anOlderViewIsGivenUpThoughAMemberIsLateForEveryVote() {
        var older = DigestAlgorithm.DEFAULT.getOrigin().prefix("older view");
        var four = new ArrayList<Member>(List.copyOf(members.values()).subList(8, 12));
        pending = new PendingViews(ImmutablePendingViews.EMPTY.add(older, new StaticContext<>(
        DigestAlgorithm.DEFAULT.getOrigin(), four, (short) 4, 3, Context.DEFAULT_EPSILON, 0.2, 4)).add(diadem, group()));
        var one = new Assembly(committee.get(0));
        var other = new Assembly(committee.get(1));
        for (var i = 0; i < 6 && (one.chosen.isEmpty() || !one.chosen.getLast().diadem().equals(diadem)); i++) {
            var views = one.proposal();
            assertEquals(i, views.getAttempt());
            assertEquals(2, views.getViewsCount());
            propose(views, committee.subList(0, 2), one, other);
            propose(without(views), committee.subList(2, 3), one, other);
            epochs(2, one, other);
            assertFalse(one.chosen.isEmpty());
            propose(views, committee.subList(3, 4), one, other);
            if (one.chosen.getLast().diadem().equals(older)) {
                one.chosen.getLast().assembly().stream().sorted().limit(2).forEach(id -> join(id, one, other));
                for (var e = 0; e < 100 && one.proposal().getAttempt() == i; e++) {
                    epochs(1, one, other);
                }
            }
        }
        assertEquals(diadem, one.chosen.getLast().diadem());
        assertEquals(one.chosen, other.chosen);
    }

    /**
     * A majority knows the newer view. One member proposes it in this attempt and another, which lies, the same view with
     * other members. Neither committee has more than can be faulty behind it, so neither is chosen.
     */
    @Test
    public void aCommitteeThatOnlyOneMemberProposesIsNotChosen() {
        // of views with the same number of votes, the one with the lowest diadem is chosen
        var older = IntStream.iterate(0, i -> i + 1)
                             .mapToObj(i -> DigestAlgorithm.DEFAULT.digest("older view " + i))
                             .filter(d -> d.compareTo(diadem) > 0)
                             .findFirst()
                             .orElseThrow();
        var four = new ArrayList<Member>(List.copyOf(members.values()).subList(8, 12));
        pending = new PendingViews(ImmutablePendingViews.EMPTY.add(older, new StaticContext<>(
        DigestAlgorithm.DEFAULT.getOrigin(), four, (short) 4, 3, Context.DEFAULT_EPSILON, 0.2, 4)).add(diadem, group()));
        var one = new Assembly(committee.get(0));
        propose(without(one.proposal()), committee.subList(0, 3), one);
        epochs(2, one);
        assertEquals(older, one.chosen.getLast().diadem());
        propose(one.proposal(), committee.subList(3, 4), one); // late, but it knows the newer view
        for (var e = 0; e < 100 && one.proposal().getAttempt() == 0; e++) {
            epochs(1, one);
        }
        var views = one.proposal();
        assertEquals(1, views.getAttempt());

        propose(views, committee.subList(0, 1), one);
        var newer = views.getViews(1);
        assertEquals(diadem, Digest.from(newer.getDiadem()));
        var stranger = members.keySet()
                              .stream()
                              .map(Digest::toDigeste)
                              .filter(id -> !newer.getCommitteeList().contains(id))
                              .findFirst()
                              .orElseThrow();
        propose(views.toBuilder().setViews(1, newer.toBuilder().setCommittee(0, stranger)).build(),
                committee.subList(1, 2), one);
        propose(without(views), committee.subList(2, 3), one);
        epochs(2, one);
        assertTrue(one.chosen.stream().noneMatch(v -> v.diadem().equals(diadem)));
    }

    /** the first of the views only */
    private static Views without(Views views) {
        return views.toBuilder().clearViews().addViews(views.getViews(0)).build();
    }

    @Test
    public void waitsLongUntilThereIsAnotherView() {
        var one = new Assembly(committee.getFirst());
        elect(one);
        for (int i = 0; i <= ViewAssembly.LAST_IN_HASTE; i++) {
            assertFalse(one.isWaitingLong(), "attempt: " + i);
            epochsUntilAnotherVote(one);
            elect(one);
        }
        assertTrue(one.isWaitingLong());

        // Members that came are in it, and may be in the committee of a later attempt only
        pending = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, group())
                                                              .add(diadem.prefix("another"), group()));
        assertFalse(one.isWaitingLong());
        for (int i = 0; i < ViewAssembly.LAST_IN_HASTE; i++) {
            epochsUntilAnotherVote(one);
            elect(one);
            assertFalse(one.isWaitingLong(), "attempt since: " + i);
        }
        epochsUntilAnotherVote(one);
        elect(one);
        assertTrue(one.isWaitingLong());

        // One more is dead. The change still takes some epochs, and is not to be made at rest
        one.chosen.getLast().assembly().stream().sorted().limit(3).forEach(id -> join(id, one));
        assertFalse(one.isWaitingLong());
        epochs(ViewAssembly.KEYS_WAIT + 4, one);
        assertTrue(one.completed);
    }

    /** The only view known has three members, so there is no committee to choose */
    @Test
    public void waitsLongWhenThereIsNoCommitteeToChoose() {
        var three = new ArrayList<Member>(List.copyOf(members.values()).subList(9, 12));
        pending = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, new StaticContext<>(
        DigestAlgorithm.DEFAULT.getOrigin(), three, (short) 4, 3, Context.DEFAULT_EPSILON, 0.2, 3)));
        var one = new Assembly(committee.getFirst());
        everyMemberProposes(one.proposal(), one);
        epochs(ViewAssembly.LAST_IN_HASTE * ViewAssembly.LONGEST_WAIT, one);
        assertFalse(one.isWaitingLong());
        epochs(ViewAssembly.LONGEST_WAIT, one);
        assertTrue(one.chosen.isEmpty());
        assertTrue(one.isWaitingLong());

        // Others came, and those chosen of them have the same time to join as ever
        pending = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem.prefix("another"), group()));
        assertFalse(one.isWaitingLong());
        epochs(1, one); // it proposes the new one
        elect(one);
        assertEquals(1, one.chosen.size());
        for (int i = 0; i <= ViewAssembly.LAST_IN_HASTE; i++) {
            assertFalse(one.isWaitingLong(), "attempt: " + i);
            epochsUntilAnotherVote(one);
            elect(one);
        }
        assertTrue(one.isWaitingLong());
    }

    /** The others know a view that this member does not, and choose from it */
    @Test
    public void aFirstChoiceEndsTheRestOfAMemberWithoutNews() {
        var three = new ArrayList<Member>(List.copyOf(members.values()).subList(9, 12));
        var known = new Assembly(committee.get(1)).proposal();
        pending = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, new StaticContext<>(
        DigestAlgorithm.DEFAULT.getOrigin(), three, (short) 4, 3, Context.DEFAULT_EPSILON, 0.2, 3)));
        var one = new Assembly(committee.getFirst());
        everyMemberProposes(one.proposal(), one);
        epochs((ViewAssembly.LAST_IN_HASTE + 1) * ViewAssembly.LONGEST_WAIT, one);
        assertTrue(one.isWaitingLong());

        everyMemberProposes(known, one);
        epochs(2, one);
        assertEquals(1, one.chosen.size());
        assertFalse(one.isWaitingLong());
    }

    /** Members which are only slow get more time with every choice */
    @Test
    public void waitsLongerEachTime() {
        var one = new Assembly(committee.getFirst());
        elect(one);
        var waits = new ArrayList<Integer>();
        for (var i = 0; i < 5; i++) {
            waits.add(epochsUntilAnotherVote(one));
            elect(one);
        }
        assertEquals(List.of(8, 16, 32, 64, 64), waits);
    }

    /** The slate is there, and the committee has only to take over */
    @Test
    public void choosesAgainWhenAMemberOfTheNextCommitteeIsGone() {
        var one = new Assembly(committee.get(0));
        var other = new Assembly(committee.get(1));
        elect(one, other);
        var first = one.chosen.getFirst().assembly();
        first.forEach(id -> join(id, one, other));
        epochs(2, one, other);
        assertTrue(one.completed);
        assertEquals(first, one.getSlate().keySet());

        var gone = first.stream().sorted().toList().getFirst();
        leave(gone);
        one.tellOfGone();
        assertEquals(List.of(gone), one.gone());
        gone(Set.of(gone), committee.subList(0, 1), one, other);
        epochs(2, one, other);
        assertEquals(0, one.timesGivenUp, "on the word of one member, which can be faulty");

        gone(Set.of(gone), committee.subList(0, 2), one, other);
        assertTrue(one.hasNews());
        assertEquals(0, one.timesGivenUp, "it counts from the next epoch on");
        epochs(1, one, other);
        assertFalse(one.hasNews());
        assertEquals(1, one.timesGivenUp);
        assertTrue(one.getSlate().isEmpty());
        assertEquals(1, one.proposal().getAttempt());

        one.completed = other.completed = false;
        elect(one, other);
        assertEquals(one.chosen, other.chosen);
        var second = one.chosen.getLast().assembly();
        assertNotEquals(first, second);
        assertFalse(second.contains(gone));

        // The keys that are there stay good
        second.stream().filter(id -> !first.contains(id)).forEach(id -> join(id, one, other));
        epochs(2, one, other);
        assertTrue(one.completed);
        assertTrue(other.completed);
        assertEquals(second, one.getSlate().keySet());
        assertEquals(one.getSlate(), other.getSlate());
        assertEquals(1, one.timesGivenUp);
    }

    /** Once the epoch has begun whose draw the next view gets, everything is settled */
    @Test
    public void doesNotChooseAgainWhenItIsTooLate() {
        var one = new Assembly(committee.getFirst());
        elect(one);
        var first = one.chosen.getFirst().assembly();
        first.forEach(id -> join(id, one));
        epochs(2, one);
        assertTrue(one.completed);
        gone(Set.of(first.iterator().next()), committee.subList(0, 2), one);
        for (var i = 0; i < 4; i++) {
            one.newEpoch(false);
        }
        assertEquals(0, one.timesGivenUp);
        assertEquals(first, one.getSlate().keySet());
    }

    /** Members that leave on purpose could have it chosen again and again. If it could not work, there is no other way */
    @Test
    public void choosesAgainTwiceUnlessTheCommitteeCouldNotWork() {
        var one = new Assembly(committee.getFirst());
        elect(one);
        for (var i = 1; i <= ViewAssembly.MOST_GIVEN_UP + 1; i++) {
            gone(Set.of(one.chosen.getLast().assembly().iterator().next()), committee.subList(0, 2), one);
            epochs(1, one);
            assertEquals(Math.min(i, ViewAssembly.MOST_GIVEN_UP), one.timesGivenUp);
            elect(one);
        }
        gone(one.chosen.getLast().assembly().stream().limit(2).collect(Collectors.toSet()), committee.subList(0, 2), one);
        epochs(1, one);
        assertEquals(ViewAssembly.MOST_GIVEN_UP + 1, one.timesGivenUp);
    }

    @Test
    public void doesNotWaitForTheKeyOfAMemberThatIsGone() {
        for (var isGone : List.of(true, false)) {
            var one = new Assembly(committee.getFirst());
            elect(one);
            var ids = one.chosen.getFirst().assembly().stream().sorted().toList();
            ids.subList(0, 3).forEach(id -> join(id, one));
            one.newEpoch(false);
            if (isGone) {
                gone(Set.of(ids.getLast()), committee.subList(0, 2), one);
            }
            for (var i = 0; i < 2; i++) {
                one.newEpoch(false);
            }
            assertEquals(isGone, one.completed);
            assertEquals(isGone ? 4 : 0, one.getSlate().size());
        }
    }

    /** Votes over another committee, and the one before gets its keys late after all */
    @Test
    public void choosesAgainAlsoAfterAVoteThatWasNotNeeded() {
        var one = new Assembly(committee.getFirst());
        elect(one);
        epochsUntilAnotherVote(one);
        var first = one.chosen.getFirst().assembly();
        first.forEach(id -> join(id, one));
        epochs(2, one);
        assertTrue(one.completed);
        assertEquals(1, one.chosen.size());
        gone(Set.of(first.iterator().next()), committee.subList(0, 2), one);
        epochs(1, one);
        assertEquals(1, one.timesGivenUp);
    }

    @Test
    public void tellsOfThoseGoneOnlyWhatIsNew() {
        var one = new Assembly(committee.getFirst());
        one.tellOfGone();
        assertEquals(List.of(), one.gone());

        var gone = committee.getLast().getId();
        leave(gone);
        one.tellOfGone();
        assertEquals(List.of(gone), one.gone());
        one.assemble(List.of(one.offered.getLast())); // ordered
        var said = one.offered.size();
        one.tellOfGone();
        assertEquals(said, one.offered.size());

        // It is back
        this.gone.clear();
        pending = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem.prefix("back"), group()));
        one.tellOfGone();
        assertEquals(List.of(), one.gone());
        assertEquals(said + 1, one.offered.size());
    }

    @Test
    public void doesNotAskWhenThereAreTooFewForAnotherCommittee() {
        var one = new Assembly(committee.getFirst());
        members.keySet().stream().skip(3).toList().forEach(this::leave);
        var said = one.offered.size();
        one.tellOfGone();
        assertEquals(said, one.offered.size());
    }

    /** The others have chosen members which this one doesn't know yet. That doesn't make them gone */
    @Test
    public void aMemberThatIsBehindDoesNotTakeNewOnesForGone() {
        var known = new Assembly(committee.get(1)).proposal();
        var chosen = known.getViews(0).getCommitteeList().stream().map(Digest::from).toList();
        var added = chosen.stream().filter(id -> committee.stream().noneMatch(m -> m.getId().equals(id))).toList();
        assertFalse(added.isEmpty());
        gone.addAll(added);
        pending = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, group()));
        var one = new Assembly(committee.getFirst());
        everyMemberProposes(known, one);
        epochs(3, one);
        assertEquals(Set.copyOf(chosen), one.chosen.getFirst().assembly());
        assertEquals(List.of(), one.gone());
    }

    /** It may itself be seated by a view that this one doesn't know yet, or have left before this one restarted */
    @Test
    public void aMemberOfThePresentCommitteeThatWasNeverKnownIsNotGone() {
        gone.add(committee.getLast().getId());
        pending = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, group()));
        var one = new Assembly(committee.getFirst());
        one.tellOfGone();
        assertEquals(List.of(), one.gone());

        // It is known then, and leaves
        gone.clear();
        pending = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem.prefix("newer"), group()));
        one.tellOfGone();
        leave(committee.getLast().getId());
        one.tellOfGone();
        assertEquals(List.of(committee.getLast().getId()), one.gone());
    }

    /** Three keys are there, and the assembly waits for the fourth, in the one way and then in the other */
    @Test
    public void choosesAgainWhileItWaitsForTheLastKey() {
        for (var after : List.of(1, ViewAssembly.KEYS_WAIT + 2)) {
            var one = new Assembly(committee.getFirst());
            elect(one);
            var ids = one.chosen.getFirst().assembly().stream().sorted().toList();
            ids.subList(0, 3).forEach(id -> join(id, one));
            epochs(after, one);
            assertFalse(one.completed);
            assertEquals(after == 1 ? Reconfiguration.Reconfigure.CHILLIN : Reconfiguration.Reconfigure.CERTIFICATION,
                         one.transitions.fsm().getCurrentState());
            gone(Set.of(ids.getLast()), committee.subList(0, 2), one);
            epochs(1, one);
            assertEquals(1, one.timesGivenUp);
            epochs(ViewAssembly.KEYS_WAIT + 6, one);
            assertFalse(one.completed, "completed though it was given up");
            elect(one);
            one.chosen.getLast().assembly().forEach(id -> join(id, one));
            epochs(2, one);
            assertTrue(one.completed);
        }
    }

    private void leave(Digest id) {
        var before = group();
        gone.add(id);
        pending = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, before)
                                                              .add(diadem.prefix("without " + gone.size()), group()));
    }

    /** These members of the current committee say so */
    private void gone(Set<Digest> ids, List<SigningMember> by, Assembly... assemblies) {
        number++;
        for (var m : by) {
            var list = Gone.newBuilder()
                           .setMember(m.getId().toDigeste())
                           .setVid(nextViewId.toDigeste())
                           .setNumber(1_000 + number)
                           .addAllGone(ids.stream().map(Digest::toDigeste).toList())
                           .build();
            var signed = Assemblies.newBuilder()
                                   .addGone(SignedGone.newBuilder()
                                                      .setGone(list)
                                                      .setSignature(signer(m).sign(list.toByteString()).toSig()))
                                   .build();
            for (var assembly : assemblies) {
                assembly.assemble(List.of(signed));
            }
        }
    }

    private StaticContext<Member> group() {
        return new StaticContext<>(DigestAlgorithm.DEFAULT.getOrigin(), members.values()
                                                                                      .stream()
                                                                                      .filter(m -> !gone.contains(m.getId()))
                                                                                      .map(m -> (Member) m)
                                                                                      .collect(Collectors.toList()),
                                   (short) 4, 3, Context.DEFAULT_EPSILON, 0.2, GROUP - gone.size());
    }

    /** Every member of the current committee proposes what the first assembly does, and the epoch ends */
    private void elect(Assembly... assemblies) {
        everyMemberProposes(assemblies[0].proposal(), assemblies);
        epochs(2, assemblies);
    }

    private int epochsUntilAnotherVote(Assembly assembly) {
        // elect() has counted one or two epochs of the wait, by whether the vote was at the start of the first of them
        var from = assembly.chosenAt;
        var attempt = assembly.proposal().getAttempt();
        while (assembly.proposal().getAttempt() == attempt) {
            assertTrue(assembly.epoch - from < 100, "no other vote");
            epochs(1, assembly);
        }
        return assembly.epoch - from;
    }

    private void everyMemberProposes(Views views, Assembly... assemblies) {
        propose(views, committee, assemblies);
    }

    private void propose(Views views, List<SigningMember> by, Assembly... assemblies) {
        number++;
        var all = Assemblies.newBuilder();
        for (var m : by) {
            var proposal = views.toBuilder().setMember(m.getId().toDigeste()).setNumber(1_000 + number).build();
            all.addViews(SignedViews.newBuilder()
                                    .setViews(proposal)
                                    .setSignature(signer(m).sign(proposal.toByteString()).toSig()));
        }
        for (var assembly : assemblies) {
            assembly.assemble(List.of(all.build()));
        }
    }

    private void epochs(int count, Assembly... assemblies) {
        for (var i = 0; i < count; i++) {
            for (var assembly : assemblies) {
                assembly.epoch++;
                assembly.newEpoch();
                assembly.drawn(() -> DigestAlgorithm.DEFAULT.digest("draw of " + assembly.epoch));
            }
        }
    }

    /** The member's join, passed on by two members of the current committee */
    private void join(Digest id, Assembly... assemblies) {
        var member = members.get(id);
        var publicKey = bs(keys.get(id).getPublic());
        var vm = ValueKeysTest.name(ViewMember.newBuilder()
                           .setId(id.toDigeste())
                           .setView(nextViewId.toDigeste())
                           .setConsensusKey(publicKey)
                           .setSignature(member.sign(publicKey.toByteString()).toSig())).build();
        var svm = SignedViewMember.newBuilder()
                                  .setVm(vm)
                                  .setSignature(member.sign(vm.toByteString()).toSig())
                                  .build();
        for (var by : committee.subList(0, 2)) {
            var join = SignedJoin.newBuilder()
                                 .setMember(by.getId().toDigeste())
                                 .setJoin(svm)
                                 .setSignature(signer(by).sign(svm.toByteString()).toSig())
                                 .build();
            for (var assembly : assemblies) {
                assembly.assemble(List.of(Assemblies.newBuilder().addJoins(join).build()));
            }
        }
    }

    private SignerImpl signer(SigningMember member) {
        return new SignerImpl(keys.get(member.getId()).getPrivate(), ULong.MIN);
    }

    private ViewContext contextOf(SigningMember member) {
        var group = group();
        var params = Parameters.newBuilder()
                               .build(RuntimeParameters.newBuilder()
                                                       .setContext(group)
                                                       .setMember(member)
                                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .build());
        var validators = new HashMap<Member, Verifier>();
        committee.forEach(m -> validators.put(m, new DefaultVerifier(keys.get(m.getId()).getPublic())));
        var seats = new StaticContext<Member>(diadem, 0.2, new ArrayList<Member>(committee), 3);
        return new ViewContext(seats, params, () -> pending, signer(member), validators, mock(BlockProducer.class));
    }

    private class Assembly extends ViewAssembly {
        private final List<Vue>        chosen;
        private final List<Assemblies> offered;
        private       int              epoch;
        private       int              chosenAt;
        private       boolean          completed;
        private       int              timesGivenUp;

        private Assembly(SigningMember member) {
            this(member, new ArrayList<>(), new ArrayList<>());
        }

        private Assembly(SigningMember member, List<Vue> chosen, List<Assemblies> offered) {
            super(nextViewId, nextViewId, contextOf(member), offered::add, chosen::add);
            this.chosen = chosen;
            this.offered = offered;
            start();
        }

        @Override
        void newEpoch() {
            var before = chosen.size();
            super.newEpoch();
            if (chosen.size() > before) {
                chosenAt = epoch;
            }
        }

        @Override
        boolean complete() {
            completed = super.complete();
            return completed;
        }

        @Override
        protected void givenUp() {
            timesGivenUp++;
        }

        /** Those gone, as this member has said last */
        private List<Digest> gone() {
            return offered.stream()
                          .flatMap(a -> a.getGoneList().stream())
                          .map(s -> s.getGone().getGoneList().stream().map(Digest::from).toList())
                          .reduce((_, last) -> last)
                          .orElse(List.of());
        }

        /** Whether the committee chosen last still has time for its keys */
        private boolean waits() {
            try {
                var electing = ViewAssembly.class.getDeclaredField("electing");
                electing.setAccessible(true);
                return !electing.getBoolean(this);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        /** What this member has proposed last */
        private Views proposal() {
            return offered.stream()
                          .flatMap(a -> a.getViewsList().stream())
                          .map(SignedViews::getViews)
                          .reduce((_, last) -> last)
                          .orElseThrow();
        }
    }
}
