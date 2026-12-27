/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy.processing;

import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.identifier.Identifier;

/**
 * The log of the delegator has no seal for a delegated event. That is no refusal: the seal may be on its way, and the
 * event can be appended again.
 */
public class MissingSealException extends KeyEventProcessingException {
    private static final long serialVersionUID = 1L;

    public MissingSealException(KeyEvent event, Identifier delegator) {
        super(event, "No seal of: %s for: %s".formatted(delegator, event.getCoordinates()));
    }
}
