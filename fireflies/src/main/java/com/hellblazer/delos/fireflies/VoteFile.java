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
import java.nio.file.*;
import java.util.Optional;

/**
 * Keeps the votes of one member in one context in a file. Do not restore an older copy of it: the member could then vote
 * for a second time. Without the file it is silent until it is admitted to the group again, which is safe.
 *
 * @author hal.hildebrand
 */
public class VoteFile implements VoteStore {
    private static final Logger log = LoggerFactory.getLogger(VoteFile.class);

    private final Path file;

    public VoteFile(Path file) {
        this.file = file.toAbsolutePath();
    }

    @Override
    public Optional<CastVotes> load() {
        try {
            var votes = CastVotes.parseFrom(Files.readAllBytes(file));
            return votes.hasLink() ? Optional.of(votes) : Optional.empty();
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            log.error("Cannot read the votes in: {}", file, e);
            return Optional.empty();
        }
    }

    @Override
    public void store(CastVotes votes) {
        try {
            Files.createDirectories(file.getParent());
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

    /** The new name of a file is on the disk once its directory is. Not every file system can open a directory for it */
    private void syncDirectory() {
        try (var channel = FileChannel.open(file.getParent(), StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            log.debug("Cannot sync the directory of: {}", file, e);
        }
    }
}
