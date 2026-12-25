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
 * otherwise, and a response which is refused is as large the next time, so what does not fit waits for a later
 * exchange. What a member asks for takes room from the rest: the three filters naming what it has of an epoch are at most
 * {@link Adder#VOTE_FILTER_BYTES} each. Those of three epochs always fit, and of more while some votes and a full unit
 * fit beside them. The votes get what the unit leaves.
 */
final class Room {
    static final int RESPONSE = 7 * 512 * 1024;
    static final int VOTES    = 1024 * 1024;
    /** The largest unit there is: a full batch, and what goes with it */
    static final int UNIT     = 9 * 256 * 1024;
    /** What gRPC takes, less the framing of all the parts */
    private static final int MESSAGE     = (4 * 1024 - 64) * 1024;
    private static final int LEAST_VOTES = 64 * 1024;
    /** The most a field's tag and length add to what is in it */
    private static final int FRAMING = 8;

    private int     left  = RESPONSE;
    private int     votes = VOTES;
    private int     reserved;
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
        var size = part.getSerializedSize() + FRAMING;
        left -= size;
        reserved += size;
        votes = Math.clamp(MESSAGE - UNIT - reserved, LEAST_VOTES, VOTES);
    }

    /** What this member has of an epoch, which goes with what it asks and with what it answers */
    boolean forHave(MessageLite have) {
        if (reserved + have.getSerializedSize() + FRAMING > MESSAGE - UNIT - LEAST_VOTES) {
            return false;
        }
        reserve(have);
        return true;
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
