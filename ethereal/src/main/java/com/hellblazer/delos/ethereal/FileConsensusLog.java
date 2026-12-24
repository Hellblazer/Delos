/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.hellblazer.delos.ethereal.proto.LogEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.CRC32C;

/**
 * A {@link ConsensusLog} in a file which only its owner can read. Each entry follows its length and its checksum. The
 * process or the machine can stop in the middle of a write, so the entries end at the first which is not whole, and what
 * follows is cut off. Nobody was told of an entry which was not whole.
 *
 * @author hal.hildebrand
 */
public class FileConsensusLog implements ConsensusLog {
    private static final Logger log       = LoggerFactory.getLogger(FileConsensusLog.class);
    private static final int    HEADER    = 2 * Integer.BYTES;
    private static final int    MAX_ENTRY = 256 * 1024 * 1024;

    private final Path             file;
    // Not a channel: one of those is closed when a thread that uses it is interrupted
    private final FileOutputStream out;
    private final Object           syncing = new Object();
    private       List<LogEntry>   entries; // guarded by this
    private       IOException      failure; // guarded by this
    private       boolean          closed;  // guarded by this
    private       long             written; // guarded by this
    private       long             synced;  // guarded by syncing

    /**
     * Open the log, or create it if there is none
     *
     * @throws UncheckedIOException if the file cannot be read or written
     */
    public FileConsensusLog(Path file) {
        this.file = file;
        try {
            create(file);
            var read = new ArrayList<LogEntry>();
            written = read(file, read);
            entries = Collections.unmodifiableList(read);
            if (Files.size(file) > written) {
                log.warn("Cutting off: {} bytes after the last whole entry of: {}", Files.size(file) - written, file);
                try (var truncated = new RandomAccessFile(file.toFile(), "rw")) {
                    truncated.setLength(written);
                    truncated.getFD().sync();
                }
            }
            synced = 0; // the end of the process before may have come before a sync
            out = new FileOutputStream(file.toFile(), true);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot open the consensus log: " + file, e);
        }
    }

    private static int checksum(byte[] bytes) {
        var checksum = new CRC32C();
        checksum.update(bytes);
        return (int) checksum.getValue();
    }

    private static void create(Path file) throws IOException {
        var posix = file.getFileSystem().supportedFileAttributeViews().contains("posix");
        try {
            Files.createFile(file, posix ? new FileAttribute<?>[] { PosixFilePermissions.asFileAttribute(
            PosixFilePermissions.fromString("rw-------")) } : new FileAttribute<?>[0]);
        } catch (FileAlreadyExistsException e) {
            return;
        }
        if (posix) {
            // the entry of the directory which names the file
            try (var directory = FileChannel.open(file.toAbsolutePath().getParent(), StandardOpenOption.READ)) {
                directory.force(true);
            }
        }
    }

    /** The length of the entries which are whole */
    private static long read(Path file, List<LogEntry> entries) throws IOException {
        long length = 0;
        try (var in = new DataInputStream(new BufferedInputStream(new FileInputStream(file.toFile())))) {
            while (true) {
                var size = in.readInt();
                var checksum = in.readInt();
                if (size <= 0 || size > MAX_ENTRY) {
                    return length;
                }
                var bytes = in.readNBytes(size);
                if (bytes.length < size || checksum(bytes) != checksum) {
                    return length;
                }
                entries.add(LogEntry.parseFrom(bytes));
                length += HEADER + size;
            }
        } catch (EOFException e) {
            return length;
        }
    }

    @Override
    public synchronized void append(LogEntry entry) {
        check();
        var bytes = entry.toByteArray();
        var record = ByteBuffer.allocate(HEADER + bytes.length)
                               .putInt(bytes.length)
                               .putInt(checksum(bytes))
                               .put(bytes)
                               .array();
        try {
            out.write(record);
        } catch (IOException e) {
            // part of it may be there, and nothing after that would be read
            failure = e;
            throw new UncheckedIOException("Cannot write to the consensus log: " + file, e);
        }
        written += record.length;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        entries = List.of();
        try {
            out.close();
        } catch (IOException e) {
            log.warn("Cannot close the consensus log: {}", file, e);
        }
    }

    @Override
    public synchronized List<LogEntry> entries() {
        return entries;
    }

    @Override
    public void sync() {
        // Those which wait here while another syncs find their entries synced with its next
        synchronized (syncing) {
            final long target;
            synchronized (this) {
                target = written;
                if (synced == target) {
                    return;
                }
                check();
            }
            try {
                out.getFD().sync();
            } catch (IOException e) {
                synchronized (this) {
                    if (failure == null) {
                        failure = e; // what a failed sync leaves on the disk is not known
                    }
                }
                throw new UncheckedIOException("Cannot sync the consensus log: " + file, e);
            }
            synced = target;
        }
    }

    private void check() {
        if (failure != null) {
            throw new UncheckedIOException("The consensus log failed before: " + file, failure);
        }
        if (closed) {
            throw new UncheckedIOException(new IOException("The consensus log is closed: " + file));
        }
    }
}
