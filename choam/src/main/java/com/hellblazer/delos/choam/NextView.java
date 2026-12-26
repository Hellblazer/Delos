/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.ViewMember;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.bls.BLSKeyPair;

import java.security.KeyPair;

/**
 * Represents the next view to be activated, including the view member and consensus key pair.
 *
 * @param member            the view member descriptor
 * @param consensusKeyPair  the key pair for BFT consensus in this view
 * @param valueKeyPair      the key pair of the member's values for the vote on timing units, see {@link ValueKeys}
 * @author hal.hildebrand
 */
public record NextView(ViewMember member, KeyPair consensusKeyPair, BLSKeyPair valueKeyPair) {

    /**
     * The key lasts longer than those that this member signs with, which it can change in between. The others take a
     * signature of the present ones only.
     *
     * @return what the member says of the key, with the signature made now
     */
    ViewMember signedBy(Signer signer) {
        return ViewMember.newBuilder(member)
                         .setSignature(signer.sign(member.getConsensusKey().toByteString()).toSig())
                         .build();
    }
}
