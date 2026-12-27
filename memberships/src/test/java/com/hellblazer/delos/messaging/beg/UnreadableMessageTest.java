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
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** One message of a batch that cannot be read does not keep back the others, in it or after it */
public class UnreadableMessageTest {
    private static final ByteString UNREADABLE = ByteString.copyFromUtf8("unreadable");

    @Test
    public void whoseSourceIsNotFound() {
        othersAreDelivered(new MessageAdapter(_ -> true, UnreadableMessageTest::hash, any -> {
            read(any);
            return List.of();
        }, (_, any) -> any, AgedMessageOrBuilder::getContent));
    }

    @Test
    public void thatHasNoHash() {
        othersAreDelivered(new MessageAdapter(_ -> true, any -> hash(read(any)), _ -> List.of(), (_, any) -> any,
                                              AgedMessageOrBuilder::getContent));
    }

    @Test
    public void thatCannotBeVerified() {
        othersAreDelivered(new MessageAdapter(any -> read(any) != null, UnreadableMessageTest::hash, _ -> List.of(),
                                              (_, any) -> any, AgedMessageOrBuilder::getContent));
    }

    @Test
    public void whoseContentIsNotFound() {
        othersAreDelivered(new MessageAdapter(_ -> true, UnreadableMessageTest::hash, _ -> List.of(), (_, any) -> any,
                                              message -> read(message.getContent())));
    }

    private static void othersAreDelivered(MessageAdapter adapter) {
        var delivered = new ArrayList<String>();
        var id = hash(ByteString.copyFromUtf8("id"));
        var buffer = new MessageBuffer(100, 0.0000125, 100, 1024, () -> 10, adapter, null, id, id,
                                       ms -> ms.forEach(m -> delivered.add(m.content().toStringUtf8())));

        buffer.receive(batch("unreadable"), id);
        buffer.receive(batch("a", "unreadable", "b"), id);

        assertEquals(List.of("a", "b"), delivered);
        assertEquals(2, buffer.size());
    }

    private static List<AgedMessage> batch(String... contents) {
        return Stream.of(contents)
                     .map(c -> AgedMessage.newBuilder().setContent(ByteString.copyFromUtf8(c)).build())
                     .toList();
    }

    private static Digest hash(ByteString content) {
        return DigestAlgorithm.DEFAULT.digest(content);
    }

    private static ByteString read(ByteString content) {
        if (content.equals(UNREADABLE)) {
            throw new IllegalStateException("Cannot unwrap");
        }
        return content;
    }
}
