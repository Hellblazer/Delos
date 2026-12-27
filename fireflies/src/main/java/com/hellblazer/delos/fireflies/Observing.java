/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.fireflies.proto.EstablishedBy;
import com.hellblazer.delos.stereotomy.EstablishmentSeal;

import java.util.List;

/**
 * An observer, as the view lists it. All members of a view have the same list, as it is part of what was voted for. So
 * they agree on which of its messages count, whatever each has heard of its keys, and whichever run of it is up.
 *
 * @param seal - of the event with the keys that count for it until the next view. Null if it is not known, or no logs are
 *             kept
 * @param run  - of the member. Another run of it may not know what this one has said, so nothing of that counts
 */
record Observing(Digest id, EstablishmentSeal seal, ByteString run) {
    static List<Observing> of(List<com.hellblazer.delos.fireflies.proto.Observing> listed) {
        return listed.stream().map(Observing::of).toList();
    }

    private static Observing of(com.hellblazer.delos.fireflies.proto.Observing listed) {
        var by = listed.getEstablishment();
        return new Observing(Digest.from(listed.getObserver()), listed.hasEstablishment() ? new EstablishmentSeal(
        by.getSequenceNumber(), Digest.from(by.getDigest())) : null, listed.getRun());
    }

    com.hellblazer.delos.fireflies.proto.Observing toProto() {
        var listed = com.hellblazer.delos.fireflies.proto.Observing.newBuilder()
                                                                   .setObserver(id.toDigeste())
                                                                   .setRun(run);
        if (seal != null) {
            listed.setEstablishment(EstablishedBy.newBuilder()
                                                 .setSequenceNumber(seal.sequenceNumber())
                                                 .setDigest(seal.digest().toDigeste()));
        }
        return listed.build();
    }
}
