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

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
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

    /** No more than fit into one call, whether they come one after another or at the same time */
    @Test
    public void whatOneBringsThatIsNotGenuineIsLimitedInEachRound() throws Exception {
        for (var together : List.of(false, true)) {
            delivered.clear();
            var checked = new AtomicInteger();
            var limited = buffer(1000, any -> {
                checked.incrementAndGet();
                LockSupport.parkNanos(1_000_000); // as a signature takes a while
                return any.toStringUtf8().startsWith("genuine");
            });
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 20; i++) {
                    var forged = messages("forged-" + i, LIMIT);
                    var call = executor.submit(() -> limited.receive(forged, FORGER));
                    if (!together) {
                        call.get();
                    }
                }
            }
            assertEquals(2 * LIMIT, checked.get(), "together: " + together);

            limited.receive(messages("genuine", 1), FORGER);
            assertEquals(List.of(), delivered);
            limited.receive(messages("genuine", 1), CARRIER);
            assertEquals(1, delivered.size());

            limited.tick();
            limited.receive(messages("genuine", 2), FORGER);
            assertEquals(2, delivered.size());
        }
    }

    /** What is genuine does not count, so a member can bring any number of it */
    @Test
    public void whatIsGenuineDoesNotCountForWhoBringsIt() {
        var made = new AtomicInteger();
        var unlimited = new MessageBuffer(10 * LIMIT, 0.0000125, LIMIT, 1024, () -> 10,
                                          new MessageAdapter(_ -> true, DigestAlgorithm.DEFAULT::digest,
                                                             _ -> List.of(), (_, any) -> any,
                                                             AgedMessageOrBuilder::getContent), null, CARRIER, CARRIER,
                                          messages -> made.addAndGet(messages.size()));
        for (int i = 0; i < 5; i++) {
            unlimited.receive(messages("genuine-" + i, LIMIT), CARRIER);
        }
        assertEquals(5 * LIMIT, made.get());
    }

    /** A full buffer lists what it can drop, and one of these is refused before it is dropped */
    @Test
    public void whatIsRefusedWhileTheBufferDropsItCanComeAgain() throws Exception {
        var own = new AtomicReference<MessageBuffer>();
        var late = AgedMessage.newBuilder().setContent(ByteString.copyFromUtf8("late")).setAge(5).build();
        var evicting = new CountDownLatch(1);
        var refused = new CountDownLatch(1);
        var first = new AtomicBoolean(true);
        var dropping = new AtomicBoolean(true);
        var other = new AtomicReference<Thread>();
        own.set(new MessageBuffer(LIMIT, 0.0000125, 2 * LIMIT, 1024, () -> 10, new MessageAdapter(any -> {
            if (any.equals(late.getContent()) && first.getAndSet(false)) {
                other.set(Thread.startVirtualThread(() -> own.get().receive(messages("genuine", LIMIT), CARRIER)));
                await(evicting);
            }
            return true;
        }, DigestAlgorithm.DEFAULT::digest, _ -> List.of(SOURCE), (_, any) -> any, AgedMessageOrBuilder::getContent,
                                                                                   any -> {
                                                                                       if (any.equals(late.getContent())
                                                                                       && dropping.getAndSet(false)) {
                                                                                           evicting.countDown();
                                                                                           await(refused);
                                                                                       }
                                                                                       return DigestAlgorithm.DEFAULT.digest(
                                                                                       any);
                                                                                   }), null, CARRIER, CARRIER,
                                  messages -> messages.forEach(m -> delivered.add(m.content().toStringUtf8()))));
        own.get().receive(List.of(late), CARRIER);
        refused.countDown();
        assertTrue(other.get().join(Duration.ofSeconds(10)));
        assertFalse(delivered.contains("late"));

        own.get().tick();
        own.get().receive(List.of(late), CARRIER);
        assertTrue(delivered.contains("late"));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
