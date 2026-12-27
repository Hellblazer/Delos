/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.cryptography.Digest;

import java.util.Set;

/** Those that vote on the next view of a member */
public class Observers {
    /** @return how many of them have to agree */
    public static int majority(View view) {
        return view.viewMajority();
    }

    /** @return the place of the view that the member is in, which no other group has */
    public static Digest view(View view) {
        return view.currentView();
    }

    public static Set<Digest> of(View view) {
        return view.viewManagement.observers();
    }
}
