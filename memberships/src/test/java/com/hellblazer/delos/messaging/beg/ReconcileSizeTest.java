/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.messaging.beg;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.MessageAdapter;
import com.hellblazer.delos.membership.messaging.beg.MessageBuffer;
import com.hellblazer.delos.messaging.proto.AgedMessage;
import com.hellblazer.delos.messaging.proto.AgedMessageOrBuilder;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a member sends another in one gossip message fits into one, however much the other lacks.
 *
 * @author hal.hildebrand
 */
public class ReconcileSizeTest {
    private static final Digest ID         = DigestAlgorithm.DEFAULT.getOrigin();
    private static final int    GRPC_LIMIT = 4 * 1024 * 1024;

    private static MessageBuffer buffer() {
        return buffer(() -> 10);
    }

    private static MessageBuffer buffer(IntSupplier maxAge) {
        return new MessageBuffer(100, 0.0000125, 100, 10 * 1024 * 1024, maxAge,
                                 new MessageAdapter(_ -> true, DigestAlgorithm.DEFAULT::digest, _ -> List.of(),
                                                    (_, any) -> any, AgedMessageOrBuilder::getContent), null, ID, ID,
                                 _ -> {
                                 });
    }

    private static AgedMessage message(int id, int size) {
        var content = new byte[size];
        content[0] = (byte) id;
        return AgedMessage.newBuilder().setContent(ByteString.copyFrom(content)).build();
    }

    private static List<AgedMessage> sent(MessageBuffer from, MessageBuffer to) {
        var sent = new ArrayList<AgedMessage>();
        from.reconcile(to.forReconcilliation(), ID).forEach(sent::add);
        return sent;
    }

    private static long sizeOf(List<AgedMessage> messages) {
        return messages.stream().mapToLong(AgedMessage::getSerializedSize).sum();
    }

    @Test
    public void sendsWhatIsLackingInAsManyRoundsAsItTakes() {
        var from = buffer();
        from.receive(IntStream.range(0, 10).mapToObj(i -> message(i, 1024 * 1024)).toList(), ID);
        var to = buffer();
        for (int left = 10; left > 0; left -= 3) {
            var sent = sent(from, to);
            assertEquals(Math.min(3, left), sent.size(), "left: " + left);
            assertTrue(sizeOf(sent) < GRPC_LIMIT);
            to.receive(sent, ID);
        }
        assertEquals(10, to.size());
        assertTrue(sent(from, to).isEmpty());
    }

    /** The members a message must reach can be many more than there were when the buffer was made */
    @Test
    public void theAgeLimitFollowsTheMembers() {
        var limit = new AtomicInteger(2);
        var from = buffer(limit::get);
        var to = buffer(limit::get);
        limit.set(6);
        from.receive(List.of(message(1, 10)), ID);
        for (int i = 0; i < 4; i++) {
            from.tick();
        }
        var sent = sent(from, to);
        assertEquals(1, sent.size());
        assertEquals(4, sent.getFirst().getAge());
        to.receive(sent, ID);
        assertEquals(1, to.size());

        limit.set(2);
        from.tick();
        assertEquals(0, from.size());
    }

    @Test
    public void sendsAllAtOnceIfItFits() {
        var from = buffer();
        from.receive(IntStream.range(0, 50).mapToObj(i -> message(i, 1024)).toList(), ID);
        assertEquals(50, sent(from, buffer()).size());
    }

    /** The largest block that CHOAM makes of many transactions, with its certifications */
    @Test
    public void aFullBlockLeavesRoomForOthers() {
        var from = buffer();
        from.receive(List.of(message(0, 3 * 1024 * 1024 + 64 * 1024)), ID);
        from.receive(IntStream.range(1, 51).mapToObj(i -> message(i, 1024)).toList(), ID);
        assertEquals(51, sent(from, buffer()).size());
    }

    /** It may get there, over a transport that takes more. Held back, it would never */
    @Test
    public void sendsOneThatIsLargerThanTheLimitAlone() {
        var from = buffer();
        from.receive(List.of(message(0, 5 * 1024 * 1024)), ID);
        assertEquals(1, sent(from, buffer()).size());
    }
}
