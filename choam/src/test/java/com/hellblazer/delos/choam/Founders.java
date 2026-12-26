/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.membership.Member;

/**
 * Picks the founders of a test group, whose members all have the same context from the start
 *
 * @author hal.hildebrand
 */
final class Founders {
    private Founders() {
    }

    /** With as many founders as a committee of the group has */
    @SuppressWarnings("unchecked")
    static Founding among(Context<? extends Member> group, Digest settings, Digest nonce) {
        return Founding.of(((Context<Member>) group).bftSubset(nonce), settings, nonce);
    }
}
