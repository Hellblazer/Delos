/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model.demesnes;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.demesne.proto.ViewChange;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class JniBridgeViewChangeTest {

    @Test
    public void theIsolateIsToldTheViewAndWhoJoinsAndLeaves() throws Exception {
        var view = DigestAlgorithm.DEFAULT.digest("view");
        var joining = new EventCoordinates(new SelfAddressingIdentifier(DigestAlgorithm.DEFAULT.digest("joins")),
                                           ULong.valueOf(3), DigestAlgorithm.DEFAULT.digest("event"), "rot");
        var leaving = DigestAlgorithm.DEFAULT.digest("leaves");

        // As the isolate reads it
        var read = ViewChange.parseFrom(
        JniBridge.viewChangeOf(view, List.of(joining), List.of(leaving)).toByteArray());

        assertEquals(view, Digest.from(read.getView()));
        assertEquals(List.of(joining), read.getJoiningList().stream().map(EventCoordinates::from).toList());
        assertEquals(List.of(leaving), read.getLeavingList().stream().map(Digest::from).toList());
    }
}
