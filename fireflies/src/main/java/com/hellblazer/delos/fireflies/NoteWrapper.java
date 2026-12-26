/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.fireflies.proto.Note;
import com.hellblazer.delos.fireflies.proto.Note.Builder;
import com.hellblazer.delos.fireflies.proto.SignedNote;
import com.hellblazer.delos.stereotomy.EstablishmentSeal;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;

import java.util.BitSet;

import static com.hellblazer.delos.cryptography.QualifiedBase64.signature;

/**
 * @author hal.hildebrand
 */
public class NoteWrapper {
    private final Digest     currentView;
    private final Digest     hash;
    private final BitSet     mask;
    private final SignedNote note;

    public NoteWrapper(SignedNote note, DigestAlgorithm algo) {
        assert note != null;
        this.note = note;
        this.hash = algo.digest(note.getNote().toByteString()); // whoever passes it on could change the signature
        this.mask = BitSet.valueOf(note.getNote().getMask().asReadOnlyByteBuffer());
        currentView = Digest.from(note.getNote().getCurrentView());
    }

    public Digest currentView() {
        return currentView;
    }

    public String getEndpoint() {
        return note.getNote().getEndpoint();
    }

    public long getEpoch() {
        return note.getNote().getEpoch();
    }

    public Digest getHash() {
        return hash;
    }

    public Digest getId() {
        return getIdentifier().getDigest();
    }

    public SelfAddressingIdentifier getIdentifier() {
        return (SelfAddressingIdentifier) Identifier.from(note.getNote().getIdentifier());
    }

    /** The event that established the keys which the note is signed with, as the note names it */
    public EstablishmentSeal getEstablishment() {
        var named = note.getNote().getEstablishment();
        return new EstablishmentSeal(named.getSequenceNumber(), Digest.from(named.getDigest()));
    }

    public BitSet getMask() {
        return mask;
    }

    public JohnHancock getSignature() {
        return signature(note.getSignature());
    }

    public SignedNote getWrapped() {
        return note;
    }

    public Builder newBuilder() {
        return Note.newBuilder(note.getNote());
    }

    /**
     * One with later keys comes after all with the keys before, whatever their epochs: whoever has a replaced key can
     * choose the epoch.
     *
     * @return true if this note is later than the other one of the member
     */
    public boolean follows(NoteWrapper other) {
        var keys = Long.compareUnsigned(getEstablishment().sequenceNumber(), other.getEstablishment().sequenceNumber());
        return keys > 0 || keys == 0 && getEpoch() > other.getEpoch();
    }

}
