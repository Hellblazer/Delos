/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import java.nio.file.Path;

/**
 * An entry of a consensus log which had been synced is not whole any more. The member may have told others what it
 * records, so it no longer knows all that it has signed.
 *
 * @author hal.hildebrand
 */
public class DamagedLogException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public DamagedLogException(Path file, long damaged, long synced) {
        super("The consensus log: %s is damaged at: %s, though it had been synced up to: %s".formatted(file, damaged,
                                                                                                      synced));
    }
}
