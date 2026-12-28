/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.ethereal.Ethereal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/**
 * Records where a member's Ethereal has halted, see {@link Ethereal#whenHalted}. It only records it: what the record is
 * used for is the owner's affair, and the next view's consensus has a record of its own.
 *
 * @author hal.hildebrand
 */
final class HaltWatch implements IntConsumer {

    private static final Logger        log   = LoggerFactory.getLogger(HaltWatch.class);
    private final        AtomicInteger epoch = new AtomicInteger(-1);
    private final        Ethereal      ethereal;
    private final        String        label;

    private HaltWatch(Ethereal ethereal, String label) {
        this.ethereal = ethereal;
        this.label = label;
    }

    static HaltWatch of(Ethereal ethereal, String label) {
        var watch = new HaltWatch(ethereal, label);
        ethereal.whenHalted(watch);
        return watch;
    }

    @Override
    public void accept(int halted) {
        epoch.set(halted);
        log.error("Consensus halted at epoch: {}, this member gets no further preblock until it has that epoch from the others, on: {}", halted, label);
    }

    /** The epoch this member does not get past, if it has halted. None again when it has got past it */
    OptionalInt halted() {
        var at = epoch.get();
        return at < 0 || !ethereal.isHalted() ? OptionalInt.empty() : OptionalInt.of(at);
    }
}
