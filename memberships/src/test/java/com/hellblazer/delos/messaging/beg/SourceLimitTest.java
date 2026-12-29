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
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * How many messages of one source a member takes in a round.
 *
 * @author hal.hildebrand
 */
public class SourceLimitTest {
    private static final Digest CARRIER = DigestAlgorithm.DEFAULT.digest("carrier");
    private static final int    LIMIT   = 100;
    private static final Digest SOURCE  = DigestAlgorithm.DEFAULT.digest("source");

    private final List<String>  delivered = new ArrayList<>();
    private final MessageBuffer buffer    = new MessageBuffer(1000, 0.0000125, 2 * LIMIT, 1024, () -> 10,
                                                              new MessageAdapter(
                                                              any -> any.toStringUtf8().startsWith("genuine"),
                                                              DigestAlgorithm.DEFAULT::digest, _ -> List.of(SOURCE),
                                                              (_, any) -> any, AgedMessageOrBuilder::getContent), null,
                                                              CARRIER, CARRIER, messages -> messages.forEach(
    m -> delivered.add(m.content().toStringUtf8())));

    private static List<AgedMessage> messages(String kind, int count) {
        return IntStream.range(0, count)
                        .mapToObj(i -> AgedMessage.newBuilder()
                                                  .setContent(ByteString.copyFromUtf8(kind + ":" + i))
                                                  .build())
                        .toList();
    }

    /** Anyone can send messages that name another as their source */
    @Test
    public void whatIsNotVerifiedDoesNotCountForItsSource() {
        buffer.receive(messages("forged", LIMIT + 1), CARRIER);
        assertEquals(List.of(), delivered);
        buffer.receive(messages("genuine", LIMIT), CARRIER);
        assertEquals(LIMIT, delivered.size());
    }

    /** Neither when they come together nor one after another, and what was over the limit can come again */
    @Test
    public void aSourceIsLimitedInEachRound() {
        var all = messages("genuine", LIMIT + 20);
        buffer.receive(all, CARRIER);
        assertEquals(LIMIT, delivered.size());
        assertEquals(LIMIT, buffer.size());
        buffer.receive(all, CARRIER);
        assertEquals(LIMIT, delivered.size());
        buffer.tick();
        buffer.receive(all, CARRIER);
        assertEquals(LIMIT + 20, delivered.stream().distinct().count());
        assertEquals(LIMIT + 20, delivered.size());
    }
}
