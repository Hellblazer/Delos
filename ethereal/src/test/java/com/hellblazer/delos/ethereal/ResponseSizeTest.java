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
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.proto.Commit;
import com.hellblazer.delos.ethereal.proto.EpochProof;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.PreVote;
import com.hellblazer.delos.ethereal.proto.SignedCommit;
import com.hellblazer.delos.ethereal.proto.SignedPreVote;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.SigningMember;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;

import static com.hellblazer.delos.ethereal.TestMembers.carrying;
import static com.hellblazer.delos.ethereal.TestMembers.have;
import static com.hellblazer.delos.ethereal.TestMembers.proofOfEndOf;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** gRPC refuses a message over 4 MiB, so a response which one faulty member can make larger ends gossip */
public class ResponseSizeTest {
    private static final DigestAlgorithm ALGO       = DigestAlgorithm.DEFAULT;
    private static final int             GRPC_LIMIT = 4 * 1024 * 1024;
    private static final int             BATCH      = 2 * 1024 * 1024;
    private static final int             EXCHANGES  = 200;

    private List<SigningMember> members;

    @BeforeEach
    public void before() throws Exception {
        members = TestMembers.of(4);
    }

    @Test
    public void aVoteWithMoreInItIsRefused() {
        var adder = node(0);
        var unit = dealing(2, 10);
        var commit = Adder.commit(unit.id(), unit.hash(), (short) 1, members.get(1), ALGO).signed();
        var prevote = Adder.prevote(unit.id(), unit.hash(), (short) 1, members.get(1), ALGO).signed();
        var padding = padding(1000);
        var paddedCommit = commit.getCommit().toBuilder().setUnknownFields(padding).build();
        var paddedPrevote = prevote.getVote().toBuilder().setUnknownFields(padding).build();

        adder.updateFrom(Missing.newBuilder()
                                .setEpoch(0)
                                .addCommits(commit.toBuilder().setUnknownFields(padding))
                                .addCommits(signed(paddedCommit))
                                .addPrevotes(prevote.toBuilder().setUnknownFields(padding))
                                .addPrevotes(signed(paddedPrevote))
                                .build());

        assertTrue(adder.getSignedCommits().isEmpty());
        assertTrue(adder.getSignedPrevotes().isEmpty());

        adder.updateFrom(Missing.newBuilder().setEpoch(0).addCommits(commit).addPrevotes(prevote).build());

        assertEquals(1, adder.getSignedCommits().size(), "the vote was refused because of a padded copy");
        assertEquals(1, adder.getSignedPrevotes().size(), "the vote was refused because of a padded copy");
    }

    /** The partner holds another unit of member 1 at that height, so it lacks this one however often it is sent */
    @Test
    public void aUnitWhichIsRefusedDoesNotKeepOutTheRest() {
        var sender = node(0);
        var partner = node(3);
        var honest = dealing(2, BATCH);
        var refused = dealing(1, BATCH);
        for (int less = 1; refused.hash().compareTo(honest.hash()) > 0; less++) {
            refused = dealing(1, BATCH - less); // so that it is the first in order
        }
        sender.updateFrom(Missing.newBuilder()
                                 .setEpoch(0)
                                 .addUnits(refused.toPreUnit_s())
                                 .addUnits(honest.toPreUnit_s())
                                 .build());
        assertEquals(2, sender.getWaiting().size(), "setup");
        partner.updateFrom(Missing.newBuilder().setEpoch(0).addUnits(dealing(1, 10).toPreUnit_s()).build());

        int exchanges = 0;
        while (!partner.getWaiting().containsKey(honest.hash()) && exchanges++ < EXCHANGES) {
            var response = sender.updateFor(partner.have());
            assertTrue(response.getSerializedSize() < GRPC_LIMIT, "too large: " + response.getSerializedSize());
            assertEquals(1, response.getUnitsCount());
            partner.updateFrom(response);
        }

        assertTrue(partner.getWaiting().containsKey(honest.hash()), "the honest unit was never sent");
    }

    @Test
    public void aFloodOfVotesLeavesRoomForItsOwnVotesAndAUnit() {
        var sender = node(0);
        var unit = dealing(2, BATCH);
        sender.updateFrom(Missing.newBuilder().setEpoch(0).addUnits(unit.toPreUnit_s()).build());
        var votes = Missing.newBuilder().setEpoch(0);
        for (int i = 0; i < 9_500; i++) {
            var junk = ALGO.digest("junk " + i);
            votes.addCommits(Adder.commit(PreUnit.id(0, (short) 1, 0), junk, (short) 1, members.get(1), ALGO).signed());
            votes.addPrevotes(Adder.prevote(PreUnit.id(0, (short) 1, 0), junk, (short) 1, members.get(1), ALGO).signed());
        }
        sender.updateFrom(votes.build());
        var held = sender.getSignedCommits().values().stream().mapToInt(SignedCommit::getSerializedSize).sum()
        + sender.getSignedPrevotes().values().stream().mapToInt(SignedPreVote::getSerializedSize).sum();
        assertTrue(held + BATCH > GRPC_LIMIT, "setup: it all fits: " + held);

        for (int i = 0; i < 5; i++) {
            var response = sender.updateFor(node(3).have());

            assertTrue(response.getSerializedSize() < GRPC_LIMIT, "too large: " + response.getSerializedSize());
            assertEquals(1, response.getUnitsCount());
            assertTrue(response.getCommitsCount() > 0);
            assertTrue(response.getPrevotesList().stream().anyMatch(p -> p.getVote().getSource() == 0),
                       "its own vote was crowded out");
        }
    }

    @Test
    public void allEpochsOfAResponseShareTheRoom() {
        var one = node(0);
        var other = node(0);
        one.updateFrom(Missing.newBuilder().setEpoch(0).addUnits(dealing(1, BATCH).toPreUnit_s()).build());
        other.updateFrom(Missing.newBuilder().setEpoch(0).addUnits(dealing(2, BATCH).toPreUnit_s()).build());
        var room = new Room();
        var lacking = node(3).have();

        var units = one.updateFor(lacking, one.have(), room).getUnitsCount()
        + other.updateFor(lacking, other.have(), room).getUnitsCount();

        assertEquals(1, units);
    }

    /** The digest of an honest unit with a word added would fail every look-up of that unit */
    @Test
    public void aVoteForADigestOfAnotherSizeIsRefused() {
        var adder = node(0);
        var unit = dealing(2, 10);
        var odd = unit.hash().toDigeste().toBuilder().addHash(1).build();
        adder.updateFrom(Missing.newBuilder()
                                .setEpoch(0)
                                .addCommits(signed(Commit.newBuilder().setUnit(unit.id()).setHash(odd).setSource(1).build()))
                                .addPrevotes(signed(PreVote.newBuilder().setUnit(unit.id()).setHash(odd).setSource(1).build()))
                                .build());

        assertTrue(adder.getSignedCommits().isEmpty());
        assertTrue(adder.getSignedPrevotes().isEmpty());

        var good = Missing.newBuilder().setEpoch(0).addUnits(unit.toPreUnit_s());
        for (short voter = 1; voter < 4; voter++) {
            good.addPrevotes(Adder.prevote(unit.id(), unit.hash(), voter, members.get(voter), ALGO).signed());
            good.addCommits(Adder.commit(unit.id(), unit.hash(), voter, members.get(voter), ALGO).signed());
        }
        adder.updateFrom(good.build());

        assertTrue(adder.getDag().contains(unit.hash()), "the unit was never output");
    }

    @Test
    public void whatAMemberAnswersIsBoundedOverItsEpochs() throws Exception {
        var config = config(0);
        var ethereal = new Ethereal(config, BATCH + 8 * 1024, mock(DataSource.class), (_, _) -> {
        }, _ -> {
        }, "response size", members.toArray(Verifier[]::new), new BlacklistStore.InMemoryBlacklistStore());
        try {
            var processor = ethereal.processor();
            var both = Gossip.newBuilder().addHaves(have(config, 0)).addHaves(have(config, 1)).build();
            processor.gossip(both);
            processor.updateFrom(carrying(config, 0, List.of(full(1, 0, ByteString.EMPTY))));
            processor.updateFrom(carrying(config, 1, List.of(full(1, 1, proofOfEndOf(0)), full(2, 1, proofOfEndOf(0)))));
            for (int epoch : new int[] { 0, 1 }) {
                assertFalse(TestMembers.adder(ethereal, epoch).getWaiting().isEmpty(), "setup, epoch: " + epoch);
            }

            var bare = Update.newBuilder();
            both.getHavesList().forEach(h -> bare.addMissings(Missing.newBuilder().setEpoch(h.getEpoch()).setHaves(h)));
            for (var response : List.of(processor.gossip(both), processor.update(bare.build()))) {
                assertEquals(2, response.getMissingsList().stream().filter(m -> m.getEpoch() < 2).count());
                assertEquals(1, response.getMissingsList().stream().mapToInt(Missing::getUnitsCount).sum());
                assertTrue(response.getSerializedSize() < GRPC_LIMIT, "too large: " + response.getSerializedSize());
            }
            var twice = Gossip.newBuilder().addHaves(have(config, 0)).addHaves(have(config, 0)).build();
            assertEquals(1, processor.gossip(twice).getMissingsList().stream().filter(m -> m.getEpoch() == 0).count());
        } finally {
            ethereal.stop();
        }
    }

    @Test
    public void aUnitTooLargeForAnyResponseIsStillSentAndNothingWithIt() {
        var room = new Room();
        var large = SignedCommit.newBuilder().setUnknownFields(padding(Room.RESPONSE)).build();
        var vote = SignedCommit.newBuilder().setUnknownFields(padding(100)).build();

        assertTrue(room.forUnit(large));
        assertFalse(room.forUnit(large));
        assertFalse(room.forVote(vote));
    }

    /** Whatever the replayCacheSize, votes and a full unit fit beside the filters of two epochs */
    @Test
    public void theFiltersNamingVotesAreBounded() {
        for (int votes : new int[] { 1, 10_000, 80_000, 250_000, 1_000_000 }) {
            var fpr = Adder.voteFpr(votes);
            var filter = new BloomFilter.DigestBloomFilter(6, votes, fpr);
            assertTrue(fpr < 2.0 / 3, "the filter hides too many votes: " + fpr);
            for (int i = 0; i < votes; i++) {
                filter.add(DigestAlgorithm.DEFAULT.digest("vote " + i));
            }
            assertTrue(filter.toBff().getSerializedSize() <= Adder.VOTE_FILTER_BYTES + 64,
                       votes + " votes: " + filter.toBff().getSerializedSize());
        }
        assertTrue(4 * (Adder.VOTE_FILTER_BYTES + 64) + Room.VOTES + BATCH < GRPC_LIMIT);
        assertEquals(1.0 / 20_000, Adder.voteFpr(10_000));
    }

    /** A member that is behind names other epochs than its partner, so a response can have the filters of more than two */
    @Test
    public void votesAndAFullUnitFitBesideTheFiltersOfAllTheEpochsOfAResponse() {
        var room = new Room();
        var have = SignedCommit.newBuilder().setUnknownFields(padding(3 * (Adder.VOTE_FILTER_BYTES + 64))).build();
        var epochs = 0;
        while (room.forHave(have)) {
            epochs++;
        }
        assertEquals(3, epochs);
        var filters = epochs * have.getSerializedSize();
        var vote = SignedCommit.newBuilder().setUnknownFields(padding(1000)).build();
        var votes = 0;
        while (room.forVote(vote)) {
            votes += vote.getSerializedSize();
        }
        assertTrue(votes > 60_000, "room for votes: " + votes);
        assertTrue(room.forUnit(SignedCommit.newBuilder().setUnknownFields(padding(Room.UNIT)).build()));
        assertTrue(filters + votes + Room.UNIT < GRPC_LIMIT, "too large: " + (filters + votes + Room.UNIT));
    }

    /** A word of a filter takes up to 10 bytes once it is full. Here all are empty, so their width is what counts */
    @Test
    public void whatAMemberSaysItHasIsBoundedWhateverTheSizeOfTheCommittee() throws Exception {
        for (short nProc : new short[] { 4, 301, 1000 }) {
            var config = Config.newBuilder().setnProc(nProc).setPid((short) 0).setEpochLength(33)
                               .setSigner(members.get(0)).build();
            var have = TestMembers.have(config, 0);
            for (var filter : List.of(have.getHaveUnits(), have.getHavePreVotes(), have.getHaveCommits())) {
                var size = 10 * (filter.getM() / 64);
                assertTrue(size > 0 && size <= Adder.VOTE_FILTER_BYTES + 64, nProc + " members: " + size);
            }
        }
    }

    /** The filters naming the votes a member has can be larger than the votes there would be room for */
    @Test
    public void whatIsAskedOfThePartnerTakesRoomToo() {
        var room = new Room();
        room.reserve(SignedCommit.newBuilder().setUnknownFields(padding(Room.RESPONSE - 1000)).build());
        var small = SignedCommit.newBuilder().setUnknownFields(padding(400)).build();

        assertTrue(room.forVote(small));
        assertTrue(room.forVote(small));
        assertFalse(room.forVote(small));
    }

    private Unit full(int creator, int epoch, ByteString proof) throws Exception {
        var data = EpochProof.parseFrom(proof).toBuilder().setUnknownFields(padding(BATCH)).build().toByteString();
        return TestMembers.dealing(4, creator, epoch, data, members.get(creator));
    }

    private static UnknownFieldSet padding(int size) {
        return UnknownFieldSet.newBuilder()
                              .addField(999, UnknownFieldSet.Field.newBuilder()
                                                                  .addLengthDelimited(ByteString.copyFrom(new byte[size]))
                                                                  .build())
                              .build();
    }

    private Config config(int pid) {
        return Config.newBuilder().setnProc((short) 4).setPid((short) pid).setSigner(members.get(pid)).build();
    }

    private PreUnit dealing(int creator, int size) {
        var data = new byte[size];
        data[0] = (byte) size;
        return PreUnit.newFreeUnit((short) creator, 0, new Unit[4], 0, ByteString.copyFrom(data), ALGO,
                                   members.get(creator));
    }

    private Adder node(int pid) {
        var config = config(pid);
        return new Adder(0, new Dag.DagImpl(config, 0), BATCH + 8 * 1024, config, new HashSet<>(),
                         members.toArray(Verifier[]::new), new BlacklistStore.InMemoryBlacklistStore());
    }

    private SignedCommit signed(Commit commit) {
        var signature = members.get(1).sign(ByteString.copyFromUtf8("ethereal.commit:"), commit.toByteString());
        return SignedCommit.newBuilder().setCommit(commit).setSignature(signature.toSig()).build();
    }

    private SignedPreVote signed(PreVote vote) {
        var signature = members.get(1).sign(ByteString.copyFromUtf8("ethereal.prevote:"), vote.toByteString());
        return SignedPreVote.newBuilder().setVote(vote).setSignature(signature.toSig()).build();
    }
}
