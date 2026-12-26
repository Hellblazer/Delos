/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy;

/**
 * The store of the key event logs failed, so nothing is known about what is in them
 *
 * @author hal.hildebrand
 */
public class LogsUnavailableException extends RuntimeException implements Unanswered {
    private static final long serialVersionUID = 1L;

    public LogsUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
