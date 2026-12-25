/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.stereotomy.jks.FileKeyStore;

import com.hellblazer.delos.cryptography.SignatureAlgorithm;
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
}
