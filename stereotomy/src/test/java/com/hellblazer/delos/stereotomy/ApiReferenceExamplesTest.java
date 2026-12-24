/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The Stereotomy example of docs/API_REFERENCE.md. The text between "// example:x" and "// end:x" is the document's block "x";
 * ApiReferenceSyncTest in the model module fails when the two differ
 */
public class ApiReferenceExamplesTest {

    @Test
    public void stereotomy() throws Exception {
        // example:stereotomy
        // In-memory key store and KERL, for tests
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        Stereotomy stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, new SecureRandom());

        // Create a KERI identity and rotate its keys
        ControlledIdentifier<SelfAddressingIdentifier> node1 = stereotomy.newIdentifier();
        node1.rotate();

        // Later: its controller, and its current key state
        var controlled = stereotomy.controlOf(node1.getIdentifier());
        KeyState keyState = kerl.getKeyState(node1.getIdentifier());
        // end:stereotomy

        assertNotNull(controlled);
        assertNotNull(keyState);
    }
}
