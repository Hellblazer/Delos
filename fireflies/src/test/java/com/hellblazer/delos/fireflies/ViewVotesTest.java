/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.fireflies.ViewVotes.Said;
import com.hellblazer.delos.fireflies.proto.SignedViewChange;
import com.hellblazer.delos.fireflies.proto.ViewChange;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Four observers, of which one may lie, and three have to say the same
 *
 * @author hal.hildebrand
 */
public class ViewVotesTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;
    private static final Digest          VIEW = ALGO.digest("the view");

    private final ViewVotes votes = votes();

    /** Three equal votes are not enough. Three confirmations of them are */
    @Test
    public void aViewIsInstalledByConfirmations() {
        var said = votes(0, "a", "a", "a", "b");
        add(said);
        assertNull(votes.won());
        var confirmed = IntStream.range(0, 3).mapToObj(i -> confirmation(i, 0, said.subList(0, 3))).toList();
        add(confirmed.subList(0, 2));
        assertNull(votes.won());
        assertTrue(votes.isCounted());
        add(confirmed.subList(2, 3));
        assertFalse(votes.isCounted());
        var won = votes.won();
        assertEquals(said.getFirst().ballot(), won.ballot());
        assertSame(won.ballot(), votes.won().ballot(), "not found again if the view could not be installed");
        assertEquals(names(Stream.concat(said.subList(0, 3).stream(), confirmed.stream()).toList()),
                     names(votes.proofOf(won)));
    }

    /** A member looks at every round whether there is something to count, and that must not count it */
    @Test
    public void whatHasComeIsLookedAtOnceAndNotCountedByThat() {
        assertFalse(votes.takeArrived());
        var said = votes(0, "a", "a", "a", "b");
        add(said);
        assertTrue(votes.takeArrived());
        assertFalse(votes.takeArrived(), "nothing has come since");
        assertFalse(votes.hasWon());
        assertFalse(votes.add(said.getFirst()));
        assertFalse(votes.takeArrived(), "it was here before");

        var confirmed = IntStream.range(0, 3).mapToObj(i -> confirmation(i, 0, said.subList(0, 3))).toList();
        add(confirmed.subList(0, 2));
        assertFalse(votes.hasWon());
        assertFalse(votes.isCounted(), "counted by looking");
        add(confirmed.subList(2, 3));
        assertTrue(votes.hasWon());
        assertTrue(votes.hasWon());
        assertEquals(said.getFirst().ballot(), votes.won().ballot());

        votes.clear();
        assertFalse(votes.takeArrived());
        assertFalse(votes.hasWon());
    }

    /** One attempt has two confirmations of a ballot, and the next one more of it */
    @Test
    public void attemptsAreNotCountedTogether() {
        var said = votes(0, "a", "a", "a", "b");
        add(said);
        var first = List.of(confirmation(0, 0, said.subList(0, 3)), confirmation(1, 0, said.subList(0, 3)),
                            confirmation(3, 0, said.subList(1, 4)));
        add(first);
        assertNull(votes.won());
        var again = IntStream.range(0, 3).mapToObj(i -> vote(i, 1, "a", first)).toList();
        add(again);
        add(List.of(confirmation(2, 1, again)));
        assertNull(votes.won());
        add(List.of(confirmation(1, 1, again), confirmation(3, 1, again)));
        assertNotNull(votes.won());
    }

    @Test
    public void aLevelIsTakenOnlyAfterAMajorityOfTheOneBefore() {
        var said = votes(0, "a", "a", "a", "b");
        var confirmed = IntStream.range(0, 4).mapToObj(i -> confirmation(i, 0, said.subList(0, 3))).toList();
        var next = vote(0, 1, "a", confirmed.subList(0, 3));
        add(said.subList(0, 2));
        assertFalse(votes.add(confirmed.getFirst()));
        add(said.subList(2, 3));
        assertFalse(votes.add(next));
        add(confirmed.subList(0, 3));
        assertFalse(votes.add(confirmation(0, 1, List.of(next, next, next))));
        assertTrue(votes.add(next));
        assertThrows(IllegalArgumentException.class, () -> vote(0, -1, "a", List.of()));
        assertThrows(IllegalArgumentException.class, () -> vote(0, Integer.MAX_VALUE, "a", List.of()));
    }

    /** It names a confirmation of one ballot, and is for another */
    @Test
    public void aVoteThatDoesNotFollowAConfirmationNeverCounts() {
        var said = votes(0, "a", "a", "a", "b");
        add(said);
        var confirmed = List.of(confirmation(0, 0, said.subList(0, 3)), confirmation(1, 0, said.subList(1, 4)),
                                confirmation(3, 0, said.subList(1, 4)));
        add(confirmed);
        var other = vote(3, 1, "b", confirmed);
        assertTrue(votes.add(other));
        assertEquals(0, votes.observersAt(2));
        assertFalse(votes.toPassOn().contains(other));
        assertTrue(votes.known().contains(other.hash()), "it would be sent again and again");
        assertTrue(votes.add(vote(2, 1, "a", confirmed)));
        assertEquals(1, votes.observersAt(2));
        assertEquals(said.getFirst().ballot(), votes.confirmations(0).ballot());

        // and nothing that names it does
        assertTrue(votes.add(vote(0, 1, "a", confirmed)));
        assertTrue(votes.add(vote(1, 1, "a", confirmed)));
        assertTrue(votes.add(confirmation(3, 1, List.of(other, vote(0, 1, "a", confirmed), vote(1, 1, "a", confirmed)))));
        assertEquals(0, votes.observersAt(3));
    }

    /** Whoever confirmed the other vote has counted it, so this one has to as well */
    @Test
    public void anotherVoteOfAnObserverIsTakenOnceItIsNamed() {
        var said = votes(0, "a", "a", "b", "b");
        add(said);
        var other = vote(3, 0, "a", List.of());
        assertFalse(votes.add(other), "a second vote in one attempt");
        assertTrue(votes.known().contains(other.hash()));

        var confirmed = confirmation(0, 0, List.of(said.get(0), said.get(1), other));
        assertTrue(votes.add(confirmed));
        assertEquals(0, votes.observersAt(1), "it waits for the vote");
        assertFalse(votes.known().contains(other.hash()), "nobody would send it");
        assertTrue(votes.add(other));
        assertEquals(1, votes.observersAt(1));
        assertEquals(4, votes.observersAt(0));
        assertEquals(said.getFirst().ballot(), votes.at(1).getFirst().ballot());
        assertFalse(votes.add(vote(3, 0, "c", List.of())));
    }

    /** They come in any order, and the same follows */
    @Test
    public void whatCountsDoesNotDependOnTheOrder() {
        var said = votes(0, "a", "a", "a", "b");
        var other = vote(3, 0, "a", List.of());
        var confirmed = List.of(confirmation(0, 0, List.of(said.get(0), said.get(1), other)),
                                confirmation(1, 0, said.subList(1, 4)), confirmation(2, 0, said.subList(0, 3)),
                                confirmation(3, 0, said.subList(1, 4)));
        var next = IntStream.range(0, 2).mapToObj(i -> vote(i, 1, "a", confirmed.subList(i, i + 3))).toList();
        var all = Stream.of(said, List.of(other), confirmed, next).flatMap(List::stream).toList();
        var random = new Random(0x666);
        for (int i = 0; i < 500; i++) {
            var order = new ArrayList<>(all.stream().map(s -> new Said(s.signed(), ALGO)).toList());
            Collections.shuffle(order, random);
            var held = votes();
            for (int again = 0; again < all.size(); again++) {
                order.forEach(held::add);
            }
            assertEquals(4, held.observersAt(0));
            assertEquals(4, held.observersAt(1));
            assertEquals(next.size(), held.observersAt(2));
            assertEquals(all.size(), held.toPassOn().size());
        }
    }

    @Test
    public void aMessageNamesAMajorityOfDifferentObservers() {
        var said = votes(0, "a", "a", "a", "a");
        add(said);
        assertFalse(votes.add(confirmation(0, 0, said)));
        assertFalse(votes.add(confirmation(0, 0, said.subList(0, 2))));
        assertFalse(votes.add(confirmation(0, 0, List.of(said.get(0), said.get(1), said.get(1)))));
        assertFalse(votes.add(vote(0, 1, "a", said.subList(0, 3))), "no confirmation is here");
        var change = confirmation(0, 0, said.subList(0, 3)).signed().getChange().toBuilder();
        assertFalse(votes.add(said(change.addJoins(ALGO.digest("a").toDigeste()).build(), "")));

        var repeated = vote(0, 0, "a", List.of()).signed().getChange().toBuilder();
        assertFalse(votes().add(said(repeated.addJoins(repeated.getJoins(0)).build(), "")), "another way to write it");

        var twice = vote(1, 0, "b", List.of());
        assertTrue(votes.add(confirmation(0, 0, List.of(said.get(0), said.get(1), twice))));
        assertTrue(votes.add(twice));
        assertEquals(0, votes.observersAt(1), "one observer makes no majority with two votes");
    }

    /** A faulty observer can name what is nowhere, and say any number of things */
    @Test
    public void onlySoMuchIsKeptOfOneObserver() {
        var said = votes(0, "a", "a", "a", "b");
        add(said);
        var many = IntStream.range(0, 100).mapToObj(i -> vote(3, 0, "other " + i, List.of())).toList();
        many.forEach(v -> assertFalse(votes.add(v)));
        for (int i = 0; i < 4; i++) {
            votes.add(confirmation(i, 0, List.of(many.get(3 * i), many.get(3 * i + 1), many.get(3 * i + 2))));
        }
        many.forEach(votes::add);
        // The first, one for each of the others that names some, and up to four with those that it names itself
        assertTrue(votes.toPassOn().stream().filter(v -> v.observer.equals(observer(3)) && v.level == 0).count() <= 7);
        assertTrue(votes.known().size() <= 20, "known: " + votes.known().size());
    }

    /** They would decide who votes in the next view without that anybody has voted on it */
    @Test
    public void aVoteNamesTheNextObservers() {
        var vote = vote(0, 0, "a", List.of()).signed().getChange();
        assertFalse(votes.add(said(vote.toBuilder().clearObservers().build(), "")));
        var next = new Observing(observer(0), null, ByteString.copyFromUtf8("another run"));
        var other = said(vote.toBuilder().clearObservers().addObservers(next.toProto()).build(), "");
        assertNotEquals(vote(0, 0, "a", List.of()).ballot(), other.ballot());

        var said = votes(0, "a", "a", "a");
        add(said);
        var confirmation = confirmation(0, 0, said).signed().getChange().toBuilder();
        assertFalse(votes.add(said(confirmation.addObservers(next.toProto()).build(), "")));
    }

    /** Whoever passes a vote on could add to what the signature does not cover */
    @Test
    public void nothingCanBeAddedToAVote() {
        var plain = vote(0, 0, "a", List.of()).signed();
        assertTrue(ViewVotes.isPlain(plain));
        var more = UnknownFieldSet.newBuilder()
                                  .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
                                  .build();
        assertFalse(ViewVotes.isPlain(plain.toBuilder().setUnknownFields(more).build()));
        assertFalse(ViewVotes.isPlain(
        plain.toBuilder().setSignature(plain.getSignature().toBuilder().setUnknownFields(more)).build()));
        var joins = plain.getChange().getJoins(0).toBuilder().setUnknownFields(more).build();
        assertFalse(ViewVotes.isPlain(plain.toBuilder().setChange(plain.getChange().toBuilder().setJoins(0, joins)).build()));
    }

    /** It says many things on a level, so that there is no room for the one that the others have counted */
    @Test
    public void anObserverCannotCrowdOutTheVoteThatOthersName() {
        var said = votes(0, "a", "a", "b", "x");
        add(said);
        var more = IntStream.range(0, 9).mapToObj(i -> vote(3, 0, "more " + i, List.of())).toList();
        votes.add(confirmation(3, 0, more.subList(0, 3)));
        votes.add(confirmation(3, 0, more.subList(3, 6)));
        more.forEach(votes::add);
        assertTrue(votes.toPassOn().stream().filter(s -> s.level == 0 && s.observer.equals(observer(3))).count() <= 4);

        var named = vote(3, 0, "a", List.of());
        votes.add(named);
        var confirmed = List.of(confirmation(0, 0, List.of(said.get(0), said.get(1), named)),
                                confirmation(1, 0, List.of(said.get(0), said.get(1), named)));
        add(confirmed);
        assertFalse(votes.known().contains(named.hash()), "nobody would send it");
        assertTrue(votes.add(named));
        assertEquals(2, votes.observersAt(1));
    }

    /** The others count a vote of the liar that follows from something that it alone has named */
    @Test
    public void whatANamedMessageFollowsFromIsTakenToo() {
        var said = votes(0, "a", "a", "a", "a");
        add(said);
        var honest = IntStream.range(0, 3).mapToObj(i -> confirmation(i, 0, said.subList(0, 3))).toList();
        add(honest);
        // On the level of the confirmation too it says one thing here, and fills the rest with others
        add(List.of(confirmation(3, 0, said.subList(0, 3))));
        var junk = IntStream.range(0, 9).mapToObj(i -> confirmation(3, 0, List.of(said.get(0), said.get(1),
                                                                                 vote(2, 0, "junk " + i, List.of()))))
                            .toList();
        votes.add(vote(3, 1, "a", junk.subList(0, 3)));
        junk.forEach(votes::add);

        var other = confirmation(3, 0, said.subList(1, 4));
        var its = vote(3, 1, "a", List.of(honest.get(0), honest.get(1), other));
        var next = List.of(vote(0, 1, "a", honest), vote(1, 1, "a", honest), vote(2, 1, "a", honest));
        add(next);
        add(List.of(confirmation(0, 1, List.of(next.get(0), next.get(1), its))));
        assertEquals(0, votes.observersAt(3));
        votes.add(its);
        assertTrue(votes.add(other));
        assertEquals(1, votes.observersAt(3));
    }

    @Test
    public void oneObserverIsEnoughForAViewOfOne() {
        var alone = new ViewVotes(() -> 1, () -> 4);
        var vote = vote(0, 0, "a", List.of());
        assertTrue(alone.add(vote));
        assertNull(alone.won());
        assertTrue(alone.add(confirmation(0, 0, List.of(vote))));
        assertEquals(vote.ballot(), alone.won().ballot());
    }

    /** For all that can be set: two majorities share more than can be faulty, and the faulty ones cannot block one */
    @Test
    public void twoMajoritiesShareAnHonestObserver() {
        for (int bias = 3; bias <= 12; bias++) {
            for (int tolerated = 1; tolerated <= 20; tolerated++) {
                var rings = bias * tolerated + 1;
                var majority = View.viewMajority(rings, tolerated);
                assertTrue(2 * majority - rings > tolerated, "bias: " + bias + " rings: " + rings);
                assertTrue(majority <= rings - tolerated, "bias: " + bias + " rings: " + rings);
            }
        }
        assertEquals(3, View.viewMajority(4, 1));
        assertEquals(4, View.viewMajority(5, 1));
    }

    private ViewVotes votes() {
        return new ViewVotes(() -> 3, () -> 4);
    }

    private void add(List<Said> said) {
        said.forEach(s -> assertTrue(votes.add(s)));
    }

    private static List<Said> votes(int attempt, String... joining) {
        return IntStream.range(0, joining.length).mapToObj(i -> vote(i, attempt, joining[i], List.of())).toList();
    }

    private static Set<Digest> names(List<Said> said) {
        var names = new HashSet<Digest>();
        said.forEach(s -> names.add(s.name));
        assertEquals(said.size(), names.size());
        return names;
    }

    private static Digest observer(int i) {
        return ALGO.digest("observer " + i);
    }

    private static Said vote(int observer, int attempt, String joining, List<Said> after) {
        return said(change(observer, attempt, after).addJoins(ALGO.digest(joining).toDigeste())
                                                    .addObservers(new Observing(observer(0), null, ByteString.EMPTY).toProto())
                                                    .build(), "");
    }

    private static Said confirmation(int observer, int attempt, List<Said> of) {
        return said(change(observer, attempt, of).setConfirms(true).build(), "");
    }

    private static ViewChange.Builder change(int observer, int attempt, List<Said> names) {
        return ViewChange.newBuilder()
                         .setObserver(observer(observer).toDigeste())
                         .setCurrent(VIEW.toDigeste())
                         .setAttempt(attempt)
                         .addAllNames(names.stream().map(s -> s.name.toDigeste()).toList());
    }

    private static Said said(ViewChange change, String keys) {
        var signature = Sig.newBuilder().addSignatures(change.toByteString().concat(ByteString.copyFromUtf8(keys)));
        return new Said(SignedViewChange.newBuilder().setChange(change).setSignature(signature).build(), ALGO);
    }
}
