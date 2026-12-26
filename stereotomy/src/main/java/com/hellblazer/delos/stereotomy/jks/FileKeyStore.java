/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy.jks;

import com.hellblazer.delos.stereotomy.KeyCoordinates;
import com.hellblazer.delos.stereotomy.event.InteractionEvent;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.util.function.Supplier;

/**
 * Each change writes the whole file, so there may be only one of these for a file at a time.
 *
 * @author hal.hildebrand
 */
public class FileKeyStore extends JksKeyStore {
    private static final Logger log = LoggerFactory.getLogger(FileKeyStore.class);

    private final File file;

    /**
     * Provided KeyStore is assumed to be loaded
     */
    public FileKeyStore(KeyStore keyStore, Supplier<char[]> passwordProvider, File file) {
        super(keyStore, passwordProvider);
        this.file = file;
    }

    @Override
    public void removeKey(String alias) {
        super.removeKey(alias);
        save();
    }

    @Override
    public void removeKey(KeyCoordinates keyCoordinates) {
        super.removeKey(keyCoordinates);
        save();
    }

    @Override
    public void removeNextKey(KeyCoordinates keyCoordinates) {
        super.removeNextKey(keyCoordinates);
        save();
    }

    @Override
    public synchronized void removeInteraction(InteractionEvent interaction) {
        super.removeInteraction(interaction);
        save();
    }

    @Override
    public synchronized void removeInteractions(Identifier identifier) {
        super.removeInteractions(identifier);
        save();
    }

    @Override
    public synchronized void storeInteraction(InteractionEvent interaction) {
        super.storeInteraction(interaction);
        save();
    }

    @Override
    public void storeKey(String alias, KeyPair keyPair) {
        super.storeKey(alias, keyPair);
        save();
    }

    @Override
    public void removeUnconfirmed(Identifier identifier) {
        super.removeUnconfirmed(identifier);
        save();
    }

    @Override
    public void storeUnconfirmed(UnconfirmedRotation rotation) {
        super.storeUnconfirmed(rotation);
        save();
    }

    /** One at a time, or the keys of an earlier moment could be put in place last */
    private synchronized void save() {
        // written beside the file and put in its place, so that there is a whole one whenever this stops
        final var target = file.getAbsoluteFile().toPath();
        try {
            // only the owner can read what this makes
            final var written = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".tmp");
            try {
                // a key store can close what it is stored to, which must be on the disk before that
                final var keys = new ByteArrayOutputStream();
                keyStore.store(keys, passwordProvider.get());
                try (var fos = new FileOutputStream(written.toFile())) {
                    keys.writeTo(fos);
                    fos.getFD().sync();
                }
                Files.move(written, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                syncDirectory(target.toAbsolutePath().getParent());
            } finally {
                Files.deleteIfExists(written);
            }
        } catch (IOException | KeyStoreException | NoSuchAlgorithmException | CertificateException e) {
            log.error("Cannot store to: {}", file.getAbsolutePath(), e);
            throw new IllegalStateException(e);
        }
    }

    /** The new name of a file is on the disk once its directory is. Not every file system can open a directory for it */
    private static void syncDirectory(Path directory) {
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            log.debug("Cannot sync the directory: {}", directory, e);
        }
    }

}
