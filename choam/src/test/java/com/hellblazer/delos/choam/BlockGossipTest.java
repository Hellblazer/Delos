/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.StringValue;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Certification;
import com.hellblazer.delos.choam.proto.Checkpoint;
import com.hellblazer.delos.choam.proto.Executions;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.Verdict;
import com.hellblazer.delos.membership.messaging.beg.MessageBuffer;
import com.hellblazer.delos.messaging.proto.AgedMessage;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a node keeps of the blocks it is sent by gossip, and passes on
 *
 * @author hal.hildebrand
 */
public class BlockGossipTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;

    private final List<ByteString> delivered = new ArrayList<>();
    private final MessageBuffer    buffer    = buffer(delivered);

    @Test
    public void keepsAndPassesOnABlock() {
        var block = block("genuine").toByteString();
        receive(block);
        assertEquals(List.of(block), delivered);
        assertEquals(List.of(block), passedOn());
    }

    /** Certifications sign the header, so they are genuine whatever body has been put under it */
    @Test
    public void neitherKeepsNorPassesOnABlockWithAnotherBody() {
        var forged = block("genuine").toBuilder();
        forged.getBlockBuilder().setExecutions(body("forged"));
        receive(forged.build().toByteString());
        assertEquals(List.of(), delivered);
        assertEquals(List.of(), passedOn());
        assertEquals(0, buffer.size());
    }

    @Test
    public void neitherKeepsNorPassesOnWhatIsNoBlock() {
        receive(ByteString.copyFromUtf8("not a block"));
        assertEquals(List.of(), delivered);
        assertEquals(List.of(), passedOn());
        assertEquals(0, buffer.size());
    }

    /** Gossip drops a block that carries the body of another kind, whatever its certifications */
    @Test
    public void dropsABlockOfAnotherKind() {
        var genuine = block("genuine");
        var verifier = CHOAM.gossipAdapter(ALGO, _ -> Verdict.GENUINE).verifier();
        assertEquals(Verdict.GENUINE, verifier.apply(genuine.toByteString()));
        var changed = genuine.toBuilder();
        try {
            changed.getBlockBuilder()
                   .setCheckpoint(Checkpoint.parseFrom(genuine.getBlock().getExecutions().toByteString()));
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException(e);
        }
        assertEquals(Verdict.FALSE, verifier.apply(changed.build().toByteString()));
    }

    /** Members look up blocks by the present hash, and find those they hold */
    @Test
    public void doesNotSendABlockThatTheOtherHolds() {
        var block = block("genuine").toByteString();
        receive(block);
        assertEquals(List.of(block), passedOn());
        assertFalse(buffer.reconcile(buffer.forReconcilliation(), ALGO.getOrigin()).iterator().hasNext());
    }

    /** Members certify the same block differently, and gossip takes each of these for another one */
    @Test
    public void doesNotSendABlockThatTheOtherHasApplied() {
        var block = block("genuine");
        var other = block.toBuilder().addCertifications(certification(1)).build();
        receive(block.toByteString());
        receive(other.toByteString());
        assertEquals(2, passedOn(null).size());
        assertEquals(2, passedOn(0L).size());
        assertEquals(List.of(), passedOn(1L));
        assertEquals(List.of(), passedOn(-1L), "heights are unsigned");
    }

    private static CertifiedBlock block(String txn) {
        var body = body(txn);
        var header = HashedBlock.buildHeader(ALGO, body, ALGO.getOrigin(), ULong.valueOf(1), ULong.MIN,
                                             ALGO.getOrigin(), ULong.MIN, ALGO.getOrigin());
        return CertifiedBlock.newBuilder()
                             .setBlock(Block.newBuilder().setHeader(header).setExecutions(body))
                             .addCertifications(certification(0))
                             .build();
    }

    private static Executions body(String txn) {
        return Executions.newBuilder().addAllExecutions(CHOAM.toGenesisData(List.of(StringValue.of(txn)))).build();
    }

    private static Certification certification(int i) {
        var signature = new byte[64];
        for (int b = 0; b < signature.length; b++) {
            signature[b] = (byte) (31 * i + 7 * b);
        }
        return Certification.newBuilder()
                            .setId(ALGO.digest("witness " + i).toDigeste())
                            .setSignature(Sig.newBuilder()
                                             .setCode(SignatureAlgorithm.ED_25519.signatureCode())
                                             .setSequenceNumber(i)
                                             .addSignatures(ByteString.copyFrom(signature)))
                            .build();
    }

    private void receive(ByteString content) {
        buffer.receive(List.of(AgedMessage.newBuilder().setContent(content).build()), ALGO.getOrigin());
    }

    /** What the node sends to a member that has nothing */
    private List<ByteString> passedOn() {
        return passedOn(null);
    }

    /** What the node sends to a member that has nothing in its buffer, and has applied the blocks up to this height */
    private List<ByteString> passedOn(Long height) {
        var sent = new ArrayList<ByteString>();
        buffer.reconcile(buffer(new ArrayList<>()).forReconcilliation(), ALGO.getOrigin(), height)
              .forEach(m -> sent.add(m.getContent()));
        return sent;
    }

    private static MessageBuffer buffer(List<ByteString> delivered) {
        return new MessageBuffer(100, 0.0000125, 100, 1024 * 1024, () -> 10, CHOAM.gossipAdapter(ALGO, _ -> Verdict.GENUINE), null,
                                 ALGO.getOrigin(), ALGO.getOrigin(),
                                 msgs -> msgs.forEach(m -> delivered.add(m.content())));
    }
}
