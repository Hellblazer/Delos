/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.fireflies.proto.CastVotes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.util.Optional;

/**
 * Keeps the votes of one member in one context in a file. Do not restore an older copy of it: the member could then vote
 * for a second time. Without the file it is another run, and its votes do not count until a view lists that one, which is
 * safe.
 * <p>
 * One process has the file at a time, from when it loads the votes until it closes this or ends. Another one finds nothing
 * and can store nothing, and so it is silent. This holds on one host only.
 *
 * @author hal.hildebrand
 */
public class VoteFile implements VoteStore {
    private static final Logger log = LoggerFactory.getLogger(VoteFile.class);

    private final Path        file;
    /** Open while the file is ours. It is locked, and not the file with the votes, as that is replaced each time */
    private       FileChannel lock;

    public VoteFile(Path file) {
        this.file = file.toAbsolutePath();
    }

    @Override
    public synchronized Optional<CastVotes> load() {
        try {
            if (!lock()) {
                log.error("Another process votes with: {}", file);
                return Optional.empty();
            }
            var votes = CastVotes.parseFrom(Files.readAllBytes(file));
            return votes.getRun().isEmpty() ? Optional.empty() : Optional.of(votes);
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            // Not empty: the member would vote again for what it has voted on
            throw new UncheckedIOException("Cannot read the votes in: " + file, e);
        }
    }

    @Override
    public synchronized void store(CastVotes votes) {
        if (lock == null) {
            throw new IllegalStateException("Not loaded, closed, or in use by another process: " + file);
        }
        try {
            var written = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
            try {
                try (var out = new FileOutputStream(written.toFile())) {
                    votes.writeTo(out);
                    out.getFD().sync();
                }
                Files.move(written, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(written);
            }
            syncDirectory();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot store the votes in: " + file, e);
        }
    }

    @Override
    public synchronized void close() {
        if (lock != null) {
            try {
                lock.close();
            } catch (IOException e) {
                log.debug("Cannot unlock: {}", file, e);
            }
            lock = null;
        }
    }

    private boolean lock() throws IOException {
        if (lock != null) {
            return true;
        }
        Files.createDirectories(file.getParent());
        var channel = FileChannel.open(file.resolveSibling(file.getFileName() + ".lock"), StandardOpenOption.CREATE,
                                       StandardOpenOption.WRITE);
        try {
            if (channel.tryLock() != null) {
                lock = channel;
            }
        } catch (OverlappingFileLockException e) {
            log.debug("In use in this process: {}", file, e);
        } finally {
            if (lock == null) {
                channel.close();
            }
        }
        return lock != null;
    }

    /** The new name of a file is on the disk once its directory is. Not every file system can open a directory for it */
    private void syncDirectory() {
        try (var channel = FileChannel.open(file.getParent(), StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            log.debug("Cannot sync the directory of: {}", file, e);
        }
    }
}
