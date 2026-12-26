/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.identifier.Identifier;

/**
 * Compares the log that an identifier presents with what others have of it. Asked once, when a node meets the identifier
 * for the first time. The log is valid in itself, but whoever stole a replaced key can make such a log too.
 *
 * @author hal.hildebrand
 */
@FunctionalInterface
public interface FirstSight {

    /** May ask others, so it is never called with a lock */
    Verdict compare(Identifier identifier, KERL_ log);

    enum Verdict {
        /** Nobody asked has another log */
        TAKE,
        /** Others have a log that conflicts with it */
        REFUSE,
        /** Not enough of the others answered */
        RETRY
    }
}
