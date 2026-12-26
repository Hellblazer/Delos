/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.fireflies.proto.CastVotes;

import java.util.Optional;

/**
 * Keeps what a member has said on the next view while it is stopped. A member that starts again in the same view, and has
 * forgotten that, could say something else and so help to split the view. Without a store it says nothing any more until it
 * has left the group and is admitted again, and is missing until then: it can have been in a later view than the others.
 *
 * @author hal.hildebrand
 */
public interface VoteStore {
    /** Keeps nothing */
    VoteStore NONE = new VoteStore() {
        @Override
        public Optional<CastVotes> load() {
            return Optional.empty();
        }

        @Override
        public void store(CastVotes votes) {
        }
    };

    /** @return what was stored last, or empty if there is nothing, or nothing that can be read */
    Optional<CastVotes> load();

    /**
     * Replace what is stored. It has to be there after a crash once this returns, as the votes are sent then.
     *
     * @throws RuntimeException if it is not stored. The votes are not sent
     */
    void store(CastVotes votes);

    /** The member has stopped. Another one may use what is stored */
    default void close() {
    }
}
