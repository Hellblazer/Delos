/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.proto.KeyEvent_;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Collections;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * @author hal.hildebrand
 */
public class KerlDhtTest extends AbstractDhtTest {

    @Test
    public void smokin() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(dht -> dht.start(Duration.ofMillis(10)));

        // inception
        var specification = IdentifierSpecification.newBuilder();
        var initialKeyPair = specification.getSignatureAlgorithm().generateKeyPair(entropy);
        var nextKeyPair = specification.getSignatureAlgorithm().generateKeyPair(entropy);
        var inception = inception(specification, initialKeyPair, factory, nextKeyPair);

        var dht = dhts.firstEntry().getValue();

        dht.append(Collections.singletonList(inception.toKeyEvent_()));
        var lookup = dht.getKeyEvent(inception.getCoordinates().toEventCoords());
        assertNotNull(lookup);
        assertEquals(inception.toKeyEvent_(), lookup);
    }

    /** Copies of an event agree whatever is changed outside its signature, but not if the signature is changed */
    @Test
    public void copiesOfAnEventHaveOneName() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 7, 7, 7 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var identifier = new StereotomyImpl(new MemKeyStore(), kerl, entropy).newIdentifier();
        var inception = kerl.getKeyEvent(identifier.getCoordinates()).toKeyEvent_();
        identifier.seal(InteractionSpecification.newBuilder());
        var interaction = kerl.getKeyEvent(identifier.getCoordinates()).toKeyEvent_();

        var name = name(inception);
        assertNotEquals(name, name(interaction));
        assertEquals(name, name(inception(inception, sig -> sig.setSequenceNumber(42))));
        assertNotEquals(name, name(inception(inception, sig -> sig.setSignatures(0, forged()))));
        assertNotEquals(name, name(inception(inception, sig -> sig.addSignatures(forged()))));

        name = name(interaction);
        assertEquals(name, name(interaction(interaction, sig -> sig.setSequenceNumber(42))));
        assertNotEquals(name, name(interaction(interaction, sig -> sig.setSignatures(0, forged()))));
        assertNotEquals(name, name(interaction(interaction, sig -> sig.setCode(
        SignatureAlgorithm.ED_448.signatureCode()))));
    }

    private static Object name(KeyEvent_ event) {
        return KerlDHT.nameOf(event, DigestAlgorithm.DEFAULT);
    }

    private static ByteString forged() {
        return ByteString.copyFrom(new byte[64]);
    }

    private static KeyEvent_ inception(KeyEvent_ event, Consumer<Sig.Builder> change) {
        var changed = event.toBuilder();
        change.accept(changed.getInceptionBuilder().getCommonBuilder().getAuthenticationBuilder());
        return changed.build();
    }

    private static KeyEvent_ interaction(KeyEvent_ event, Consumer<Sig.Builder> change) {
        var changed = event.toBuilder();
        change.accept(changed.getInteractionBuilder().getCommonBuilder().getAuthenticationBuilder());
        return changed.build();
    }
}
