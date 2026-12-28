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
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.proto.Commit;
import com.hellblazer.delos.ethereal.proto.Have;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.PreUnit_s;
import com.hellblazer.delos.ethereal.proto.SignedCommit;
import com.hellblazer.delos.ethereal.proto.SignedPreVote;
import com.hellblazer.delos.membership.SigningMember;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What one member of four can send another to keep it from the units the rest agree on. Member 1 is the faulty one, and
 * member 0 receives.
 */
public class HostileMessageTest {
    private static final int TOO_HIGH = 4 << 16;

    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;

    private final Set<Digest>         failed = new HashSet<>();
    private       Adder               adder;
    private       Dag                 dag;
    private       List<SigningMember> members;
    private       Verifier[]          verifiers;

    @BeforeEach
    public void before() throws Exception {
        members = TestMembers.of(4);
        verifiers = members.toArray(Verifier[]::new);
        node(Config.newBuilder());
    }

    @Test
    public void anAlteredCopyDoesNotKeepTheUnitOut() {
        var unit = dealing(2, "good");

        send(unit.toPreUnit_s().toBuilder().setData(ByteString.copyFromUtf8("altered")).build());
        assertFalse(adder.getWaiting().containsKey(unit.hash()));
        agree(unit, 1, 2, 3);

        assertTrue(dag.contains(unit.hash()), "the unit was refused because of a bad copy of it");
    }

    @Test
    public void aPaddedCopyIsTakenAsTheUnitItCarries() {
        var unit = dealing(2, "good");
        var padding = UnknownFieldSet.Field.newBuilder()
                                           .addLengthDelimited(ByteString.copyFrom(new byte[2 * 1024 * 1024]))
                                           .build();

        send(unit.toPreUnit_s()
                 .toBuilder()
                 .setUnknownFields(UnknownFieldSet.newBuilder().addField(1000, padding).build())
                 .build());

        assertEquals(unit.toPreUnit_s(), adder.getWaiting().get(unit.hash()).serialized(), "the padding is passed on");
    }

    /** The signature covers the fields end to end, so bytes moved from one into the next still verify */
    @Test
    public void contentMovedBetweenFieldsIsRefused() {
        var unit = dealing(2, "sixteen bytes...");
        var signed = unit.toPreUnit_s();
        var bytes = PreUnit.forSigning(unit.id(), unit.view(), unit.data(), signed.getSalt().toByteArray());
        var all = ByteString.EMPTY;
        for (var b : bytes) {
            all = all.concat(ByteString.copyFrom(b.duplicate()));
        }
        var tail = all.substring(8 + unit.data().size() - 4);
        var heights = new int[4];
        var in = ByteBuffer.wrap(tail.toByteArray());
        for (int i = 0; i < heights.length; i++) {
            heights[i] = in.getInt();
        }
        var control = unit.view().controlHash().toByteBuffer().remaining();
        var controlBytes = new byte[control];
        in.get(controlBytes);
        var salt = new byte[in.remaining()];
        in.get(salt);
        var moved = new PreUnit.preUnit((short) 2, 0, 0, unit.hash(),
                                        new Crown(heights, new Digest(ALGO, controlBytes)),
                                        unit.data().substring(0, unit.data().size() - 4), unit.signature(), salt);
        assertTrue(moved.verify(members.toArray(Verifier[]::new)), "setup: the moved content does not verify");

        send(moved.toPreUnit_s());
        assertFalse(adder.getWaiting().containsKey(unit.hash()), "other content was taken for the unit");
        agree(unit, 1, 2, 3);

        assertEquals(unit.data(), dag.get(unit.hash()).data());
    }

    @Test
    public void aCrownOfTheWrongSizeIsRefusedAndTheMessageGoesOn() {
        var good = dealing(2, "good");
        for (int size : new int[] { 0, 3, 4, 5, 100, TOO_HIGH }) {
            var heights = new int[size == TOO_HIGH ? 4 : size];
            Arrays.fill(heights, -1);
            if (size == TOO_HIGH) {
                heights[3] = 1 << 16; // which the id of a parent has no room for
            } else if (size == 4) {
                heights[3] = -2;
            }
            var crown = new Crown(heights, ALGO.getOrigin());
            var id = PreUnit.id(0, (short) 1, 0);
            var salt = new byte[ALGO.digestLength()];
            var data = ByteString.copyFromUtf8("wide");
            var signature = PreUnit.sign(members.get(1), id, crown, data, salt);
            var wide = new PreUnit.preUnit((short) 1, 0, 0, PreUnit.hashOf(id, crown, data, salt, ALGO), crown, data,
                                           signature, salt);

            adder.updateFrom(votes(wide, 1, 2, 3).addUnits(wide.toPreUnit_s()).build());

            assertFalse(adder.getWaiting().containsKey(wide.hash()), "taken with heights: " + size);
        }
        agree(good, 1, 2, 3);
        assertTrue(dag.contains(good.hash()));
    }

    @Test
    public void aUnitWhichSkipsTheOneBeforeItIsRefused() {
        var heights = new int[] { 0, 0, 0, 0 };
        var id = PreUnit.id(2, (short) 1, 0);
        var salt = new byte[ALGO.digestLength()];
        var crown = new Crown(heights, ALGO.getOrigin());
        var signature = PreUnit.sign(members.get(1), id, crown, ByteString.EMPTY, salt);
        var skips = new PreUnit.preUnit((short) 1, 0, 2, PreUnit.hashOf(id, crown, ByteString.EMPTY, salt, ALGO), crown,
                                        ByteString.EMPTY, signature, salt);

        send(skips.toPreUnit_s());

        assertFalse(adder.getWaiting().containsKey(skips.hash()));
    }

    /** What is sent of a long chain is what the one who lacks it can take */
    @Test
    public void onlyTheHeightsThePartnerCanTakeAreSent() {
        var below = new Unit[4];
        for (int height = 0; height < 8; height++) {
            var level = new Unit[4];
            for (int creator = 0; creator < 4; creator++) {
                level[creator] = PreUnit.newFreeUnit((short) creator, 0, below.clone(), height, ByteString.EMPTY, ALGO,
                                                     members.get(creator));
            }
            adder.produce(level[0]);
            for (int creator = 1; creator < 4; creator++) {
                agree(level[creator], 1, 2, 3);
            }
            below = level;
        }
        assertArrayEquals(new int[] { 7, 7, 7, 7 }, dag.maxView().heights(), "setup: the chains were not output");

        var sent = adder.updateFor(nothing()).getUnitsList();

        assertEquals(12, sent.size());
        assertTrue(sent.stream().allMatch(u -> PreUnit.decode(u.getId()).height() < 3));
    }

    @Test
    public void aForkHeldGivesWayToTheOneTheOthersCommitted() {
        var fork = dealing(1, "for member 0");
        var agreed = dealing(1, "for the others");
        var second = dealing(2, "2");
        var third = dealing(3, "3");
        adder.produce(dealing(0, "0"));
        send(fork.toPreUnit_s());

        // Both forks and an honest unit in one message: the equivocation must not cost the honest unit
        adder.updateFrom(votes(second, 2, 3).addUnits(agreed.toPreUnit_s()).addUnits(second.toPreUnit_s()).build());
        assertTrue(adder.getBlacklistStore().isBlacklisted((short) 1));
        assertTrue(dag.contains(second.hash()), "the rest of the message was dropped");
        agree(third, 2, 3);

        agree(agreed, 2, 3);
        assertTrue(adder.getWaiting().containsKey(fork.hash()), "setup: it gave way before the commits were counted");
        agree(agreed, 2, 3);

        assertTrue(dag.contains(agreed.hash()), "the unit the others output is never output here");
        assertFalse(adder.getWaiting().containsKey(fork.hash()));
        assertEquals(Set.of(fork.hash()), ownPrevotesAt(agreed.id()), "both forks were prevoted");

        var child = PreUnit.newFreeUnit((short) 2, 0, new Unit[] { null, agreed, second, third }, 1,
                                        ByteString.EMPTY, ALGO, members.get(2));
        agree(child, 2, 3);
        assertTrue(dag.contains(child.hash()), "an honest unit built on it is never output here");
    }

    @Test
    public void aForkWhichOnlyTheFaultyMemberCommitsIsRefused() {
        var fork = dealing(1, "a");
        var other = dealing(1, "b");
        send(fork.toPreUnit_s());

        agree(other, 1);
        agree(other, 1);

        assertTrue(adder.getWaiting().containsKey(fork.hash()));
        assertFalse(adder.getWaiting().containsKey(other.hash()));
    }

    /** Else one honest member's prevote and a faulty member's commit would make this member commit, or change, a fork */
    @Test
    public void aVoteOfOneKindIsNotTakenForTheOther() {
        var unit = dealing(2, "a");
        var prevote = Adder.prevote(unit.id(), unit.hash(), (short) 3, members.get(3), ALGO).signed();
        var commit = Adder.commit(unit.id(), unit.hash(), (short) 3, members.get(3), ALGO).signed();
        assertEquals(prevote.getVote().toByteString(), commit.getCommit().toByteString(), "setup: they differ anyway");

        adder.updateFrom(Missing.newBuilder()
                                .setEpoch(0)
                                .addCommits(SignedCommit.newBuilder()
                                                        .setSignature(prevote.getSignature())
                                                        .setCommit(commit.getCommit()))
                                .addPrevotes(SignedPreVote.newBuilder()
                                                          .setSignature(commit.getSignature())
                                                          .setVote(prevote.getVote()))
                                .build());

        assertTrue(adder.getCommits().isEmpty());
        assertTrue(adder.getPrevotes().isEmpty());
        assertTrue(adder.getSignedCommits().isEmpty());
        assertTrue(adder.getSignedPrevotes().isEmpty());
    }

    /** This member holds a unit whose parent it lacks. Its own prevote comes back to it as a commit it has not made */
    @Test
    public void itsOwnPrevoteSentBackDoesNotKeepItFromCommitting() {
        var parents = new Unit[4];
        for (int i = 0; i < 4; i++) {
            parents[i] = dealing(i, "" + i);
        }
        adder.produce(parents[0]);
        agree(parents[2], 2, 3);
        agree(parents[3], 2, 3);
        var unit = PreUnit.newFreeUnit((short) 2, 0, parents, 1, ByteString.EMPTY, ALGO, members.get(2));
        agree(unit, 2, 3);
        assertEquals(Adder.State.WAITING_FOR_PARENTS, adder.getWaiting().get(unit.hash()).state(), "setup");
        var own = Adder.prevote(unit.id(), unit.hash(), (short) 0, members.get(0), ALGO).signed();
        adder.updateFrom(Missing.newBuilder()
                                .setEpoch(0)
                                .addCommits(SignedCommit.newBuilder()
                                                        .setSignature(own.getSignature())
                                                        .setCommit(Commit.newBuilder()
                                                                         .setUnit(unit.id())
                                                                         .setHash(unit.hash().toDigeste())
                                                                         .setSource(0)))
                                .build());

        agree(parents[1], 2, 3);

        assertTrue(dag.contains(unit.hash()), "an honest unit is never output here");
    }

    /** The commit is counted before its member is found out */
    @Test
    public void aForkGivesWayOnlyToMoreCommitsThanCanBeFaulty() {
        var fork = dealing(1, "a");
        var other = dealing(1, "b");
        send(fork.toPreUnit_s());
        adder.updateFrom(votes(other, 1).build());
        assertEquals(Set.of((short) 1), adder.getCommits().get(other.hash()), "setup: the commit was not counted");

        send(other.toPreUnit_s());
        send(other.toPreUnit_s());

        assertTrue(adder.getWaiting().containsKey(fork.hash()));
        assertFalse(adder.getWaiting().containsKey(other.hash()));
    }

    @Test
    public void votesOfAnotherEpochAreNotTaken() {
        var id = PreUnit.id(0, (short) 2, 1);
        var digest = ALGO.digest("a unit of epoch 1");
        var votes = Missing.newBuilder().setEpoch(0);
        for (short member : new short[] { 0, 2 }) {
            votes.addPrevotes(Adder.prevote(id, digest, member, members.get(member), ALGO).signed());
            votes.addCommits(Adder.commit(id, digest, member, members.get(member), ALGO).signed());
        }

        adder.updateFrom(votes.build());

        assertTrue(adder.getSignedPrevotes().isEmpty(), "kept, and this member's own for good");
        assertTrue(adder.getSignedCommits().isEmpty());
        assertTrue(adder.getPrevotes().isEmpty(), "charged to the honest member which made it");
        assertTrue(adder.getCommits().isEmpty());
    }

    /**
     * The number a signature carries takes room and is not signed. A key alone, which is what the members of a committee
     * are known by, does not look at it
     */
    @Test
    public void aCopyMadeTooLargeDoesNotCostTheUnitItsVotes() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 1, 2, 3 });
        var key = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy);
        verifiers[1] = new Verifier.DefaultVerifier(key.getPublic());
        var unit = TestMembers.dealing(4, 1, 0, ByteString.copyFromUtf8("as large as may be"),
                                       new Signer.SignerImpl(key.getPrivate(), ULong.valueOf(0)));
        var signed = unit.toPreUnit_s();
        node(Config.newBuilder(), signed.getSerializedSize());
        var large = signed.toBuilder()
                          .setSignature(signed.getSignature().toBuilder().setSequenceNumber(Long.MAX_VALUE))
                          .build();
        assertTrue(large.getSerializedSize() > signed.getSerializedSize(), "setup: the copy is no larger");

        adder.updateFrom(votes(unit, 2, 3).build());
        send(large);
        assertFalse(adder.getWaiting().containsKey(unit.hash()) || dag.contains(unit.hash()),
                    "setup: the copy was taken");
        send(signed);

        assertTrue(dag.contains(unit.hash()), "the votes were forgotten, and are not sent again");
    }

    @Test
    public void aBlacklistedMembersUnitIsTakenOnceTheOthersCommitIt() {
        adder.getBlacklistStore().blacklist((short) 1);
        var unit = dealing(1, "agreed");

        send(unit.toPreUnit_s());
        assertFalse(adder.getWaiting().containsKey(unit.hash()));
        agree(unit, 2, 3);
        agree(unit, 2, 3);

        assertTrue(dag.contains(unit.hash()), "the others output it, and this member never does");
        assertEquals(Set.of(), ownPrevotesAt(unit.id()));
    }

    @Test
    public void aFloodOfVotesLeavesThisMembersOwnToOffer() throws Exception {
        var cache = 200;
        node(Config.newBuilder().setReplayCacheSize(cache));
        var own = dealing(0, "0");
        adder.produce(own);

        flood(cache * 5);

        var offered = adder.updateFor(nothing());
        assertTrue(offered.getPrevotesList().stream().anyMatch(p -> p.getVote().getSource() == 0));
        assertTrue(offered.getCommitsList().stream().anyMatch(c -> c.getCommit().getSource() == 0));
        assertTrue(adder.getSignedPrevotes().size() <= cache, "the cache is not bounded");
    }

    @Test
    public void aFloodOfVotesDoesNotHideTheVotesLacked() {
        flood(3000);
        var peer = new Adder(0, new Dag.DagImpl(config(Config.newBuilder()), 0), 1024 * 1024,
                             config(Config.newBuilder()), new HashSet<>(), members.toArray(Verifier[]::new),
                             new BlacklistStore.InMemoryBlacklistStore());
        var lacked = new ArrayList<Unit>();
        var votes = Missing.newBuilder().setEpoch(0);
        for (int i = 0; i < 50; i++) {
            var unit = dealing(2, "lacked " + i);
            lacked.add(unit);
            votes.addPrevotes(Adder.prevote(unit.id(), unit.hash(), (short) 2, members.get(2), ALGO).signed());
        }
        peer.updateFrom(votes.build());

        var offered = peer.updateFor(adder.have()).getPrevotesCount();

        assertTrue(offered >= lacked.size() - 1, "votes this member lacks are held back as had, offered: " + offered);
    }

    /**
     * All see the filter that a member keeps, and its seed. One that lies can look for a vote of its own that the filter
     * hides, and for others that make the sums the same. Nothing else happens here that has the filter replaced
     */
    @Test
    public void aVoteChosenToBeHiddenArrives() {
        // near what the filter has room for, as one with less in it hides next to nothing
        var builder = Missing.newBuilder().setEpoch(0);
        for (int i = 0; i < 150; i++) {
            var both = dealing(1, "both " + i);
            builder.addPrevotes(Adder.prevote(both.id(), both.hash(), (short) 1, members.get(1), ALGO).signed());
        }
        var known = builder.build();
        adder.updateFrom(known);
        var had = BloomFilter.<Digest>from(adder.have().getHavePreVotes());
        var hidden = IntStream.range(0, 1_000_000)
                              .mapToObj(i -> dealing(2, "hidden " + i))
                              .map(u -> Adder.prevote(u.id(), u.hash(), (short) 2, members.get(2), ALGO))
                              .filter(v -> had.contains(v.hash()))
                              .findFirst()
                              .orElseThrow();
        var peer = new Adder(0, new Dag.DagImpl(config(Config.newBuilder()), 0), 1024 * 1024,
                             config(Config.newBuilder()), new HashSet<>(), members.toArray(Verifier[]::new),
                             new BlacklistStore.InMemoryBlacklistStore());
        peer.updateFrom(known);
        peer.updateFrom(Missing.newBuilder().setEpoch(0).addPrevotes(hidden.signed()).build());
        assertTrue(peer.getSignedPrevotes().containsKey(hidden.hash()), "setup");

        var arrived = false;
        for (int i = 0; i < 10_000 && !arrived; i++) {
            adder.updateFor(withSumsOf(adder, peer.have()));
            arrived = peer.updateFor(withSumsOf(peer, adder.have())).getPrevotesCount() > 0;
        }
        assertTrue(arrived);
    }

    private static Have withSumsOf(Adder one, Have other) {
        return other.toBuilder().clearPrevoteSums().addAllPrevoteSums(one.have().getPrevoteSumsList()).build();
    }

    @Test
    public void nothingRefusedIsKept() {
        var unit = dealing(2, "good").toPreUnit_s();
        for (int i = 0; i < 100; i++) {
            var junk = members.get(1).sign(ByteString.copyFromUtf8("junk " + i));
            send(unit.toBuilder().setSignature(junk.toSig()).build());
        }
        assertTrue(failed.isEmpty(), "a digest is kept for every forgery: " + failed.size());
    }

    @Test
    public void whatFailedIsForgottenWithTheEpoch() {
        var parents = new Unit[4];
        for (short i = 0; i < 4; i++) {
            parents[i] = dealing(i, "" + i);
        }
        adder.produce(parents[0]);
        for (int i = 1; i < 4; i++) {
            agree(parents[i], 1, 2, 3);
        }
        var good = PreUnit.newFreeUnit((short) 1, 0, parents, 1, ByteString.EMPTY, ALGO, members.get(1));
        var crown = new Crown(good.view().heights(), ALGO.getLast());
        var salt = new byte[ALGO.digestLength()];
        var signature = PreUnit.sign(members.get(1), good.id(), crown, ByteString.EMPTY, salt);
        var bad = new PreUnit.preUnit((short) 1, 0, 1, PreUnit.hashOf(good.id(), crown, ByteString.EMPTY, salt, ALGO),
                                      crown, ByteString.EMPTY, signature, salt);
        agree(bad, 1, 2, 3);
        assertEquals(Set.of(bad.hash()), failed, "setup: a unit with the wrong control hash did not fail");

        adder.close();

        assertTrue(failed.isEmpty());
    }

    private void agree(PreUnit unit, int... voters) {
        adder.updateFrom(votes(unit, voters).addUnits(unit.toPreUnit_s()).build());
    }

    private Config config(Config.Builder builder) {
        return builder.setnProc((short) members.size()).setPid((short) 0).setSigner(members.get(0)).build();
    }

    private Unit dealing(int creator, String data) {
        return TestMembers.dealing(members.size(), creator, 0, ByteString.copyFromUtf8(data), members.get(creator));
    }

    private void flood(int size) {
        var flood = Missing.newBuilder().setEpoch(0);
        for (int i = 0; i < size; i++) {
            var id = PreUnit.id(1, (short) 1, 0);
            var digest = ALGO.digest("no unit " + i);
            flood.addPrevotes(Adder.prevote(id, digest, (short) 1, members.get(1), ALGO).signed());
            flood.addCommits(Adder.commit(id, digest, (short) 1, members.get(1), ALGO).signed());
        }
        adder.updateFrom(flood.build());
    }

    private void node(Config.Builder builder) {
        node(builder, 1024 * 1024);
    }

    private void node(Config.Builder builder, int maxSize) {
        var config = config(builder);
        dag = new Dag.DagImpl(config, 0);
        adder = new Adder(0, dag, maxSize, config, failed, verifiers,
                          new BlacklistStore.InMemoryBlacklistStore());
    }

    private Have nothing() {
        return TestMembers.have(config(Config.newBuilder()), 0);
    }

    private Set<Digest> ownPrevotesAt(long id) {
        var named = new HashSet<Digest>();
        adder.getSignedPrevotes().values().forEach(p -> {
            if (p.getVote().getSource() == 0 && p.getVote().getUnit() == id) {
                named.add(Digest.from(p.getVote().getHash()));
            }
        });
        return named;
    }

    private void send(PreUnit_s unit) {
        adder.updateFrom(Missing.newBuilder().setEpoch(0).addUnits(unit).build());
    }

    private Missing.Builder votes(PreUnit unit, int... voters) {
        var votes = Missing.newBuilder().setEpoch(0);
        for (var voter : voters) {
            var member = members.get(voter);
            votes.addPrevotes(Adder.prevote(unit.id(), unit.hash(), (short) voter, member, ALGO).signed());
            votes.addCommits(Adder.commit(unit.id(), unit.hash(), (short) voter, member, ALGO).signed());
        }
        return votes;
    }
}
