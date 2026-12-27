/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;

/**
 * @author hal.hildebrand
 */
@FunctionalInterface
public interface DataSource {

    ByteString getData();

    /**
     * Whether this member has something to say. While it has, it makes its units as fast as it can, and otherwise it may
     * rest, see {@link Config.Builder#setSlowestPace}. A source that cannot tell always has.
     */
    default boolean hasData() {
        return true;
    }

    /**
     * Give what is to be told each time that {@link #hasData} may have become true, after it has. It returns at once. It
     * is given only if members may rest, and before the start.
     */
    default void whenFilled(Runnable wake) {
    }
}
