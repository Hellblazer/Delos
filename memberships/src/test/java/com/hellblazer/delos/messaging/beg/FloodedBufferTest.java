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
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.Verdict;
import com.hellblazer.delos.membership.messaging.beg.MessageBuffer;
import com.hellblazer.delos.messaging.proto.AgedMessage;
import com.hellblazer.delos.messaging.proto.AgedMessageOrBuilder;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a member that sends more than its share, or what is not genuine, can do to the messages of the others
 *
 * @author hal.hildebrand
 */
public class FloodedBufferTest {
    private static final Digest CORRECT  = DigestAlgorithm.DEFAULT.digest("correct");
    private static final Digest FLOODING = DigestAlgorithm.DEFAULT.digest("flooding");
    private static final int    MAX_AGE  = 5;

    private final List<String> delivered = new ArrayList<>();
    private       Verdict      later     = Verdict.UNKNOWN;

    private MessageBuffer buffer(long maxBytes, Function<ByteString, Verdict> verifier) {
        return new MessageBuffer(100, 0.0000125, 100, 4 * 1024 * 1024, maxBytes, () -> MAX_AGE,
                                 new MessageAdapter(verifier, DigestAlgorithm.DEFAULT::digest, _ -> List.of(),
                                                    (_, any) -> any, AgedMessageOrBuilder::getContent, null, null), null,
                                 CORRECT, CORRECT, messages -> messages.forEach(m -> delivered.add(nameOf(m.content()))));
    }

    /** Does not know what to make of a message named later */
    private MessageBuffer judging() {
        return buffer(1024 * 1024, any -> nameOf(any).equals("later") ? later : Verdict.GENUINE);
    }

    private static String nameOf(ByteString content) {
        return content.toStringUtf8().trim();
    }

    private static AgedMessage message(String name, int size) {
        return AgedMessage.newBuilder().setContent(ByteString.copyFromUtf8(name + " ".repeat(size - name.length()))).build();
    }

    private static List<AgedMessage> messages(String name, int count, int size) {
        return IntStream.range(0, count).mapToObj(i -> message(name + i, size)).toList();
    }

    private static List<String> passedOn(MessageBuffer buffer) {
        var nothing = new MessageBuffer(100, 0.0000125, 100, 1024, () -> MAX_AGE,
                                        new MessageAdapter(_ -> true, DigestAlgorithm.DEFAULT::digest, _ -> List.of(),
                                                           (_, any) -> any, AgedMessageOrBuilder::getContent), null,
                                        CORRECT, CORRECT, _ -> {
        });
        var sent = new ArrayList<String>();
        buffer.reconcile(nothing.forReconcilliation(), CORRECT).forEach(m -> sent.add(nameOf(m.getContent())));
        return sent;
    }

    @Test
    public void whatCannotBeJudgedYetIsDeliveredAndNotPassedOn() {
        var buffer = judging();
        buffer.receive(List.of(message("later", 10), message("other", 10)), CORRECT);
        assertEquals(List.of("later", "other"), delivered);
        assertEquals(List.of("other"), passedOn(buffer));
        buffer.recheck();
        assertEquals(List.of("other"), passedOn(buffer));
        assertEquals(2, delivered.size());
    }

    /** The one it was delivered to may not have been able to keep it */
    @Test
    public void whatTurnsOutToBeGenuineIsDeliveredOnceMoreAndPassedOn() {
        var buffer = judging();
        buffer.receive(List.of(message("later", 10)), CORRECT);
        later = Verdict.GENUINE;
        assertEquals(List.of(), passedOn(buffer));
        buffer.recheck();
        buffer.recheck();
        assertEquals(List.of("later", "later"), delivered);
        assertEquals(List.of("later"), passedOn(buffer));
    }

    @Test
    public void whatTurnsOutToBeFalseIsDropped() {
        var buffer = judging();
        buffer.receive(List.of(message("later", 10)), CORRECT);
        later = Verdict.FALSE;
        buffer.recheck();
        assertEquals(0, buffer.size());
        assertEquals(List.of("later"), delivered);
    }

    /** Another exchange can go on while a message is verified */
    @Test
    public void isNotPassedOnWhileItIsVerified() {
        var meanwhile = new ArrayList<String>();
        var own = new MessageBuffer[1];
        own[0] = buffer(1024 * 1024, _ -> {
            meanwhile.addAll(passedOn(own[0]));
            return Verdict.GENUINE;
        });
        own[0].receive(List.of(message("one", 10)), CORRECT);
        assertEquals(List.of(), meanwhile);
        assertEquals(List.of("one"), passedOn(own[0]));
    }

    /** Large messages use up the memory long before there are too many of them */
    @Test
    public void theBytesAreLimitedAndTheOneThatBroughtTheMostGivesWay() {
        var buffer = buffer(1024 * 1024, _ -> Verdict.GENUINE);
        buffer.receive(messages("correct", 10, 1024), CORRECT);
        for (int i = 0; i < 5; i++) {
            buffer.receive(messages("large" + i + "-", 10, 300 * 1024), FLOODING);
            assertTrue(buffer.bytes() <= 1024 * 1024, "bytes: " + buffer.bytes());
        }
        assertEquals(10, passedOn(buffer).stream().filter(name -> name.startsWith("correct")).count());
    }

    /** One gossip message has room for one of the large ones, or for the correct one and some smaller */
    @Test
    public void whatOthersBroughtHasItsTurnBesideAFlood() {
        var buffer = buffer(1024L * 1024 * 1024, _ -> Verdict.GENUINE);
        buffer.receive(List.of(message("correct", 300 * 1024)), CORRECT);
        buffer.receive(messages("large", 60, 3500 * 1024), FLOODING);
        long sent = IntStream.range(0, 100).filter(_ -> passedOn(buffer).contains("correct")).count();
        assertTrue(sent > 20, "sent: " + sent); // the odds against it are more than a billion to one
    }

    /** A message that comes again and says that it is new */
    @Test
    public void cannotBeKeptForEver() {
        var buffer = buffer(1024 * 1024, _ -> Verdict.GENUINE);
        var message = List.of(message("one", 10));
        buffer.receive(message, CORRECT);
        for (int i = 0; i <= MAX_AGE; i++) {
            assertEquals(1, buffer.size(), "round: " + i);
            buffer.receive(message, FLOODING);
            buffer.tick();
        }
        assertEquals(0, buffer.size());
    }

    /** It came by a long way first, and then by a short one */
    @Test
    public void isAsYoungAsTheYoungestCopy() {
        var buffer = buffer(1024 * 1024, _ -> Verdict.GENUINE);
        buffer.receive(List.of(message("one", 10).toBuilder().setAge(MAX_AGE).build()), CORRECT);
        buffer.receive(List.of(message("one", 10)), CORRECT);
        for (int i = 0; i < MAX_AGE; i++) {
            buffer.tick();
        }
        assertEquals(1, buffer.size());
        buffer.tick();
        assertEquals(0, buffer.size());
    }
}
