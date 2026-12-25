/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.HashMap;

import static com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory.digestOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * @author hal.hildebrand
 */
public class MaatTest {

    @Test
    public void smokin() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        final var kerl_ = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl_, entropy);
        var b = DynamicContext.newBuilder();
        b.setCardinality(4);
        var context = b.build();
        for (int i = 0; i < 4; i++) {
            context.activate(new ControlledIdentifierMember(stereotomy.newIdentifier()));
        }
        var maat = new Maat(context, kerl_, kerl_);

        var specification = IdentifierSpecification.newBuilder();
        var initialKeyPair = specification.getSignatureAlgorithm().generateKeyPair(entropy);
        var nextKeyPair = specification.getSignatureAlgorithm().generateKeyPair(entropy);
        var inception = AbstractDhtTest.inception(specification, initialKeyPair, ProtobufEventFactory.INSTANCE,
                                                  nextKeyPair);
        var digest = ((SelfAddressingIdentifier) inception.getIdentifier()).getDigest();

        var serialized = inception.toKeyEvent_().toByteString();
        var validations = new HashMap<EventCoordinates, JohnHancock>();

        // the members that Maat takes validations from
        var validators = context.bftSubset(digestOf(inception.getIdentifier().toIdent(), digest.getAlgorithm()));
        validators.stream().map(m -> (ControlledIdentifierMember) m).forEach(m -> {
            validations.put(m.getEvent().getCoordinates(), m.sign(serialized));
        });

        var inceptionState = maat.append(inception);
        assertNull(inceptionState, "Should not have succeeded appending of test event (validation failed, Byzantine signal recorded)");

        kerl_.appendValidations(inception.getCoordinates(), validations);

        inceptionState = maat.append(inception);
        assertNotNull(inceptionState, "Should have succeeded appending of test event (validation passed)");
    }
}
