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
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Members of a build that hashes messages in one way gossip with members of an earlier one that did it in another. A
 * message is its text; the former hash covers only what is before the colon.
 *
 * @author hal.hildebrand
 */
public class FormerHashTest {
    private static final Digest                       ID     = DigestAlgorithm.DEFAULT.getOrigin();
    private static final Function<ByteString, Digest> WHOLE  = DigestAlgorithm.DEFAULT::digest;
    private static final Function<ByteString, Digest> FORMER = any -> DigestAlgorithm.DEFAULT.digest(
    any.toStringUtf8().split(":")[0]);

    private final MessageBuffer present = buffer(new MessageAdapter(_ -> true, WHOLE, _ -> List.of(), (_, any) -> any,
                                                                    AgedMessageOrBuilder::getContent, FORMER));
    private final MessageBuffer another = buffer(new MessageAdapter(_ -> true, WHOLE, _ -> List.of(), (_, any) -> any,
                                                                    AgedMessageOrBuilder::getContent, FORMER));
    private final MessageBuffer earlier = buffer(new MessageAdapter(_ -> true, FORMER, _ -> List.of(), (_, any) -> any,
                                                                    AgedMessageOrBuilder::getContent));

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

    private static MessageBuffer buffer(MessageAdapter adapter) {
        return new MessageBuffer(100, 0.0000125, 100, 1024, 10, adapter, null, ID, ID, _ -> {
        });
    }

    private static void receive(MessageBuffer buffer, String... messages) {
        buffer.receive(List.of(messages)
                           .stream()
                           .map(m -> AgedMessage.newBuilder().setContent(ByteString.copyFromUtf8(m)).build())
                           .toList());
    }

    private static List<String> sent(MessageBuffer from, MessageBuffer to) {
        var sent = new ArrayList<String>();
        from.reconcile(to.forReconcilliation(), ID).forEach(m -> sent.add(m.getContent().toStringUtf8()));
        return sent;
    }
}
