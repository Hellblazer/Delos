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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Members of a build that hashes messages in one way gossip with members of an earlier one that did it in another. A
 * message is its text; the former hash covers only what is before the colon.
 *
 * @author hal.hildebrand
 */
public class FormerHashTest {
    private static final Digest                       ID     = DigestAlgorithm.DEFAULT.getOrigin();
    private static final Function<ByteString, Digest> WHOLE  = DigestAlgorithm.DEFAULT::digest;
    /* what comes before the colon, and the former hash it is to have */
    private static final Map<String, Digest>          CHOSEN = new ConcurrentHashMap<>();
    private static final Function<ByteString, Digest> FORMER = any -> {
        var name = any.toStringUtf8().split(":")[0];
        return CHOSEN.getOrDefault(name, DigestAlgorithm.DEFAULT.digest(name));
    };

    private final MessageBuffer present = buffer(present());
    private final MessageBuffer another = buffer(present());
    private final MessageBuffer earlier = buffer(new MessageAdapter(_ -> true, FORMER, _ -> List.of(), (_, any) -> any,
                                                                    AgedMessageOrBuilder::getContent));

    @BeforeEach
    public void before() {
        CHOSEN.clear();
    }

    @Test
    public void sendsAnEarlierBuildOnlyWhatItLacks() {
        receive(earlier, "a:1");
        receive(present, "a:1", "b:1");
        assertEquals(List.of("b:1"), sent(present, earlier));
    }

    @Test
    public void isSentOnlyWhatItLacksByAnEarlierBuild() {
        receive(earlier, "a:1", "b:1");
        receive(present, "a:1");
        assertEquals(List.of("b:1"), sent(earlier, present));
    }

    /** A forgery that shares the former hash of a message does not stand in for it */
    @Test
    public void sendsItsOwnBuildMessagesThatShareTheFormerHash() {
        receive(present, "a:genuine");
        receive(another, "a:forged");
        assertEquals(List.of("a:genuine"), sent(present, another));
        receive(another, "a:genuine");
        assertEquals(List.of(), sent(present, another));
        assertEquals(List.of("a:forged"), sent(another, present));
    }

    /** Anyone can make a message with the former hash of its choice, and an earlier build passes it on */
    @Test
    public void takesNoEarlierBuildForThePresentOneOnAccountOfAMessage() {
        CHOSEN.put("forged", DigestAlgorithm.DEFAULT.digest("beg: present message hashes"));
        receive(earlier, "a:1", "b:1", "forged:1");
        receive(present, "a:1", "b:1", "c:1");
        assertEquals(List.of("c:1"), sent(present, earlier));
    }

    /** A forgery whose former hash is the present hash of another message does not stand in for that one either */
    @Test
    public void sendsAMessageWhosePresentHashIsTheFormerOneOfAForgery() {
        CHOSEN.put("forged", WHOLE.apply(ByteString.copyFromUtf8("a:genuine")));
        receive(another, "forged:1");
        receive(present, "a:genuine");
        assertEquals(List.of("a:genuine"), sent(present, another));
    }

    /** The filter holds two hashes of every message */
    @Test
    public void filterOfAFullBufferKeepsItsFalsePositiveRate() {
        var full = buffer(present(), 100, 0.01);
        receive(full, IntStream.range(0, 100).mapToObj(i -> i + ":held").toArray(String[]::new));
        assertEquals(100, full.size());
        var filter = full.forReconcilliation();
        var wrong = IntStream.range(0, 10_000)
                             .filter(i -> filter.contains(DigestAlgorithm.DEFAULT.digest("not held " + i)))
                             .count();
        // 100 are expected, with a standard deviation of 10
        assertTrue(wrong < 200, "false positives: " + wrong);
    }

    @Test
    public void computesTheFormerHashOnceAndNotOfDuplicates() {
        var computed = new AtomicInteger();
        var buffer = buffer(new MessageAdapter(_ -> true, WHOLE, _ -> List.of(), (_, any) -> any,
                                               AgedMessageOrBuilder::getContent, any -> {
            computed.incrementAndGet();
            return FORMER.apply(any);
        }));
        for (int i = 0; i < 5; i++) {
            receive(buffer, "a:1");
            sent(present, buffer);
            sent(buffer, earlier);
        }
        assertEquals(1, computed.get());
    }

    private static MessageAdapter present() {
        return new MessageAdapter(_ -> true, WHOLE, _ -> List.of(), (_, any) -> any, AgedMessageOrBuilder::getContent,
                                  FORMER);
    }

    private static MessageBuffer buffer(MessageAdapter adapter, int size, double falsePositiveRate) {
        return new MessageBuffer(size, falsePositiveRate, 100, 1024, () -> 10, adapter, null, ID, ID, _ -> {
        });
    }

    private static MessageBuffer buffer(MessageAdapter adapter) {
        return buffer(adapter, 100, 0.0000125);
    }

    /** One that floods the buffer uses up its own share of it */
    @Test
    public void aFullBufferDropsTheOldestOfTheOneThatBroughtTheMost() {
        var honest = DigestAlgorithm.DEFAULT.digest("honest");
        var flooding = DigestAlgorithm.DEFAULT.digest("flooding");
        var buffer = buffer(present(), 100, 0.0000125);
        receive(buffer, honest, "a:1", "a:2");
        buffer.tick();
        for (int i = 0; i < 5; i++) {
            var round = i;
            receive(buffer, flooding, IntStream.range(0, 90).mapToObj(m -> round + ":" + m).toArray(String[]::new));
            assertTrue(buffer.size() <= 100, "holds " + buffer.size());
            buffer.tick();
        }
        var held = sent(buffer, buffer(present(), 100, 0.0000125));
        assertEquals(100, held.size());
        assertTrue(held.containsAll(List.of("a:1", "a:2")));
        assertEquals(90, held.stream().filter(m -> m.startsWith("4:")).count());
        assertEquals(8, held.stream().filter(m -> m.startsWith("3:")).count());
    }

    /** Others still have what a full buffer dropped, and bring it again */
    @Test
    public void whatAFullBufferDroppedIsNotDeliveredAgain() {
        for (var adapter : List.of(present(), new MessageAdapter(_ -> true, WHOLE,
                                                                 _ -> List.of(ID), (_, any) -> any,
                                                                 AgedMessageOrBuilder::getContent))) {
            var delivered = new ArrayList<String>();
            var buffer = new MessageBuffer(10, 0.0000125, 100, 1024, () -> 3, adapter, null, ID, ID,
                                           messages -> messages.forEach(m -> delivered.add(m.content().toStringUtf8())));
            var other = buffer(adapter, 100, 0.0000125);
            var messages = IntStream.range(0, 15).mapToObj(i -> "m:" + i).toArray(String[]::new);
            receive(buffer, messages);
            receive(other, messages);
            assertEquals(10, buffer.size());

            assertEquals(List.of(), sent(other, buffer), "asks for what it had");
            receive(buffer, messages);
            assertEquals(15, delivered.size());
            assertEquals(10, buffer.size());

            // no longer than any other message
            IntStream.range(0, 4).forEach(_ -> buffer.tick());
            receive(buffer, messages);
            assertEquals(30, delivered.size());
        }
    }

    /** A forgery with the hash of a message can be dropped while it is verified. The message itself is still new */
    @Test
    public void aForgeryThatWasDroppedDoesNotShutOutTheMessage() {
        var delivered = new ArrayList<String>();
        var buffer = new MessageBuffer[1];
        var others = IntStream.range(0, 15)
                              .mapToObj(i -> AgedMessage.newBuilder()
                                                        .setContent(ByteString.copyFromUtf8("m" + i + ":1"))
                                                        .build())
                              .toList();
        var adapter = new MessageAdapter(content -> {
            if (!content.toStringUtf8().equals("a:forged")) {
                return true;
            }
            buffer[0].receive(others, ID);
            return false;
        }, FORMER, _ -> List.of(ID), (_, any) -> any, AgedMessageOrBuilder::getContent);
        buffer[0] = new MessageBuffer(10, 0.0000125, 100, 1024, () -> 5, adapter, null, ID, ID,
                                      messages -> messages.forEach(m -> delivered.add(m.content().toStringUtf8())));

        buffer[0].receive(
        List.of(AgedMessage.newBuilder().setAge(4).setContent(ByteString.copyFromUtf8("a:forged")).build()), ID);
        assertEquals(15, delivered.size());
        receive(buffer[0], "a:genuine");
        assertEquals("a:genuine", delivered.getLast());
    }

    private static void receive(MessageBuffer buffer, String... messages) {
        receive(buffer, ID, messages);
    }

    private static void receive(MessageBuffer buffer, Digest from, String... messages) {
        buffer.receive(List.of(messages)
                           .stream()
                           .map(m -> AgedMessage.newBuilder().setContent(ByteString.copyFromUtf8(m)).build())
                           .toList(), from);
    }

    private static List<String> sent(MessageBuffer from, MessageBuffer to) {
        var sent = new ArrayList<String>();
        from.reconcile(to.forReconcilliation(), ID).forEach(m -> sent.add(m.getContent().toStringUtf8()));
        return sent;
    }
}
