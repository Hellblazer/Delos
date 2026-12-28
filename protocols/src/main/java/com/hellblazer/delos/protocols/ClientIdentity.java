/*
 * Copyright (c) 2020, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.protocols;

import com.hellblazer.delos.cryptography.Digest;

/**
 * @author hal.hildebrand
 *
 */
public interface ClientIdentity {

    Digest getFrom();

    /**
     * Whether the connection proves who the other is, also to one that makes it: what comes over it from a member was then
     * said by this member, signed or not
     */
    default boolean isProven() {
        return false;
    }

}
