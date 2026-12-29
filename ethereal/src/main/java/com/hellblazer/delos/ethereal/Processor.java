/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */

package com.hellblazer.delos.ethereal;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.ethereal.proto.EpochAnswer;
import com.hellblazer.delos.ethereal.proto.EpochAsked;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.Update;

import java.util.function.Consumer;

/**
 * @author hal.hildebrand
 */
public interface Processor {

    /**
     * Answer a member which asks for an epoch it has lost
     *
     * @return what this member has of it. It has nothing if it has not ordered all of it itself
     */
    default EpochAnswer ordered(EpochAsked asked) {
        return EpochAnswer.getDefaultInstance();
    }

    /**
     * Take what the partner answered
     *
     * @param partner - who answered, as its certificate says
     * @param asked   - what {@link #asks} gave
     * @param answer  - null if there was none
     */
    default void answered(Digest partner, EpochAsked asked, EpochAnswer answer) {
    }

    /** What the receiver wants to ask the partner of an epoch it has lost, null if nothing */
    default EpochAsked asks(Digest partner) {
        return null;
    }

    /**
     * First phase request. Answer the gossip for the current state of the receiver
     *
     * @param context - the digest id of the context for routing
     * @return the Gossip
     */
    Gossip gossip(Digest context);

    /**
     * First phase reply. Answer the Update from the receiver's state, based on the suppled Have
     *
     * @param gossip - the state contained by the partner
     * @return the Update based on the current state of the receiver and the have state of the partner
     */
    Update gossip(Gossip gossip);

    /**
     * Second phase, update the receiver state from the supplied update. Return an update based on the current state and
     * the haves of the supplied update. It is the last of the exchange, so it does not say what the receiver has, and it is
     * empty if the partner lacks nothing
     *
     * @param update - the Update from the partner
     * @return the Update from the current state of the receiver and the have state of the supplied update. An empty one need
     * not be sent
     */
    Update update(Update update);

    /** As {@link #update(Update)}, over a connection that this member made to the partner */
    default Update update(Update update, Digest partner) {
        return update(update);
    }

    /**
     * Final phase; update the commit, prevote and unit state from the supplied update
     *
     * @param update - the Update from our partner
     */
    void updateFrom(Update update);

    /** As {@link #updateFrom(Update)}, from the partner itself */
    default void updateFrom(Update update, Digest partner) {
        updateFrom(update);
    }

    /** Have what this member has said so far outlast it. Nothing that {@link #whenNews} told may leave before this */
    default void sync() {
    }

    /**
     * Tell the listener of the units and votes this member makes, as it makes them. It is called by the threads of
     * consensus and must not wait for anything. What it does not pass on, gossip does.
     */
    default void whenNews(Consumer<Missing> listener) {
    }

    /**
     * @param update - an answer of a partner, which {@link #update(Update)} has taken already
     * @return whether the partner says it has output so much more that it will not all come with the next exchange
     */
    default boolean isAhead(Update update) {
        return false;
    }

    /** Another number each time this member has output more */
    default long progress() {
        return 0;
    }

    /**
     * Tell the listener when this member lacks something that others have, or may do: gossip has just brought it something,
     * what it holds waits for longer than it should, or it is behind. Gossip then goes faster again. It is called by the
     * threads which bring the messages, often again for the same reason.
     */
    default void whenLacking(Runnable listener) {
    }
}
