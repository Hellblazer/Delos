/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;

/**
 * A consensus log is not written to or synced, as it was closed. Its member has stopped with this consensus. That is no
 * failure of the log, unlike the other exceptions of this kind.
 *
 * @author hal.hildebrand
 */
public class ClosedLogException extends UncheckedIOException {
    private static final long serialVersionUID = 1L;

    public ClosedLogException(Path file) {
        super(new IOException("The consensus log is closed: " + file));
    }
}
