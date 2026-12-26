/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.SigningThreshold;
import com.hellblazer.delos.membership.MockMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.thoth.exception.DhtQuorumException;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.List;
import java.util.stream.Stream;

import static com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory.digestOf;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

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

        var serialized = inception.getSignedBytes();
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

    /** Anybody may name a validator, so one whose log does not answer must not hold back an event that others validated */
    @Test
    public void aValidatorThatCannotBeReadDoesNotHoldBackTheOthers() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        var b = DynamicContext.newBuilder();
        b.setCardinality(4);
        var context = b.build();
        for (int i = 0; i < 4; i++) {
            context.activate(new ControlledIdentifierMember(stereotomy.newIdentifier()));
        }
        var specification = IdentifierSpecification.newBuilder();
        var inception = AbstractDhtTest.inception(specification,
                                                  specification.getSignatureAlgorithm().generateKeyPair(entropy),
                                                  ProtobufEventFactory.INSTANCE,
                                                  specification.getSignatureAlgorithm().generateKeyPair(entropy));
        var digest = ((SelfAddressingIdentifier) inception.getIdentifier()).getDigest();
        var validations = new HashMap<EventCoordinates, JohnHancock>();
        context.bftSubset(digestOf(inception.getIdentifier().toIdent(), digest.getAlgorithm()))
               .stream()
               .map(m -> (ControlledIdentifierMember) m)
               .forEach(m -> validations.put(m.getEvent().getCoordinates(), m.sign(inception.getSignedBytes())));
        var silent = stereotomy.newIdentifier();
        validations.put(silent.getCoordinates(), silent.getSigner().sign(inception.getSignedBytes()));
        kerl.appendValidations(inception.getCoordinates(), validations);

        var validators = mock(KERL.class, delegatesTo(kerl));
        doThrow(new DhtQuorumException(3, 1, "getKeyEvent")).when(validators).getKeyEvent(silent.getCoordinates());
        assertNotNull(new Maat(context, kerl, validators).append(inception));
    }

    /**
     * A member that signs with the keys of two of its establishment events is still one validator
     */
    @Test
    public void aMemberCountsOnce() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        var b = DynamicContext.newBuilder();
        b.setCardinality(4);
        var context = b.build();
        for (int i = 0; i < 4; i++) {
            context.activate(new ControlledIdentifierMember(stereotomy.newIdentifier()));
        }
        var maat = new Maat(context, kerl, kerl);
        var specification = IdentifierSpecification.newBuilder();
        var inception = AbstractDhtTest.inception(specification,
                                                  specification.getSignatureAlgorithm().generateKeyPair(entropy),
                                                  ProtobufEventFactory.INSTANCE,
                                                  specification.getSignatureAlgorithm().generateKeyPair(entropy));
        var digest = ((SelfAddressingIdentifier) inception.getIdentifier()).getDigest();
        var members = context.bftSubset(digestOf(inception.getIdentifier().toIdent(), digest.getAlgorithm()))
                             .stream()
                             .distinct()
                             .map(m -> (ControlledIdentifierMember) m)
                             .limit(context.majority() - 1)
                             .toList();
        assertEquals(context.majority() - 1, members.size());

        var validations = new HashMap<EventCoordinates, JohnHancock>();
        for (var member : members) {
            var identifier = member.getIdentifier();
            for (int i = 0; i < 2; i++) {
                validations.put(kerl.getKeyState(identifier.getIdentifier()).getLastEstablishmentEvent(),
                                identifier.getSigner().sign(inception.getSignedBytes()));
                identifier.rotate();
            }
        }
        assertTrue(validations.size() >= context.majority());
        kerl.appendValidations(inception.getCoordinates(), validations);
        assertNull(maat.append(inception), "too few members validated the event");

        var another = context.bftSubset(digestOf(inception.getIdentifier().toIdent(), digest.getAlgorithm()))
                             .stream()
                             .distinct()
                             .map(m -> (ControlledIdentifierMember) m)
                             .filter(m -> !members.contains(m))
                             .findFirst()
                             .orElseThrow()
                             .getIdentifier();
        validations.put(kerl.getKeyState(another.getIdentifier()).getLastEstablishmentEvent(),
                        another.getSigner().sign(inception.getSignedBytes()));
        kerl.appendValidations(inception.getCoordinates(), validations);
        assertNotNull(maat.append(inception), "a majority validated the event");
    }

    /** A validator with several keys signs with all of them, and counts when as many as its threshold says are good */
    @Test
    public void aValidatorCanHaveSeveralKeys() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var signers = new HashMap<Digest, List<KeyPair>>();
        var coordinates = new HashMap<Digest, EventCoordinates>();
        var b = DynamicContext.newBuilder();
        b.setCardinality(4);
        var context = b.build();
        for (int i = 0; i < 4; i++) {
            var keys = Stream.generate(() -> SignatureAlgorithm.DEFAULT.generateKeyPair(entropy)).limit(2).toList();
            var publics = keys.stream().map(KeyPair::getPublic).toList();
            var state = kerl.append(ProtobufEventFactory.INSTANCE.inception(Identifier.NONE,
                                                                            IdentifierSpecification.newBuilder()
                                                                                                   .setKeys(publics)
                                                                                                   .setNextKeys(publics)
                                                                                                   .setSigningThreshold(
                                                                                                   SigningThreshold.unweighted(2))
                                                                                                   .setSigner(
                                                                                                   signer(keys))
                                                                                                   .build()));
            var id = ((SelfAddressingIdentifier) state.getIdentifier()).getDigest();
            signers.put(id, keys);
            coordinates.put(id, state.getCoordinates());
            context.activate(new MockMember(id));
        }
        var maat = new Maat(context, kerl, kerl);
        var specification = IdentifierSpecification.newBuilder();
        var inception = AbstractDhtTest.inception(specification,
                                                  specification.getSignatureAlgorithm().generateKeyPair(entropy),
                                                  ProtobufEventFactory.INSTANCE,
                                                  specification.getSignatureAlgorithm().generateKeyPair(entropy));

        var first = new HashMap<EventCoordinates, JohnHancock>();
        var all = new HashMap<EventCoordinates, JohnHancock>();
        signers.forEach((id, keys) -> {
            first.put(coordinates.get(id), signer(keys.subList(0, 1)).sign(inception.getSignedBytes()));
            all.put(coordinates.get(id), signer(keys).sign(inception.getSignedBytes()));
        });
        kerl.appendValidations(inception.getCoordinates(), first);
        assertNull(maat.append(inception), "one of two keys is enough");
        kerl.appendValidations(inception.getCoordinates(), all);
        assertNotNull(maat.append(inception), "validators with two keys do not count");
    }

    private static Signer signer(List<KeyPair> keys) {
        return new Signer.SignerImpl(keys.stream().map(KeyPair::getPrivate).toList(), ULong.MIN);
    }
}
