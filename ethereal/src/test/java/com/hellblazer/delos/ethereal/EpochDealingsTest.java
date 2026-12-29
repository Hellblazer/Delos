/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.ethereal.proto.EpochProof;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.Have;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.Proof;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.hellblazer.delos.ethereal.TestMembers.carrying;
import static com.hellblazer.delos.ethereal.TestMembers.dealing;
import static com.hellblazer.delos.ethereal.TestMembers.dealings;
import static com.hellblazer.delos.ethereal.TestMembers.have;
import static com.hellblazer.delos.ethereal.TestMembers.proofOfEndOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;

/**
 * A member opens the next epoch when it reaches the end of this one itself and deals, or when f+1 members have dealt
 * it. One member, which may be lying, opens nothing: a member which opens the next epoch early stops taking the units
 * of this one.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
public class EpochDealingsTest {

    private static final int MAX_SIZE = 4096;

    private final List<Ethereal> started = new ArrayList<>();

    @AfterEach
    public void after() {
        started.forEach(Ethereal::stop);
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void aBareAnnouncementOpensNoEpoch(int size) throws Exception {
        var node = new Node(size, 0);
        var bare = Update.newBuilder()
                         .addMissings(Missing.newBuilder().setEpoch(1).setHaves(have(node.config, 1)))
                         .build();

        node.processor().gossip(Gossip.newBuilder().addHaves(have(node.config, 1)).build());
        node.processor().update(bare);
        node.processor().updateFrom(bare);

        assertEquals(List.of(0), node.opened);
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void oneMembersDealingWithAForgedProofOpensNoEpoch(int size) throws Exception {
        var node = new Node(size, 0);
        var forged = EpochProof.newBuilder()
                               .setOwner(1)
                               .setSignature(new JohnHancock(SignatureAlgorithm.DEFAULT, new byte[64], ULong.MIN).toSig())
                               .setMsg(Proof.newBuilder()
                                            .setEncodedId(PreUnit.id(10, (short) 1, 0))
                                            .setHash(DigestAlgorithm.DEFAULT.digest("no such unit").toDigeste()))
                               .build()
                               .toByteString();
        var unit = List.of(dealing(size, 1, 1, forged, node.members.get(1)));

        node.processor().updateFrom(carrying(node.config, 1, unit));
        node.processor().update(carrying(node.config, 1, unit));

        assertEquals(List.of(0), node.opened);
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void fMembersDealingsOpenNothingAndOneMoreOpensTheEpoch(int size) throws Exception {
        var node = new Node(size, 0);
        var units = dealings(node.members, 1, IntStream.rangeClosed(1, node.f() + 1).toArray());
        var first = units.subList(0, node.f());
        var last = units.subList(node.f(), units.size());

        node.processor().updateFrom(carrying(node.config, 1, first));
        assertEquals(List.of(0), node.opened);

        node.processor().updateFrom(carrying(node.config, 1, last));
        assertEquals(List.of(0, 1), node.opened);
        assertTrue(node.holds(1, last), "the unit which reached the threshold is lost");

        // What was dropped was not marked failed: it is taken when gossip brings it again
        node.processor().updateFrom(carrying(node.config, 1, first));
        assertTrue(node.holds(1, units));
    }

    /** Each sends its first unit once, and those that come before the epoch opens are not lost */
    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void whatEachDealerSaidFirstIsTakenOnceTheEpochOpens(int size) throws Exception {
        var node = new Node(size, 0);
        var lacks = new AtomicInteger();
        node.processor().whenLacking(lacks::incrementAndGet);
        var units = dealings(node.members, 1, IntStream.rangeClosed(1, node.f() + 1).toArray());

        for (var unit : units) {
            node.processor()
                .updateFrom(carrying(node.config, 1, List.of(unit)), node.members.get(unit.creator()).getId());
        }

        assertEquals(List.of(0, 1), node.opened);
        assertTrue(node.holds(1, units));
        assertEquals(0, lacks.get(), "nothing was lost");
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void whatEachDealerSaidFirstIsTakenAlsoWhenThisMemberOpensTheEpoch(int size) throws Exception {
        var node = new Node(size, 0);
        var units = dealings(node.members, 1, 1);
        node.processor().updateFrom(carrying(node.config, 1, units), node.members.get(1).getId());

        node.finishEpoch(0);

        assertEquals(List.of(0, 1), node.opened);
        assertTrue(node.holds(1, units));
    }

    /** Without the member that is down, the unit needs the commit of each other. They send theirs once, with the unit */
    @Test
    public void withAMemberDownFirstUnitsThatCameEarlyWaitForNoGossip() throws Exception {
        var node = new Node(4, 0);
        var unit = dealings(node.members, 1, 1).getFirst();
        node.processor().updateFrom(asFirstSent(node, unit), node.members.get(1).getId());

        node.finishEpoch(0);
        assertEquals(List.of(0, 1), node.opened);
        assertEquals(1, node.firstUnits(1), "output on its maker's word alone");

        // The third live member's vote and commit are the last ones needed
        node.processor().updateFrom(said(node, unit, 2).build(), node.members.get(2).getId());

        until(() -> node.firstUnits(1) == 2, "the maker's own commit is lost");
    }

    /** Of the first message of a member no more is kept than one vote and one commit of its own, for the epoch after this */
    @Test
    public void aLiarsEarlyVotesAreBoundedAndCountOnce() throws Exception {
        var node = new Node(7, 0);
        var units = dealings(node.members, 1, 1, 2);
        var unit = units.getFirst();
        var id = PreUnit.id(unit.height(), unit.creator(), unit.epoch());
        var liar = node.members.get(1);
        var message = asFirstSent(node, unit).toBuilder();
        var own = message.getMissings(0).getCommits(0);
        for (var i = 0; i < 100; i++) {
            message.getMissingsBuilder(0)
                   .addCommits(own)
                   .addCommits(Adder.commit(id, DigestAlgorithm.DEFAULT.digest("made up " + i), (short) 1, liar,
                                            DigestAlgorithm.DEFAULT).signed())
                   .addCommits(Adder.commit(id, unit.hash(), (short) (2 + i % 5), liar, DigestAlgorithm.DEFAULT).signed());
        }

        node.processor().updateFrom(message.build(), liar.getId());
        node.processor().updateFrom(message.build(), liar.getId());
        // What names a later epoch is not kept at all
        node.processor().updateFrom(asFirstSent(node, dealings(node.members, 2, 1).getFirst()), liar.getId());

        var kept = node.early();
        assertEquals(Set.of((short) 1), kept.keySet());
        assertEquals(1, kept.get((short) 1).getUnitsCount());
        assertEquals(1, kept.get((short) 1).getPrevotesCount());
        assertEquals(List.of(own), kept.get((short) 1).getCommitsList());

        node.finishEpoch(0);
        node.processor().updateFrom(message.build(), liar.getId()); // the same commit again

        assertTrue(node.early().isEmpty());
        assertEquals(Set.of((short) 1), node.committed(1, unit));
    }

    /** What is far too large to be a vote is not kept */
    @Test
    public void anOversizedEarlyCommitIsNotKept() throws Exception {
        var node = new Node(4, 0);
        var message = asFirstSent(node, dealings(node.members, 1, 1).getFirst()).toBuilder();
        var padding = UnknownFieldSet.newBuilder()
                                     .addField(99, UnknownFieldSet.Field.newBuilder()
                                                                        .addLengthDelimited(ByteString.copyFrom(new byte[100_000]))
                                                                        .build())
                                     .build();
        message.getMissingsBuilder(0).getCommitsBuilder(0).setUnknownFields(padding);
        message.getMissingsBuilder(0).getPrevotesBuilder(0).setUnknownFields(padding);

        node.processor().updateFrom(message.build(), node.members.get(1).getId());

        var kept = node.early().get((short) 1);
        assertEquals(1, kept.getUnitsCount());
        assertEquals(0, kept.getPrevotesCount());
        assertEquals(0, kept.getCommitsCount());
    }

    /** What a member sends when it begins an epoch: its first unit, its vote for it and its commit to it */
    private static Update asFirstSent(Node node, Unit unit) {
        var update = said(node, unit, unit.creator());
        update.getMissingsBuilder(0).addUnits(unit.toPreUnit_s());
        return update.build();
    }

    /** The vote and the commit of a member for a unit */
    private static Update.Builder said(Node node, Unit unit, int member) {
        var id = PreUnit.id(unit.height(), unit.creator(), unit.epoch());
        var signer = node.members.get(member);
        return Update.newBuilder()
                     .addMissings(Missing.newBuilder()
                                         .setEpoch(unit.epoch())
                                         .setHaves(have(node.config, unit.epoch()))
                                         .addPrevotes(Adder.prevote(id, unit.hash(), (short) member, signer,
                                                                    DigestAlgorithm.DEFAULT).signed())
                                         .addCommits(Adder.commit(id, unit.hash(), (short) member, signer,
                                                                  DigestAlgorithm.DEFAULT).signed()));
    }

    /** The unit kept need not be the one that was checked. One that nobody can read harms only its maker */
    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void aMalformedFirstUnitKeepsNoOtherOut(int size) throws Exception {
        var node = new Node(size, 0);
        var faulty = size - 1;
        var unit = dealings(node.members, 1, faulty).getFirst().toPreUnit_s();
        var malformed = unit.toBuilder()
                            .setCrown(unit.getCrown().toBuilder().setControlHash(Digeste.newBuilder().setType((byte) 1)));
        node.processor()
            .updateFrom(Update.newBuilder()
                              .addMissings(Missing.newBuilder()
                                                  .setEpoch(1)
                                                  .setHaves(have(node.config, 1))
                                                  .addUnits(malformed)
                                                  .addUnits(unit))
                              .build(), node.members.get(faulty).getId());
        var good = dealings(node.members, 1, IntStream.range(1, node.f()).toArray());
        for (var u : good) {
            node.processor().updateFrom(carrying(node.config, 1, List.of(u)), node.members.get(u.creator()).getId());
        }

        node.finishEpoch(0);

        assertEquals(List.of(0, 1), node.opened);
        assertTrue(TestMembers.adder(node.ethereal, 1).getDag().get(PreUnit.id(0, (short) 0, 1)) != null,
                   "its own first unit is lost");
        assertTrue(node.holds(1, good));
    }

    /** The thread that makes this member's units may open the epoch, and is not kept with what others are said to have made */
    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void ofAFirstMessageOnlyItsSendersUnitIsKept(int size) throws Exception {
        var node = new Node(size, 0);
        var own = dealings(node.members, 1, 1).getFirst();
        var sent = new ArrayList<>(List.of(own));
        for (var i = 0; i < 10; i++) {
            sent.add(dealing(size, 2, 1, proofOfEndOf(0), node.members.get(1))); // not signed by 2
        }
        node.processor().updateFrom(carrying(node.config, 1, sent), node.members.get(1).getId());
        assertEquals(List.of(0), node.opened);
        var checked = node.verified(2);

        node.finishEpoch(0);

        assertEquals(List.of(0, 1), node.opened);
        assertEquals(checked, node.verified(2));
        assertTrue(node.holds(1, List.of(own)));
    }

    /** Gossip goes fast again when something was lost, and only then */
    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void tellsWhenItLacksSomething(int size) throws Exception {
        var node = new Node(size, 0);
        var lacks = new AtomicInteger();
        node.processor().whenLacking(lacks::incrementAndGet);
        var from = node.members.get(1).getId();

        node.processor().gossip(DigestAlgorithm.DEFAULT.getOrigin());
        node.processor().update(carrying(node.config, 0, List.of()), from);
        assertEquals(0, lacks.get());

        var first = carrying(node.config, 0, List.of(dealing(size, 1, 0, ByteString.EMPTY, node.members.get(1))));
        node.processor().update(first, from);
        assertEquals(1, lacks.get(), "gossip has brought it a unit");
        node.processor().update(first, from);
        assertEquals(1, lacks.get(), "it was here already");
        node.processor().gossip(DigestAlgorithm.DEFAULT.getOrigin());
        assertEquals(1, lacks.get());

        // one of the next is kept until that opens, and any other is lost
        var next = carrying(node.config, 1, dealings(node.members, 1, 1));
        node.processor().updateFrom(next, from);
        assertEquals(1, lacks.get());
        node.processor().updateFrom(next, from);
        assertEquals(2, lacks.get());
        node.processor().updateFrom(carrying(node.config, 2, dealings(node.members, 2, 1)), from);
        assertEquals(3, lacks.get());

        // nobody votes for the unit
        assertTrue(Utils.waitForCondition(10_000, 20, () -> {
            var before = lacks.get();
            node.processor().gossip(DigestAlgorithm.DEFAULT.getOrigin());
            return lacks.get() > before;
        }));
    }

    /** The other road a unit comes by: the answer to this node's own request */
    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void theMessageWhichReachesTheThresholdIsTakenWhole(int size) throws Exception {
        var node = new Node(size, 0);
        var units = dealings(node.members, 1, IntStream.rangeClosed(1, node.f() + 1).toArray());

        node.processor().update(carrying(node.config, 1, units));

        assertEquals(List.of(0, 1), node.opened);
        assertTrue(node.holds(1, units));
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void aMemberCountsOnceHoweverManyDealingsItSends(int size) throws Exception {
        var node = new Node(size, 0);
        var one = dealings(node.members, 1, 1).getFirst();
        var fork = dealings(node.members, 1, 1).getFirst(); // another salt, so another unit
        assertFalse(one.hash().equals(fork.hash()), "setup: not a fork");
        var units = new ArrayList<Unit>();
        for (var i = 0; i <= node.f(); i++) {
            units.add(one);
        }
        units.add(fork);
        units.addAll(dealings(node.members, 1, IntStream.rangeClosed(2, node.f()).toArray())); // f members in all

        node.processor().updateFrom(carrying(node.config, 1, units));
        node.processor().updateFrom(carrying(node.config, 1, units));
        assertEquals(List.of(0), node.opened);

        node.processor().updateFrom(carrying(node.config, 1, dealings(node.members, 1, node.f() + 1)));
        assertEquals(List.of(0, 1), node.opened);

        // Once the epoch is open, the fork is caught as any fork is
        node.processor().updateFrom(carrying(node.config, 1, List.of(one)));
        assertFalse(node.blacklist.isBlacklisted((short) 1));
        node.processor().updateFrom(carrying(node.config, 1, List.of(fork)));
        assertTrue(node.blacklist.isBlacklisted((short) 1));
    }

    /**
     * Signatures are checked for what is still needed: not again for a member already counted, and for no one once f+1
     * are
     */
    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void aCountedMembersDealingIsNotVerifiedAgain(int size) throws Exception {
        var node = new Node(size, 0);
        var one = carrying(node.config, 1, dealings(node.members, 1, 1));

        node.processor().updateFrom(one);
        node.processor().updateFrom(one);

        assertEquals(1, node.verified(1));
        assertEquals(List.of(0), node.opened);
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void noDealingIsVerifiedOnceEnoughAreCounted(int size) throws Exception {
        var node = new Node(size, 0);
        var beyond = node.f() + 2; // one more than it takes
        var units = dealings(node.members, 1, IntStream.rangeClosed(1, beyond).toArray());

        node.processor().updateFrom(carrying(node.config, 1, units));

        assertEquals(List.of(0, 1), node.opened);
        assertEquals(2, node.verified(1), "once to count it, once to take it");
        assertEquals(1, node.verified(beyond), "only to take it");
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void aBlacklistedMembersDealingDoesNotCount(int size) throws Exception {
        var node = new Node(size, 0);
        node.blacklist.blacklist((short) 1);

        node.processor()
            .updateFrom(carrying(node.config, 1,
                                 dealings(node.members, 1, IntStream.rangeClosed(1, node.f() + 1).toArray())));

        assertEquals(List.of(0), node.opened);
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void aDealingWhoseSignatureDoesNotVerifyDoesNotCount(int size) throws Exception {
        var node = new Node(size, 0);
        var units = new ArrayList<>(dealings(node.members, 1, IntStream.rangeClosed(1, node.f()).toArray()));
        // In the name of one more member, signed by member 1
        units.add(dealing(size, node.f() + 1, 1, proofOfEndOf(0), node.members.get(1)));
        var sent = carrying(node.config, 1, units);
        // In the name of no member
        var nobody = units.getFirst().toPreUnit_s().toBuilder().setId(PreUnit.id(0, (short) size, 1)).build();

        node.processor()
            .updateFrom(sent.toBuilder()
                            .setMissings(0, sent.getMissings(0).toBuilder().addUnits(nobody))
                            .build());

        assertEquals(List.of(0), node.opened);
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void onlyAWellFormedFirstUnitOfTheNextEpochCounts(int size) throws Exception {
        var node = new Node(size, 0);
        var other = node.f() + 1;
        var signer = node.members.get(other);
        var units = new ArrayList<>(dealings(node.members, 1, IntStream.rangeClosed(1, node.f()).toArray()));
        units.add(dealing(size, other, 1, ByteString.copyFromUtf8("not a proof"), signer));
        units.add(dealing(size, other, 1, proofOfEndOf(1), signer)); // the proof of another epoch's end
        units.add(dealing(size, other, 2, proofOfEndOf(1), signer)); // of another epoch
        var oversize = EpochProof.newBuilder()
                                 .setSignature(new JohnHancock(SignatureAlgorithm.DEFAULT, new byte[2 * MAX_SIZE],
                                                               ULong.MIN).toSig())
                                 .setMsg(Proof.newBuilder().setEncodedId(PreUnit.id(10, (short) 0, 0)))
                                 .build()
                                 .toByteString();
        units.add(dealing(size, other, 1, oversize, signer));
        var parents = new Unit[size];
        for (var creator = 1; creator < size; creator++) {
            parents[creator] = dealings(node.members, 1, creator).getFirst();
        }
        units.add(PreUnit.newFreeUnit((short) other, 1, parents, 1, proofOfEndOf(0), DigestAlgorithm.DEFAULT, signer));

        node.processor().updateFrom(carrying(node.config, 1, units));

        assertEquals(List.of(0), node.opened);
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void theDealersOfOneEpochAreNotCountedForTheNext(int size) throws Exception {
        var node = new Node(size, 0);
        var quorum = IntStream.rangeClosed(1, node.f() + 1).toArray();

        // Not remembered: the epoch after the next
        node.processor().updateFrom(carrying(node.config, 2, dealings(node.members, 2, quorum)));
        node.processor().updateFrom(carrying(node.config, 1, dealings(node.members, 1, quorum)));
        assertEquals(List.of(0, 1), node.opened);

        // Nor carried over, when the dealings of others opened the epoch
        node.processor().updateFrom(carrying(node.config, 2, dealings(node.members, 2, 1)));
        assertEquals(List.of(0, 1), node.opened);
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void theDealersAreForgottenWhenThisMemberDealsItself(int size) throws Exception {
        var node = new Node(size, 0);
        node.processor()
            .updateFrom(carrying(node.config, 1,
                                 dealings(node.members, 1, IntStream.rangeClosed(1, node.f()).toArray())));

        node.finishEpoch(0);
        assertEquals(List.of(0, 1), node.opened);

        // A member not among those f: were they still counted, this would be the f+1st
        node.processor().updateFrom(carrying(node.config, 2, dealings(node.members, 2, node.f() + 1)));
        assertEquals(List.of(0, 1), node.opened);
    }

    /**
     * Members which hold three epochs and have opened the fourth no longer hold the first. An epoch number is not
     * evidence, f+1 signed dealings of such epochs are
     */
    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void aMemberLeftTooFarBehindIsToldOnceOnTheWordOfFPlusOne(int size) throws Exception {
        var node = new Node(size, 0);
        var told = new ArrayList<Integer>();
        node.ethereal.whenHalted(told::add);
        var reply = node.processor().gossip(Gossip.newBuilder().addHaves(have(node.config, 3)).build());
        assertTrue(reply.getMissingsList().stream().anyMatch(m -> m.getEpoch() == 3),
                   "it does not ask for what was named");
        assertFalse(requested(node).contains(3), "it keeps what was named");

        node.processor()
            .updateFrom(carrying(node.config, 3,
                                 dealings(node.members, 3, IntStream.rangeClosed(1, node.f()).toArray())));
        assertEquals(List.of(), told);

        // Of a later one still: it counts with those before
        node.processor().updateFrom(carrying(node.config, 4, dealings(node.members, 4, node.f() + 1)));
        assertEquals(List.of(0), told);

        node.processor().updateFrom(carrying(node.config, 5, dealings(node.members, 5, node.f() + 2)));
        assertEquals(List.of(0), told);
        assertEquals(List.of(0), node.opened);

        // While it is halted it still learns that later ones are lost as well
        var order = Ethereal.class.getDeclaredField("order");
        order.setAccessible(true);
        // of f+1 members the newest seen is of epoch 4 or later with four members, and of 3 or later with seven
        assertEquals(size == 4 ? 2 : 1, ((EpochOrder) order.get(node.ethereal)).firstWanted());
        node.processor()
            .updateFrom(carrying(node.config, 6,
                                 dealings(node.members, 6, IntStream.rangeClosed(1, node.f() + 1).toArray())));
        assertEquals(4, ((EpochOrder) order.get(node.ethereal)).firstWanted());
        assertEquals(List.of(0), told);
    }

    /** Peers two epochs on still hold the one this member is in, so it can still be had */
    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void dealingsTwoEpochsOnTellNothing(int size) throws Exception {
        var node = new Node(size, 0);
        var told = new ArrayList<Integer>();
        node.ethereal.whenHalted(told::add);

        node.processor()
            .updateFrom(carrying(node.config, 2,
                                 dealings(node.members, 2, IntStream.range(1, size).toArray())));

        assertEquals(List.of(), told);
        assertFalse(requested(node).contains(2));
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void farDealersAreForgottenWhenThisMemberHasTheEpoch(int size) throws Exception {
        var node = new Node(size, 0);
        var told = new ArrayList<Integer>();
        node.ethereal.whenHalted(told::add);
        node.processor()
            .updateFrom(carrying(node.config, 3,
                                 dealings(node.members, 3, IntStream.rangeClosed(1, node.f()).toArray())));

        // all of epoch 0 is ordered: the first it lacks is epoch 1, which who has opened epoch 3 still holds
        var order = Ethereal.class.getDeclaredField("order");
        order.setAccessible(true);
        var lacking = EpochOrder.class.getDeclaredField("epoch");
        lacking.setAccessible(true);
        lacking.set(order.get(node.ethereal), 1);
        node.processor().updateFrom(carrying(node.config, 4, dealings(node.members, 4, node.f() + 1)));

        assertEquals(List.of(), told);

        node.processor()
            .updateFrom(carrying(node.config, 4,
                                 dealings(node.members, 4,
                                          IntStream.rangeClosed(node.f() + 2, 2 * node.f() + 1).toArray())));

        assertEquals(List.of(1), told);
    }

    /**
     * The same through the messages members really send: a peer further on starts an exchange, the one behind asks in
     * its reply for what the peer named, and is told
     */
    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void aMemberCutOffForThreeEpochsIsToldOnceItHearsAPeer(int size) throws Exception {
        leftThreeBehind(size, _ -> {
        });
    }

    /**
     * One message naming an epoch no one has, sent to every member once, is not kept: it neither stands in the way of
     * the real ones nor is passed on
     */
    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void oneBogusFarNameDoesNotHideThatAMemberIsLeftBehind(int size) throws Exception {
        leftThreeBehind(size, nodes -> nodes.forEach(
        n -> n.processor().gossip(Gossip.newBuilder().addHaves(have(n.config, 1_000_000)).build())));
    }

    /** Member 0 hears nothing while the others go through three epochs, then exchanges with one of them */
    private void leftThreeBehind(int size, Consumer<List<Node>> meanwhile) throws Exception {
        var nodes = new ArrayList<Node>();
        for (var pid = 0; pid < size; pid++) {
            var node = new Node(size, pid);
            node.ethereal.start();
            started.add(node.ethereal);
            nodes.add(node);
        }
        var cut = nodes.getFirst();
        var others = nodes.subList(1, size);
        var told = new CopyOnWriteArrayList<Integer>();
        cut.ethereal.whenHalted(told::add);
        for (var epoch = 0; epoch < 3; epoch++) {
            for (var node : others) {
                node.finishEpoch(epoch);
            }
            var next = epoch + 1;
            until(() -> {
                for (var a : others) {
                    for (var b : others) {
                        if (a != b) {
                            exchange(a, b);
                        }
                    }
                }
                return others.stream().allMatch(n -> n.firstUnits(next) == size - 1);
            }, "the others did not all get to epoch " + next);
        }
        meanwhile.accept(nodes);

        until(() -> {
            exchange(cut, others.getFirst());
            exchange(others.getFirst(), cut);
            return !told.isEmpty();
        }, "the member left behind was not told");

        assertEquals(List.of(0), told); // whether or not it has opened the next by then, which the others hold
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    @SuppressWarnings("deprecation")
    public void completeItWithoutAnEpochNamesTheCurrentOne(int size) throws Exception {
        var node = new Node(size, 0);
        node.finishEpoch(0);

        node.ethereal.completeIt();

        var completedAt = Ethereal.class.getDeclaredField("completedAt");
        completedAt.setAccessible(true);
        assertEquals(1, completedAt.get(node.ethereal));
    }

    /** Unchanged: a member which reaches the end of an epoch itself deals the next, and needs no one else to */
    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void aMemberWhichFinishesAnEpochOpensTheNextAlone(int size) throws Exception {
        var node = new Node(size, 0);

        node.finishEpoch(0);

        assertEquals(List.of(0, 1), node.opened);
        assertEquals(0, TestMembers.adder(node.ethereal, 1).getDag().maxView().heights()[0], "it did not deal");
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void aMemberWhichHearsOfALaterEpochAsksForTheNextOne(int size) throws Exception {
        for (var heard : new int[] { 1, 2 }) {
            var requester = new Node(size, 0);
            assertEquals(List.of(0), requested(requester));
            requester.processor()
                     .update(Update.newBuilder()
                                   .addMissings(Missing.newBuilder()
                                                       .setEpoch(heard)
                                                       .setHaves(have(requester.config, heard)))
                                   .build());
            assertEquals(List.of(0, 1), requested(requester).stream().sorted().toList(), "heard of: " + heard);

            var responder = new Node(size, 0);
            var reply = responder.processor()
                                 .gossip(Gossip.newBuilder().addHaves(have(responder.config, heard)).build());
            assertTrue(reply.getMissingsList().stream().anyMatch(m -> m.getEpoch() == 1), "heard of: " + heard);
            assertEquals(List.of(0), responder.opened);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void aLaggingMemberPullsTheDealingsAndLosesNoUnit(int size) throws Exception {
        catchUp(size, true);
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 7 })
    public void aLaggingMemberIsSentTheDealingsAndLosesNoUnit(int size) throws Exception {
        catchUp(size, false);
    }

    /**
     * Members 1 to f+1 finish epoch 0 and deal epoch 1. The others are still in epoch 0: member 0 joins them, then every
     * member follows, and every member ends with the first unit of every other.
     */
    private void catchUp(int size, boolean laggardAsks) throws Exception {
        var nodes = new ArrayList<Node>();
        for (var pid = 0; pid < size; pid++) {
            var node = new Node(size, pid);
            node.ethereal.start();
            started.add(node.ethereal);
            nodes.add(node);
        }
        var laggard = nodes.getFirst();
        var dealers = nodes.subList(1, laggard.f() + 2);
        for (var dealer : dealers) {
            dealer.finishEpoch(0);
        }

        until(() -> {
            for (var dealer : dealers) {
                if (laggardAsks) {
                    exchange(laggard, dealer);
                } else {
                    exchange(dealer, laggard);
                }
            }
            return laggard.opened.contains(1);
        }, "the lagging member did not join epoch 1");

        until(() -> {
            for (var a : nodes) {
                for (var b : nodes) {
                    if (a != b) {
                        exchange(a, b);
                    }
                }
            }
            return nodes.stream().allMatch(n -> n.firstUnits(1) == size);
        }, "not every member has the first unit of every member in epoch 1");
        nodes.forEach(n -> assertEquals(List.of(0, 1), n.opened));
        nodes.forEach(n -> IntStream.range(0, size)
                                    .forEach(c -> assertFalse(n.blacklist.isBlacklisted((short) c),
                                                              "a member dealt twice: " + c)));
    }

    /** Gossip rounds until the condition: what a member does with a unit it is given is done on another thread */
    private static void until(BooleanSupplier round, String failure) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!round.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, failure);
            Thread.yield();
        }
    }

    private static void exchange(Node from, Node to) {
        var reply = to.processor().gossip(from.processor().gossip(DigestAlgorithm.DEFAULT.getOrigin()));
        to.processor().updateFrom(from.processor().update(reply));
    }

    private static List<Integer> requested(Node node) {
        return node.processor()
                   .gossip(DigestAlgorithm.DEFAULT.getOrigin())
                   .getHavesList()
                   .stream()
                   .map(Have::getEpoch)
                   .toList();
    }

    /** One member's Ethereal. Epoch 0 is open, and it has made no unit unless it is started. */
    private static class Node {
        private final List<SigningMember> members;
        private final Config              config;
        private final List<Integer>       opened    = new CopyOnWriteArrayList<>();
        private final BlacklistStore      blacklist = new BlacklistStore.InMemoryBlacklistStore();
        private final Ethereal            ethereal;
        private final Verifier[]          verifiers;

        private Node(int size, int pid) throws Exception {
            members = TestMembers.of(size);
            config = Config.newBuilder()
                           .setnProc((short) size)
                           .setPid((short) pid)
                           .setEpochsHeld(3)
                           .setSigner(members.get(pid))
                           .setSeats(IntStream.range(0, size)
                                              .boxed()
                                              .collect(Collectors.toMap(i -> members.get(i).getId(), Integer::shortValue)))
                           .build();
            verifiers = members.stream()
                               .map(m -> mock(Verifier.class, delegatesTo(m)))
                               .toArray(Verifier[]::new);
            ethereal = new Ethereal(config, MAX_SIZE, mock(DataSource.class), (_, _) -> {
            }, opened::add, "dealings " + pid, verifiers, blacklist);
            ethereal.processor().gossip(Gossip.newBuilder().addHaves(have(config, 0)).build());
            assertEquals(List.of(0), opened);
        }

        /** How often a signature of this member has been checked */
        private int verified(int creator) {
            return mockingDetails(verifiers[creator]).getInvocations().size();
        }

        private int f() {
            return (members.size() - 1) / 3;
        }

        private Processor processor() {
            return ethereal.processor();
        }

        private boolean holds(int epoch, List<Unit> units) throws ReflectiveOperationException {
            var adder = TestMembers.adder(ethereal, epoch);
            return units.stream()
                        .allMatch(u -> adder.getWaiting().containsKey(u.hash()) || adder.getDag().contains(u.hash()));
        }

        /** The members whose first unit of the epoch is in this member's DAG */
        private long firstUnits(int epoch) {
            try {
                var heights = TestMembers.adder(ethereal, epoch).getDag().maxView().heights();
                return IntStream.range(0, heights.length).filter(i -> heights[i] >= 0).count();
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        /** What is kept for the epoch that is not open yet, by member */
        @SuppressWarnings("unchecked")
        private Map<Short, Missing> early() throws ReflectiveOperationException {
            var field = Ethereal.class.getDeclaredField("early");
            field.setAccessible(true);
            return Map.copyOf((Map<Short, Missing>) field.get(ethereal));
        }

        /** The members whose commit to this unit is counted */
        @SuppressWarnings("unchecked")
        private Set<Short> committed(int epoch, Unit unit) throws ReflectiveOperationException {
            var field = Adder.class.getDeclaredField("commits");
            field.setAccessible(true);
            var commits = (Map<Digest, Set<Short>>) field.get(TestMembers.adder(ethereal, epoch));
            return Set.copyOf(commits.getOrDefault(unit.hash(), Set.of()));
        }

        /** This member reaches the end of an epoch itself: its creator deals the next */
        private void finishEpoch(int epoch) throws ReflectiveOperationException {
            var field = Ethereal.class.getDeclaredField("creator");
            field.setAccessible(true);
            var newEpoch = Creator.class.getDeclaredMethod("newEpoch", int.class, ByteString.class, int.class);
            newEpoch.setAccessible(true);
            newEpoch.invoke(field.get(ethereal), epoch + 1, proofOfEndOf(epoch), epoch);
        }
    }
}
