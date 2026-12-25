/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.ControlledIdentifier;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KeyCoordinates;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.Stereotomy;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class ThothTest {
    private SecureRandom secureRandom;

    @BeforeEach
    public void before() throws Exception {
        secureRandom = SecureRandom.getInstance("SHA1PRNG");
        secureRandom.setSeed(new byte[] { 0 });
    }

    @Test
    public void smokin() throws Exception {
        var ks = new MemKeyStore();
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        Stereotomy stereotomy = new StereotomyImpl(ks, kerl, secureRandom);

        var thoth = new Thoth(stereotomy);

        ControlledIdentifier<SelfAddressingIdentifier> controller = stereotomy.newIdentifier();

        // delegated inception
        var incp = thoth.inception(controller.getIdentifier(),
                                   IdentifierSpecification.<SelfAddressingIdentifier>newBuilder());
        assertNotNull(incp);

        var seal = Seal.EventSeal.construct(incp.getIdentifier(), incp.hash(stereotomy.digestAlgorithm()),
                                            incp.getSequenceNumber().longValue());

        var builder = InteractionSpecification.newBuilder().addAllSeals(Collections.singletonList(seal));

        // Commit
        EventCoordinates coords = controller.seal(builder);
        thoth.commit(coords);
        assertNotNull(thoth.identifier());

        // Delegated rotation
        var rot = thoth.rotate(RotationSpecification.newBuilder());

        assertNotNull(rot);

        seal = Seal.EventSeal.construct(rot.getIdentifier(), rot.hash(stereotomy.digestAlgorithm()),
                                        rot.getSequenceNumber().longValue());

        builder = InteractionSpecification.newBuilder().addAllSeals(Collections.singletonList(seal));

        // Commit
        coords = controller.seal(builder);
        thoth.commit(coords);
    }

    /** The log took the rotation, and whoever committed it was told that it had failed */
    @Test
    public void aRepeatedCommitRetiresTheKeysItReplaces() throws Exception {
        var ks = new MemKeyStore();
        var fail = new AtomicBoolean();
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public List<KeyState> append(List<KeyEvent> events, List<AttachmentEvent> attachments) {
                var result = super.append(events, attachments);
                if (fail.get()) {
                    throw new IllegalStateException("too few replicas");
                }
                return result;
            }
        };
        Stereotomy stereotomy = new StereotomyImpl(ks, kerl, secureRandom);
        var thoth = new Thoth(stereotomy);
        ControlledIdentifier<SelfAddressingIdentifier> controller = stereotomy.newIdentifier();
        var incp = thoth.inception(controller.getIdentifier(),
                                   IdentifierSpecification.<SelfAddressingIdentifier>newBuilder());
        thoth.commit(controller.seal(sealOf(incp)));
        var replaced = KeyCoordinates.of(incp, 0);

        var rot = thoth.rotate(RotationSpecification.newBuilder());
        var coords = controller.seal(sealOf(rot));
        fail.set(true);
        assertThrows(IllegalStateException.class, () -> thoth.commit(coords));
        assertTrue(ks.getKey(replaced).isPresent());
        fail.set(false);
        thoth.commit(coords);

        assertEquals(rot.getCoordinates(), kerl.getKeyState(rot.getIdentifier()).getCoordinates());
        assertTrue(ks.getKey(replaced).isEmpty(), "the replaced key is kept");
        assertTrue(ks.getNextKey(replaced).isEmpty(), "the replaced next key is kept");
        assertTrue(ks.getKey(KeyCoordinates.of(rot, 0)).isPresent());
    }

    private static InteractionSpecification.Builder sealOf(EstablishmentEvent event) {
        return InteractionSpecification.newBuilder()
                                       .addAllSeals(Collections.singletonList(
                                       Seal.EventSeal.construct(event.getIdentifier(),
                                                                event.hash(DigestAlgorithm.DEFAULT),
                                                                event.getSequenceNumber().longValue())));
    }
}
