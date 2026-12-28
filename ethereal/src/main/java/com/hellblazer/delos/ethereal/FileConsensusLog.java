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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.zip.CRC32C;

/**
 * A {@link ConsensusLog} in a file which only its owner can read, and which one instance has open at a time. A record is
 * the length of an entry, a checksum, the length of the log which was known to be synced when the record was written, and
 * the entry. The checksum also covers where the record is in the file.
 * <p>
 * The process or the machine can stop in the middle of a write, and what had not been synced may then be damaged in any
 * order. Nobody was told of it, so the log ends at the first record which is not whole and what follows is cut off. A
 * whole record further on which states that more than that had been synced shows that something else has happened: then
 * the log does not open, and is left as it is. Damage which no later record covers cannot be told from the former.
 *
 * @author hal.hildebrand
 */
public class FileConsensusLog implements ConsensusLog {
    private static final Logger    log       = LoggerFactory.getLogger(FileConsensusLog.class);
    private static final int       SYNCED    = 2 * Integer.BYTES; // where a record states the synced length
    private static final int       HEADER    = SYNCED + Long.BYTES;
    private static final int       MAX_ENTRY = 256 * 1024 * 1024;
    private static final int       WINDOW    = 64 * 1024;
    // The files open in this process. The lock of a file is the process's, and closing any other descriptor of the file
    // gives it up, so a second open here is refused before the file is opened
    private static final Set<Path> OPEN      = ConcurrentHashMap.newKeySet();

    private final Path                           file;
    private final Path                           real;
    // Its channel is used only for the lock: a channel is closed when a thread which uses it is interrupted
    private final RandomAccessFile               out;
    private final Object                         syncing = new Object();
    // To read entries again, by any thread. As its channel is not used, an interrupt does not close it
    private final RandomAccessFile               in;       // guarded by itself
    private final Map<Integer, Places>           places  = new HashMap<>(); // by epoch; guarded by this
    private       List<LogEntry>                 entries;  // guarded by this
    private       IOException                    failure;  // guarded by this
    private       Consumer<UncheckedIOException> listener; // guarded by this, until it has been told
    private       boolean                        closed;   // guarded by this
    private       boolean                        inClosed; // guarded by in
    private       long                           written;  // guarded by this
    private       long                           synced;   // guarded by this, and changed only under syncing

    /**
     * Open the log, or create it if there is none
     *
     * @throws UncheckedIOException if the file cannot be read or written, or is open already
     * @throws DamagedLogException  if entries which had been synced are not whole
     */
    public FileConsensusLog(Path file) {
        this(file, false);
    }

    private FileConsensusLog(Path file, boolean toRead) {
        this.file = file;
        try {
            if (!toRead) {
                create(file);
            }
            real = file.toRealPath();
            if (!OPEN.add(real)) {
                throw new IOException("The consensus log is open already: " + file);
            }
            var opened = false;
            try {
                out = new RandomAccessFile(real.toFile(), toRead ? "r" : "rw");
                try {
                    if (out.getChannel().tryLock(0, Long.MAX_VALUE, toRead) == null) {
                        throw new IOException("Another process has the consensus log open: " + file);
                    }
                    var read = new ArrayList<LogEntry>();
                    written = read(read);
                    entries = Collections.unmodifiableList(read);
                    if (out.length() > written && !toRead) {
                        log.warn("Cutting off: {} bytes after the last whole entry of: {}", out.length() - written,
                                 file);
                        out.setLength(written);
                        out.getFD().sync();
                    }
                    out.seek(written);
                    in = new RandomAccessFile(real.toFile(), "r");
                    synced = 0; // the end of the process before may have come before a sync
                    opened = true;
                } finally {
                    if (!opened) {
                        out.close();
                    }
                }
            } finally {
                if (!opened) {
                    OPEN.remove(real);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot open the consensus log: " + file, e);
        }
    }

    /**
     * Read the entries of a log that nobody has open, and leave the file as it is
     *
     * @throws UncheckedIOException if there is no such file, or it cannot be read or is open
     * @throws DamagedLogException  if entries which had been synced are not whole
     */
    public static List<LogEntry> read(Path file) {
        var log = new FileConsensusLog(file, true);
        try {
            return log.entries();
        } finally {
            log.close();
        }
    }

    private static int checksum(long position, int size, long synced, byte[] bytes) {
        var checksum = new CRC32C();
        checksum.update(
        ByteBuffer.allocate(2 * Long.BYTES + Integer.BYTES).putLong(position).putInt(size).putLong(synced).flip());
        checksum.update(bytes);
        return (int) checksum.getValue();
    }

    private static void create(Path file) throws IOException {
        var posix = file.getFileSystem().supportedFileAttributeViews().contains("posix");
        var ownerOnly = PosixFilePermissions.fromString("rw-------");
        try {
            Files.createFile(file, posix ? new FileAttribute<?>[] { PosixFilePermissions.asFileAttribute(ownerOnly) }
                                         : new FileAttribute<?>[0]);
        } catch (FileAlreadyExistsException e) {
            if (posix) {
                Files.setPosixFilePermissions(file, ownerOnly);
            }
            return;
        }
        if (posix) {
            // the entry of the directory which names the file
            try (var directory = FileChannel.open(file.toAbsolutePath().getParent(), StandardOpenOption.READ)) {
                directory.force(true);
            }
        }
    }

    @Override
    public void append(LogEntry entry) {
        try {
            write(entry);
        } finally {
            tell();
        }
    }

    @Override
    public void close() {
        // after a sync which is running, which would otherwise fail
        synchronized (syncing) {
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
                entries = List.of();
                try (out) { // which gives up the lock
                    synchronized (in) {
                        inClosed = true;
                        in.close();
                    }
                } catch (IOException e) {
                    log.warn("Cannot close the consensus log: {}", file, e);
                } finally {
                    OPEN.remove(real);
                }
            }
        }
    }

    @Override
    public synchronized List<LogEntry> entries() {
        return entries;
    }

    @Override
    public synchronized long ordered(int epoch) {
        final var of = places.get(epoch);
        return of == null || of.ordered >= synced ? -1 : of.ordered;
    }

    @Override
    public synchronized long[] kept(int epoch) {
        final var of = places.get(epoch);
        return of == null ? new long[0] : of.before(synced);
    }

    @Override
    public void onFailure(Consumer<UncheckedIOException> listener) {
        synchronized (this) {
            this.listener = listener;
        }
        tell();
    }

    @Override
    public LogEntry read(long position) {
        try {
            final byte[] bytes;
            synchronized (in) {
                if (inClosed) {
                    throw new ClosedLogException(file);
                }
                bytes = record(in, position, in.length());
            }
            if (bytes == null) {
                throw new IOException("No whole entry at: " + position);
            }
            return LogEntry.parseFrom(bytes);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the consensus log: " + file, e);
        }
    }

    @Override
    public void sync() {
        try {
            flush();
        } finally {
            tell();
        }
    }

    void force() throws IOException {
        out.getFD().sync();
    }

    void put(byte[] record) throws IOException {
        out.write(record);
    }

    /** Remember where an entry is, if it is one that is read again */
    private void place(LogEntry entry, long position) {
        switch (entry.getEntryCase()) {
        case UNIT, TAKEN -> places.computeIfAbsent(entry.getEpoch(), _ -> new Places()).add(position);
        case ORDERED, GIVEN -> places.computeIfAbsent(entry.getEpoch(), _ -> new Places()).ordered = position;
        default -> {
        }
        }
    }

    private void check() {
        if (failure != null) {
            throw new UncheckedIOException("The consensus log failed before: " + file, failure);
        }
        if (closed) {
            throw new ClosedLogException(file);
        }
    }

    private void flush() {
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
                force();
            } catch (IOException e) {
                synchronized (this) {
                    if (failure == null) {
                        failure = e; // what a failed sync leaves on the disk is not known
                    }
                }
                throw new UncheckedIOException("Cannot sync the consensus log: " + file, e);
            }
            synchronized (this) {
                synced = target;
            }
        }
    }

    /** @return the length of the records which are whole, from the first */
    private long read(List<LogEntry> entries) throws IOException {
        final var end = out.length();
        long length = 0;
        for (var bytes = record(out, length, end); bytes != null; bytes = record(out, length, end)) {
            final var entry = LogEntry.parseFrom(bytes);
            place(entry, length);
            if (entry.getEntryCase() != LogEntry.EntryCase.TAKEN) {
                entries.add(entry);
            }
            length += HEADER + bytes.length;
        }
        if (length < end) {
            requireNeverSynced(length, end);
        }
        return length;
    }

    /** @return the entry of the record at the position, null if there is no whole record there */
    private static byte[] record(RandomAccessFile out, long position, long end) throws IOException {
        if (end - position < HEADER) {
            return null;
        }
        var header = new byte[HEADER];
        out.seek(position);
        out.readFully(header);
        var fields = ByteBuffer.wrap(header);
        var size = fields.getInt();
        var checksum = fields.getInt();
        var synced = fields.getLong();
        if (size <= 0 || size > MAX_ENTRY || size > end - position - HEADER) {
            return null;
        }
        var bytes = new byte[size];
        out.readFully(bytes);
        return checksum(position, size, synced, bytes) == checksum ? bytes : null;
    }

    /**
     * Look for a whole record which states that the log had been synced past the start of the damaged one. The length of
     * that one may be what is damaged, so every place after it is looked at. A record states no more than where it is,
     * so few places in bytes which are no record pass as far as the checksum.
     */
    private void requireNeverSynced(long damaged, long end) throws IOException {
        var window = new byte[WINDOW];
        for (var start = damaged + 1; end - start >= HEADER; ) {
            var length = (int) Math.min(window.length, end - start);
            out.seek(start);
            out.readFully(window, 0, length);
            var bytes = ByteBuffer.wrap(window, 0, length);
            for (int i = 0; i <= length - HEADER; i++) {
                var synced = bytes.getLong(i + SYNCED);
                if (synced > damaged && synced <= start + i && record(out, start + i, end) != null) {
                    throw new DamagedLogException(file, damaged, synced);
                }
            }
            start += length - HEADER + 1;
        }
    }

    /** Tell the listener of a failure, if there is one. Called without the locks of the log */
    private void tell() {
        final Consumer<UncheckedIOException> told;
        final IOException cause;
        synchronized (this) {
            if (failure == null || listener == null) {
                return;
            }
            told = listener;
            cause = failure;
            listener = null;
        }
        try {
            told.accept(new UncheckedIOException("The consensus log failed: " + file, cause));
        } catch (RuntimeException e) {
            log.error("Error telling of the failure of the consensus log: {}", file, e);
        }
    }

    private synchronized void write(LogEntry entry) {
        check();
        var bytes = entry.toByteArray();
        var record = ByteBuffer.allocate(HEADER + bytes.length)
                               .putInt(bytes.length)
                               .putInt(checksum(written, bytes.length, synced, bytes))
                               .putLong(synced)
                               .put(bytes)
                               .array();
        try {
            put(record);
        } catch (IOException e) {
            // part of it may be there, and nothing after that would be read
            failure = e;
            throw new UncheckedIOException("Cannot write to the consensus log: " + file, e);
        }
        place(entry, written);
        written += record.length;
    }

    /** The places of the units of an epoch, from the first, and of the entry which says what was ordered in it */
    private static final class Places {
        private long[] at = new long[16];
        private int    count;
        private long   ordered = -1;

        void add(long position) {
            if (count == at.length) {
                at = Arrays.copyOf(at, 2 * count);
            }
            at[count++] = position;
        }

        long[] before(long end) {
            final var found = Arrays.binarySearch(at, 0, count, end);
            return Arrays.copyOf(at, found < 0 ? -found - 1 : found);
        }
    }
}
