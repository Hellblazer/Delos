/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.fireflies;

import static com.hellblazer.delos.cryptography.QualifiedBase64.signature;

import com.hellblazer.delos.fireflies.proto.SignedAccusation;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.stereotomy.EstablishmentSeal;

/**
 * @author hal.hildebrand
 */
public class AccusationWrapper {

    private final Digest           hash;
    private final SignedAccusation signedAccusation;

    public AccusationWrapper(SignedAccusation signedAccusation, DigestAlgorithm algo) {
        this.signedAccusation = signedAccusation;
        this.hash = algo.digest(signedAccusation.getAccusation().toByteString()); // see NoteWrapper
    }

    public Digest currentView() {
        return new Digest(signedAccusation.getAccusation().getCurrentView());
    }

    public Digest getAccused() {
        return new Digest(signedAccusation.getAccusation().getAccused());
    }

    public Digest getAccuser() {
        return new Digest(signedAccusation.getAccusation().getAccuser());
    }

    public long getEpoch() {
        return signedAccusation.getAccusation().getEpoch();
    }

    /** @return the event that the note names, which this accusation is about */
    public EstablishmentSeal getEstablishment() {
        var named = signedAccusation.getAccusation().getEstablishment();
        return new EstablishmentSeal(named.getSequenceNumber(), Digest.from(named.getDigest()));
    }

    public Digest getHash() {
        return hash;
    }

    public int getRingNumber() {
        return signedAccusation.getAccusation().getRingNumber();
    }

    public JohnHancock getSignature() {
        return signature(signedAccusation.getSignature());
    }

    public SignedAccusation getWrapped() {
        return signedAccusation;
    }
}
