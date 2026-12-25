/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy.identifier;

import java.util.Objects;

import com.hellblazer.delos.stereotomy.event.proto.Ident;
import com.hellblazer.delos.cryptography.JohnHancock;

/**
 * @author hal.hildebrand
 */
public class SelfSigningIdentifier implements Identifier {

    private final JohnHancock signature;

    public SelfSigningIdentifier(JohnHancock signature) {
        this.signature = signature;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof SelfSigningIdentifier)) {
            return false;
        }
        SelfSigningIdentifier other = (SelfSigningIdentifier) obj;
        // The sequence number is part of the identifier as it is stored and sent, but signatures are equal without it
        return Objects.equals(signature, other.signature) && Objects.equals(signature.getSequenceNumber(),
                                                                            other.signature.getSequenceNumber());
    }

    public JohnHancock getSignature() {
        return signature;
    }

    @Override
    public int hashCode() {
        return Objects.hash(signature, signature.getSequenceNumber());
    }

    @Override
    public byte identifierCode() {
        return 3;
    }

    @Override
    public boolean isTransferable() {
        return true;
    }

    @Override
    public Ident toIdent() {
        return Ident.newBuilder().setSelfSigning(signature.toSig()).build();
    }

    @Override
    public String toString() {
        return "SS" + signature;
    }

}
