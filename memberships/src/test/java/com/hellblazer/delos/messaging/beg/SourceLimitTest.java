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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How many messages of one source a member takes in a round.
 *
 * @author hal.hildebrand
 */
public class SourceLimitTest {
    private static final Digest CARRIER = DigestAlgorithm.DEFAULT.digest("carrier");
    private static final Digest FORGER  = DigestAlgorithm.DEFAULT.digest("forger");
    private static final int    LIMIT   = 100;
    private static final Digest SOURCE  = DigestAlgorithm.DEFAULT.digest("source");

    private final List<String>  delivered = new ArrayList<>();
    private final MessageBuffer buffer    = buffer(1000, any -> any.toStringUtf8().startsWith("genuine"));

    private MessageBuffer buffer(int size, Predicate<ByteString> verifier) {
        return new MessageBuffer(size, 0.0000125, 2 * LIMIT, 1024, () -> 10,
                                 new MessageAdapter(verifier, DigestAlgorithm.DEFAULT::digest, _ -> List.of(SOURCE),
                                                    (_, any) -> any, AgedMessageOrBuilder::getContent), null, CARRIER,
                                 CARRIER,
                                 messages -> messages.forEach(m -> delivered.add(m.content().toStringUtf8())));
    }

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
        buffer.receive(messages("forged", LIMIT + 1), FORGER);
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

    /** Those over the limit cost no verification */
    @Test
    public void whatIsOverTheLimitIsNotVerified() {
        var verified = new AtomicInteger();
        var limited = buffer(1000, _ -> {
            verified.incrementAndGet();
            return true;
        });
        limited.receive(messages("genuine", LIMIT), CARRIER);
        limited.receive(messages("more", 50), CARRIER);
        assertEquals(LIMIT, verified.get());
    }

    /** A full buffer drops a message while it is verified, and only then it turns out to be over the limit */
    @Test
    public void whatWasDroppedBeforeItWasOverTheLimitCanComeAgain() {
        var own = new AtomicReference<MessageBuffer>();
        var late = AgedMessage.newBuilder().setContent(ByteString.copyFromUtf8("late")).setAge(5).build();
        var first = new AtomicBoolean(true);
        own.set(buffer(LIMIT, any -> {
            if (any.equals(late.getContent()) && first.getAndSet(false)) {
                own.get().receive(messages("genuine", LIMIT), CARRIER);
            }
            return true;
        }));
        own.get().receive(List.of(late), CARRIER);
        assertEquals(LIMIT, delivered.size());
        assertFalse(delivered.contains("late"));

        own.get().tick();
        own.get().receive(List.of(late), CARRIER);
        assertTrue(delivered.contains("late"));
    }

    /** One that brings forged messages is not looked at any more in that round, but the others are */
    @Test
    public void whoBringsManyThatAreNotGenuineIsIgnored() {
        var checked = new AtomicInteger();
        var limited = buffer(1000, any -> {
            checked.incrementAndGet();
            return any.toStringUtf8().startsWith("genuine");
        });
        for (int i = 0; i < 20; i++) {
            limited.receive(messages("forged-" + i, LIMIT), CARRIER);
        }
        assertEquals(LIMIT, checked.get());

        limited.receive(messages("genuine", 1), CARRIER);
        assertEquals(List.of(), delivered);
        limited.receive(messages("genuine", 1), SOURCE);
        assertEquals(1, delivered.size());

        limited.tick();
        limited.receive(messages("genuine", 2), CARRIER);
        assertEquals(2, delivered.size());
    }
}
