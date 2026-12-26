/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.stereotomy.jks.FileKeyStore;

import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.event.InteractionEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import java.security.SecureRandom;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class FileKeyStoreTest extends StereotomyTests {

    @Override
    protected FileKeyStore initializeKeyStore() {
        var file = new File("target/test-keystore.jks ");
        file.delete();
        final Supplier<char[]> passwordProvider = () -> new char[] { 'f', 'o', 'o' };
        try {
            final var ks = KeyStore.getInstance("jceks");
            ks.load(null, passwordProvider.get());
            return new FileKeyStore(ks, passwordProvider, file);
        } catch (KeyStoreException | NoSuchAlgorithmException | CertificateException | IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Whenever writing stops there is a whole key file, and nothing else is left */
    @Test
    public void theFileIsReplacedWhole(@TempDir File directory) throws Exception {
        final Supplier<char[]> password = () -> new char[] { 'f', 'o', 'o' };
        var file = new File(directory, "keys.jks");
        var failing = new AtomicBoolean();
        var keys = KeyStore.getInstance("jceks");
        keys.load(null, password.get());
        var store = new FileKeyStore(keys, () -> {
            if (failing.get()) {
                throw new IllegalStateException("no password");
            }
            return password.get();
        }, file);
        var pair = SignatureAlgorithm.DEFAULT.generateKeyPair();
        store.storeKey("first", pair);
        store.storeKey("second", SignatureAlgorithm.DEFAULT.generateKeyPair());

        failing.set(true);
        assertThrows(IllegalStateException.class, () -> store.removeKey("first"));

        var read = KeyStore.getInstance("jceks");
        try (var in = new FileInputStream(file)) {
            read.load(in, password.get());
        }
        assertEquals(pair.getPublic(),
                     new FileKeyStore(read, password, file).getKey("first").orElseThrow().getPublic());
        assertArrayEquals(new String[] { "keys.jks" }, directory.list());
    }

    @Test
    public void interactionsAreKeptInOrder(@TempDir File directory) throws Exception {
        final Supplier<char[]> password = () -> new char[] { 'f', 'o', 'o' };
        var file = new File(directory, "keys.jks");
        var keys = KeyStore.getInstance("jceks");
        keys.load(null, password.get());
        var store = new FileKeyStore(keys, password, file);
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var owner = new StereotomyImpl(new MemKeyStore(), kerl, new SecureRandom()).newIdentifier();
        for (int i = 0; i < 3; i++) {
            owner.seal(InteractionSpecification.newBuilder());
        }
        var made = kerl.kerl(owner.getIdentifier())
                       .stream()
                       .skip(1)
                       .map(e -> (InteractionEvent) e.event())
                       .toList();
        made.forEach(store::storeInteraction);
        store.removeInteractions(owner.getIdentifier(), List.of(made.get(1)));

        var read = KeyStore.getInstance("jceks");
        try (var in = new FileInputStream(file)) {
            read.load(in, password.get());
        }
        var again = new FileKeyStore(read, password, file);
        assertEquals(List.of(made.get(0).toKeyEvent_(), made.get(2).toKeyEvent_()),
                     again.getInteractions(owner.getIdentifier()).stream().map(KeyEvent::toKeyEvent_).toList());
        again.removeInteractions(owner.getIdentifier(), made);
        assertTrue(again.getInteractions(owner.getIdentifier()).isEmpty());
    }
}
