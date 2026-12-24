/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.MessageLite;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

/**
 * The room in one gossip response, for all the epochs it answers. gRPC refuses a message over 4 MiB unless told
 * otherwise, and a response which is refused is as large the next time, so what does not fit waits for a later exchange. What a member asks for grows with
 * the votes it keeps, and takes room from the rest. This is sized for the default replayCacheSize: with one several times
 * that, a full unit can still take a response over 4 MiB, or no room be left for votes.
 */
final class Room {
    static final int RESPONSE = 7 * 512 * 1024;
    static final int VOTES    = 1024 * 1024;
    /** The most a field's tag and length add to what is in it */
    private static final int FRAMING = 8;

    private int     left  = RESPONSE;
    private int     votes = VOTES;
    private boolean hasUnit;

    /**
     * Offer all of these if they fit, else those which do, drawn at random. A partner may refuse some of them each time
     * they are offered, so in any fixed order those could keep out the rest for good.
     */
    static <T> void offer(Collection<T> offered, Consumer<T> taker) {
        var drawn = new ArrayList<>(offered);
        Collections.shuffle(drawn, ThreadLocalRandom.current());
        drawn.forEach(taker);
    }

    /** Take room for what the response has in any case, before any vote or unit is offered */
    void reserve(MessageLite part) {
        left -= part.getSerializedSize() + FRAMING;
    }

    boolean forVote(MessageLite vote) {
        var size = vote.getSerializedSize() + FRAMING;
        if (size > votes || size > left) {
            return false;
        }
        votes -= size;
        left -= size;
        return true;
    }

    /** The first unit is always taken, as a unit too large for any response would otherwise never be sent */
    boolean forUnit(MessageLite unit) {
        var size = unit.getSerializedSize() + FRAMING;
        if (hasUnit && size > left) {
            return false;
        }
        hasUnit = true;
        left -= size;
        return true;
    }
}
