/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.cryptography.Digest;

import java.util.function.Supplier;

/**
 * The draw of this committee for the next view, and with that when its own view ends. The draw is that of the epoch before
 * the last one, and that epoch has to begin after the keys of the next committee are settled. Its correct
 * members show their values for the epoch only once a quorum has ordered the one before, and there are always some of them
 * in the draw, so no key can have been made for it.
 * <p>
 * Every member has to come to the same, so this is told only what consensus has ordered, in that sequence.
 *
 * @author hal.hildebrand
 */
final class NextDraw {
    /* The last epoch of a view that ends early, at the earliest */
    static final  int     SHORTEST = 3;

    private final int     maxEpoch;
    private       int     epoch = -1;
    private       boolean settled;
    private       boolean early;
    private       Digest  draw;

    /** @param maxEpoch the epoch that is to be the last. It is a later one if the keys are settled too late for that */
    NextDraw(int maxEpoch) {
        this.maxEpoch = maxEpoch;
    }

    /**
     * An epoch begins
     *
     * @param settled whether the keys of the next committee are, by what was ordered before this epoch
     * @param early   whether the view is to end as soon as it can, likewise
     * @return whether it is the last one. The draw is there then
     */
    boolean begins(int epoch, boolean settled, boolean early) {
        this.epoch = epoch;
        this.settled = settled;
        this.early = early;
        return draw != null;
    }

    /** Whether the draw is to be that of the epoch that has begun, so that the next is the last */
    boolean isNow() {
        return settled && draw == null && epoch + 1 >= (early ? Math.min(SHORTEST, maxEpoch) : maxEpoch);
    }

    /**
     * What was drawn in the epoch that has begun
     *
     * @param drawn gives null if there was nothing to draw from. The next epoch is not the last then
     */
    void drawn(Supplier<Digest> drawn) {
        if (isNow()) {
            draw = drawn.get();
        }
    }

    /** @return null until there is one */
    Digest get() {
        return draw;
    }
}
