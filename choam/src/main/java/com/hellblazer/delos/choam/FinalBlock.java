/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.ethereal.Ethereal;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Which preblock is the final one of a Producer's consensus. The last epoch is found when it begins, on the queue which
 * processes the preblocks and ahead of those of that epoch, and the consensus only says which preblock ends an epoch.
 * Were the consensus told which epoch is the last instead, it could already have produced the end of it, at a member
 * which lags and holds all of that epoch.
 *
 * @author hal.hildebrand
 */
final class FinalBlock {

    private final AtomicBoolean ending = new AtomicBoolean();
    private final AtomicBoolean passed = new AtomicBoolean();

    private FinalBlock() {
    }

    /** Set before the Ethereal starts: the last preblock of every epoch is marked */
    static FinalBlock of(Ethereal ethereal) {
        ethereal.completeIt(0);
        return new FinalBlock();
    }

    /** The epoch now beginning is the last */
    void lastEpochBegins() {
        ending.set(true);
    }

    boolean isEnding() {
        return ending.get();
    }

    boolean isFinal(boolean endsEpoch) {
        return endsEpoch && ending.get();
    }

    /** The final preblock has been processed */
    void passed() {
        passed.set(true);
    }

    boolean hasPassed() {
        return passed.get();
    }
}
