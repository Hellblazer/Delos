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
 * Keeps what a member has said on the next view while it is stopped, and the id of its run. A member that starts again with
 * these goes on from there. Without them it is another run, and what it says does not count until a view lists that one.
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

    /**
     * @return what was stored last, or empty if nothing was
     * @throws RuntimeException if it cannot be told. The member is silent then
     */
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
