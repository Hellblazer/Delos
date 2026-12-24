/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

/**
 * A node cannot synchronize from this anchor, and may from another. The anchor is a block from gossip, which anyone can
 * have made up.
 *
 * @author hal.hildebrand
 */
public class UnusableAnchor extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public UnusableAnchor(String message, Throwable cause) {
        super(message, cause);
    }

    public static boolean isCauseOf(Throwable t) {
        for (var cause = t; cause != null; cause = cause.getCause()) {
            if (cause instanceof UnusableAnchor) {
                return true;
            }
        }
        return false;
    }
}
