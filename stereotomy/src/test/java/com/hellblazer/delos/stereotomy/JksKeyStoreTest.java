/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.DelegatedRotationEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.stereotomy.jks.JksKeyStore;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * @author hal.hildebrand
 */
public class JksKeyStoreTest extends StereotomyTests {

    @Override
    protected JksKeyStore initializeKeyStore() {
        final Supplier<char[]> passwordProvider = () -> new char[] { 'f', 'o', 'o' };
        try {
            final var ks = KeyStore.getInstance("jceks");
            ks.load(null, passwordProvider.get());
            return new JksKeyStore(ks, passwordProvider);
        } catch (KeyStoreException | NoSuchAlgorithmException | CertificateException | IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A key read before it is replaced must not be answered after */
    @Test
    public void aReplacedKeyIsNotRemembered() {
        var store = initializeKeyStore();
        var first = SignatureAlgorithm.DEFAULT.generateKeyPair();
        var second = SignatureAlgorithm.DEFAULT.generateKeyPair();
        store.storeKey("alias", first);
        assertEquals(first.getPublic(), store.getKey("alias").orElseThrow().getPublic());
        store.storeKey("alias", second);
        assertEquals(second.getPublic(), store.getKey("alias").orElseThrow().getPublic());
    }

    /** With what is appended with it, and whatever the type of the key store */
    @ParameterizedTest
    @ValueSource(strings = { "jks", "jceks", "pkcs12" })
    public void anUnconfirmedRotationIsReadBack(String type) throws Exception {
        var password = "foo-bar".toCharArray();
        var keys = KeyStore.getInstance(type);
        keys.load(null, password);
        var store = new JksKeyStore(keys, () -> password);
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(store, kerl, new SecureRandom());
        var controller = stereotomy.newIdentifier();
        var delegated = controller.newIdentifier(IdentifierSpecification.newBuilder());
        var rotation = delegated.delegateRotate(RotationSpecification.newBuilder());
        var identifier = rotation.getIdentifier();
        assertTrue(store.getUnconfirmed(identifier).isEmpty());
        var seal = Seal.EventSeal.construct(controller.getIdentifier(), controller.getDigest(), 1);
        var attachment = ProtobufEventFactory.INSTANCE.attachment(rotation, new AttachmentImpl(seal));

        store.storeUnconfirmed(new StereotomyKeyStore.UnconfirmedRotation(rotation, List.of(attachment)));

        var file = new ByteArrayOutputStream();
        keys.store(file, password);
        var read = KeyStore.getInstance(type);
        read.load(new ByteArrayInputStream(file.toByteArray()), password);
        var restarted = new JksKeyStore(read, () -> password);
        var kept = restarted.getUnconfirmed(identifier).orElseThrow();
        assertEquals(rotation, kept.rotation());
        assertInstanceOf(DelegatedRotationEvent.class, kept.rotation());
        assertEquals(List.of(attachment.toEvent_()),
                     kept.attachments().stream().map(AttachmentEvent::toEvent_).toList());
        assertTrue(restarted.getUnconfirmed(controller.getIdentifier()).isEmpty());
        restarted.removeUnconfirmed(identifier);
        restarted.removeUnconfirmed(identifier);
        assertTrue(restarted.getUnconfirmed(identifier).isEmpty());
    }
}
