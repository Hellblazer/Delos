/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.*;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.PreUnit_s;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.*;

/** Members agree on the hash of a unit and output its data, so the hash is that of the data, whatever the signature */
public class UnitIdentityTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;
    private static final short           N    = 4;

    private final Signer[]   signers   = new Signer[N];
    private final Verifier[] verifiers = new Verifier[N];

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        for (int i = 0; i < N; i++) {
            var pair = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy);
            signers[i] = new Signer.SignerImpl(pair.getPrivate(), ULong.MIN);
            verifiers[i] = new Verifier.DefaultVerifier(pair.getPublic());
        }
    }

    @Test
    public void aCopyWithAnotherSignatureDoesNotMakeItsCreatorAnEquivocator() {
        var node = new Node(0);
        var unit = dealing(2, "honest").toPreUnit_s();
        node.offer(unit);
        node.offer(withOneMore(unit, ALGO.digest("any")));
        node.offer(unit.toBuilder().setSignature(unit.getSignature().toBuilder().setSequenceNumber(7)).build());
        assertFalse(node.blacklist.isBlacklisted((short) 2));
    }

    /** The copy comes first. It is refused, and is not held against the unit */
    @Test
    public void aCopyDoesNotKeepTheUnitOut() {
        var node = new Node(0);
        var unit = dealing(2, "honest").toPreUnit_s();
        node.offer(withOneMore(unit, ALGO.digest("any")));
        node.offer(unit);
        node.vote(PreUnit.from(unit, ALGO), 1, 2, 3);
        assertTrue(node.dag.contains(PreUnit.from(unit, ALGO).hash()));
        assertFalse(node.blacklist.isBlacklisted((short) 2));
    }

    @Test
    public void twoUnitsHaveTwoHashesWhateverTheirSignatures() {
        var one = dealing(1, "one").toPreUnit_s();
        var two = dealing(1, "two").toPreUnit_s();
        var hash = PreUnit.from(one, ALGO).hash();
        assertNotEquals(hash, PreUnit.from(two.toBuilder().setSignature(one.getSignature()).build(), ALGO).hash());
        assertNotEquals(hash, PreUnit.from(withOneMore(two, JohnHancock.from(one.getSignature()).toDigest(ALGO)),
                                           ALGO).hash());
        assertEquals(hash, PreUnit.from(one.toBuilder().setSignature(two.getSignature()).build(), ALGO).hash());
        assertNotEquals(hash, PreUnit.from(one.toBuilder().setSalt(two.getSalt()).build(), ALGO).hash());
        assertNotEquals(hash, PreUnit.from(one.toBuilder().setId(one.getId() + 1).build(), ALGO).hash());

        // the end of one field is not the beginning of the next
        var data = one.getData();
        var moved = one.toBuilder()
                       .setData(data.concat(ByteString.copyFrom(new byte[] { 1 })))
                       .setSalt(one.getSalt().substring(1))
                       .build();
        assertNotEquals(hash, PreUnit.from(moved, ALGO).hash());

        // the same bytes in all, divided in another way
        var crown = Crown.from(one.getCrown());
        var id = one.getId();
        var end = "salt".getBytes();
        var between = ByteString.EMPTY;
        for (var buffer : PreUnit.forSigning(id, crown, ByteString.EMPTY, new byte[0])) {
            between = between.concat(ByteString.copyFrom(buffer));
        }
        between = between.substring(Long.BYTES);
        var longSalt = PreUnit.hashOf(id, crown, data, between.concat(ByteString.copyFrom(end)).toByteArray(), ALGO);
        var longData = PreUnit.hashOf(id, crown, data.concat(between), end, ALGO);
        assertNotEquals(longSalt, longData);
    }

    /** Who passes a vote on can change its signature, and that is not another vote */
    @Test
    public void aVoteIsKnownByWhatItSays() {
        var unit = PreUnit.from(dealing(1, "one").toPreUnit_s(), ALGO);
        var prevote = Adder.prevote(unit.id(), unit.hash(), (short) 2, signers[2], ALGO);
        var commit = Adder.commit(unit.id(), unit.hash(), (short) 2, signers[2], ALGO);
        assertEquals(prevote.hash(), Adder.prevote(unit.id(), unit.hash(), (short) 2, signers[3], ALGO).hash());
        assertEquals(commit.hash(), Adder.commit(unit.id(), unit.hash(), (short) 2, signers[3], ALGO).hash());
        assertNotEquals(prevote.hash(), Adder.prevote(unit.id(), unit.hash(), (short) 3, signers[3], ALGO).hash());
        assertNotEquals(commit.hash(), Adder.commit(unit.id(), unit.hash(), (short) 3, signers[3], ALGO).hash());
        assertNotEquals(prevote.hash(), commit.hash());
    }

    private Unit dealing(int creator, String data) {
        return PreUnit.newFreeUnit((short) creator, 0, new Unit[N], 0, ByteString.copyFromUtf8(data), ALGO,
                                   signers[creator]);
    }

    /** With one more signature, which made the combination of them all the target */
    private static PreUnit_s withOneMore(PreUnit_s unit, Digest target) {
        var more = new byte[64];
        System.arraycopy(JohnHancock.from(unit.getSignature()).toDigest(ALGO).xor(target).getBytes(), 0, more, 0, 32);
        return unit.toBuilder()
                   .setSignature(unit.getSignature().toBuilder().addSignatures(ByteString.copyFrom(more)))
                   .build();
    }

    private class Node {
        private final Adder          adder;
        private final BlacklistStore blacklist = new BlacklistStore.InMemoryBlacklistStore();
        private final Dag            dag;

        private Node(int pid) {
            var config = Config.newBuilder().setnProc(N).setPid((short) pid).setSigner(signers[pid]).setLabel("n" + pid).build();
            dag = new Dag.DagImpl(config, 0);
            adder = new Adder(0, dag, 1 << 20, config, new HashSet<>(), verifiers, blacklist);
        }

        private void offer(PreUnit_s unit) {
            adder.updateFrom(Missing.newBuilder().setEpoch(0).addUnits(unit).build());
        }

        private void vote(PreUnit unit, int... voters) {
            var votes = Missing.newBuilder().setEpoch(0);
            for (int voter : voters) {
                votes.addPrevotes(Adder.prevote(unit.id(), unit.hash(), (short) voter, signers[voter], ALGO).signed());
                votes.addCommits(Adder.commit(unit.id(), unit.hash(), (short) voter, signers[voter], ALGO).signed());
            }
            adder.updateFrom(votes.build());
        }
    }
}
