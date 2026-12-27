/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy.db;

import org.h2.mvstore.DataUtils;
import org.h2.mvstore.MVStoreException;
import org.h2.store.fs.FileBaseDefault;
import org.h2.store.fs.FilePath;
import org.h2.store.fs.FilePathWrapper;
import org.h2.store.fs.async.FilePathAsync;
import org.h2.store.fs.disk.FilePathDisk;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

/**
 * The file of an MVStore, or of an H2 database, that opens with whole chunks when the power has failed.
 * <p>
 * A disk may keep what was written last and not what was written before it, unless the file was synced in between. H2
 * does not sync a database while it is open, nor a store, and goes by the order of its writes: a chunk that has its
 * header and its footer is taken as good, the header of the store names a chunk that is there, and the space of a chunk
 * is only used again once others have replaced it. So each write here starts once the one before it is on the disk, and
 * the last block of a chunk, which has the footer, is written once the rest of the chunk is on the disk. What was
 * written last is only sure to last after a sync, or once something else has been written.
 * <p>
 * H2 finds the newest chunk from the one that the header names, as each names the place of the next, or takes the one at
 * the end of the file. It changes the header after it has written a chunk, also when the chunk goes over one of those on
 * the way, and may then start from an old one. It may also do so when the header still says that the store was closed. So
 * the header is made to name the newest chunk, and to say that the store is open, before that is written.
 *
 * @author hal.hildebrand
 */
public class WholeChunks extends FilePathWrapper {
    private static final int    BLOCK  = 4096; // of an MVStore. A disk writes it as a whole
    private static final String FILE   = "file:";
    private static final int    FOOTER = 128; // the end of a chunk
    private static final String H2     = "jdbc:h2:";
    private static final int    HEADER = 2 * BLOCK; // two copies of the header of the store
    private static final String SCHEME = "chunks";

    private static final Pattern WRITE_DELAY = Pattern.compile("(?i);write_delay=[^;]*");

    /** The name to open the file with */
    public static String name(File file) {
        FilePath.register(new WholeChunks());
        return SCHEME + ":" + file.getAbsolutePath();
    }

    /**
     * The URL to open an H2 database with that is whole after the power has failed. What was committed last may be
     * lost, until something is written after it, and also after a CHECKPOINT SYNC, as H2 may not wait for what it still
     * has to write. The URL of a database which has no file of its own here is returned as it is.
     */
    public static String url(String url) {
        return url(url, SCHEME, "");
    }

    /** As {@link #url}, but nothing is lost once its commit has returned. That takes two syncs for each */
    public static String syncedUrl(String url) {
        return url(url, Synced.SCHEME, ";WRITE_DELAY=0");
    }

    private static String url(String url, String scheme, String settings) {
        if (!url.startsWith(H2)) {
            return url;
        }
        var name = url.substring(H2.length());
        if (name.startsWith(FILE)) {
            name = name.substring(FILE.length());
        } else if (name.split(";", 2)[0].indexOf(':') > 1) { // in memory, at a server, or of another file system. One
            return url;                                      // letter is a drive
        }
        FilePath.register(new WholeChunks());
        FilePath.register(new Synced());
        return H2 + scheme + ":" + (settings.isEmpty() ? name : WRITE_DELAY.matcher(name).replaceAll("")) + settings;
    }

    @Override
    public String getScheme() {
        return SCHEME;
    }

    @Override
    public FileChannel open(String mode) throws IOException {
        return new Channel(uninterrupted(unwrap()).open(mode), false);
    }

    /** A thread that is interrupted while it reads or writes closes a file of the disk, and H2 then closes the store */
    private static FilePath uninterrupted(FilePath file) {
        return file instanceof FilePathDisk ? new FilePathAsync().getPath("async:" + file) : file;
    }

    /** What was written is on the disk when the write returns */
    public static class Synced extends FilePathWrapper {
        private static final String SCHEME = "synced";

        @Override
        public String getScheme() {
            return SCHEME;
        }

        @Override
        public FileChannel open(String mode) throws IOException {
            return new Channel(uninterrupted(unwrap()).open(mode), true);
        }
    }

    /** The fields of a header or footer whose checksum is right, or null */
    private static Map<String, String> checked(byte[] bytes) {
        var text = new String(bytes, ISO_8859_1).trim();
        int end = text.lastIndexOf(",fletcher:");
        if (end < 0) {
            return null;
        }
        try {
            var fields = text.substring(0, end).getBytes(ISO_8859_1);
            int checksum = Integer.parseUnsignedInt(text.substring(end + ",fletcher:".length()), 16);
            return checksum == DataUtils.getFletcher32(fields, 0, fields.length) ? DataUtils.parseMap(
            text.substring(0, end)) : null;
        } catch (MVStoreException | NumberFormatException e) {
            return null;
        }
    }

    private static long number(Map<String, String> fields, String name) {
        return DataUtils.readHexLong(fields, name, 0);
    }

    private record Chunk(String id, long version, long position, long length) {
        private static final byte[] START = "chunk:".getBytes(ISO_8859_1);

        /** The chunk that starts with the bytes, or null if none does */
        private static Chunk of(ByteBuffer bytes, long position) {
            if (bytes.remaining() < START.length || !bytes.slice(bytes.position(), START.length)
                                                          .equals(ByteBuffer.wrap(START))) {
                return null;
            }
            var start = new byte[Math.min(bytes.remaining(), 1024)];
            bytes.get(bytes.position(), start);
            try {
                var fields = DataUtils.parseMap(new String(start, ISO_8859_1).split("\n", 2)[0].trim());
                return new Chunk(fields.get("chunk"), number(fields, "version"), position,
                                 number(fields, "len") * BLOCK);
            } catch (MVStoreException e) {
                return null;
            }
        }

        private long end() {
            return position + length;
        }

        private boolean overlaps(Chunk other) {
            return position < other.end() && other.position < end();
        }
    }

    private static class Channel extends FileBaseDefault {
        private final FileChannel file;
        private final boolean     synced;
        private       Chunk       newest; // guarded by this
        private       List<Chunk> way = new ArrayList<>(); // from what the header names to the newest. Guarded by this
        private       boolean     wrote; // a chunk. Guarded by this
        private       boolean     named; // since H2 wrote the header, which may say closed. Guarded by this
        private       boolean     unsynced = true; // a killed process may have left writes. Guarded by this

        private Channel(FileChannel file, boolean synced) {
            this.file = file;
            this.synced = synced;
        }

        @Override
        public synchronized void force(boolean metaData) throws IOException {
            file.force(metaData);
            unsynced = false;
        }

        @Override
        public int read(ByteBuffer dst, long position) throws IOException {
            int start = dst.position();
            int length = file.read(dst, position);
            if (length > 0 && position >= HEADER && position % BLOCK == 0) {
                opening(dst.slice(start, length), position);
            }
            return length;
        }

        /** A file without room for the headers was being made when the power failed. It is made again */
        @Override
        public long size() throws IOException {
            var size = file.size();
            return size < HEADER ? 0 : size;
        }

        @Override
        public FileLock tryLock(long position, long size, boolean shared) throws IOException {
            return file.tryLock(position, size, shared);
        }

        @Override
        public synchronized int write(ByteBuffer src, long position) throws IOException {
            int length = src.remaining();
            int end = src.limit();
            writing(src, position);
            if (position >= HEADER && length > BLOCK) {
                long last = position + length - BLOCK;
                if (hasFooterOf(src, position)) {
                    writeAll(ByteBuffer.allocate(BLOCK), last);
                }
                writeAll(src.limit(end - BLOCK), position);
                writeAll(src.limit(end), last);
            } else {
                writeAll(src, position);
            }
            if (synced) {
                force(false);
            }
            return length;
        }

        @Override
        protected void implCloseChannel() throws IOException {
            file.close();
        }

        @Override
        protected synchronized void implTruncate(long size) throws IOException {
            if (way.stream().anyMatch(chunk -> chunk.end() > size)) {
                nameNewest();
            }
            sync();
            file.truncate(size);
            unsynced = true;
        }

        /**
         * Whether the footer of the chunk is in its place before it is written. A chunk that was whole, and was given up
         * when the store was opened, leaves the one of a chunk with the same number, and that would do for this one
         */
        private boolean hasFooterOf(ByteBuffer chunk, long position) throws IOException {
            var there = bytes(position + chunk.remaining() - FOOTER, FOOTER);
            return ByteBuffer.wrap(there).equals(chunk.slice(chunk.limit() - FOOTER, FOOTER));
        }

        /** Before its first write H2 reads the chunks to start from */
        private synchronized void opening(ByteBuffer read, long position) throws IOException {
            if (wrote) {
                return;
            }
            var chunk = Chunk.of(read, position);
            if (chunk == null || (newest != null && chunk.version <= newest.version)) {
                return;
            }
            var footer = checked(bytes(chunk.end() - FOOTER, FOOTER));
            if (footer != null && footer.get("chunk").equals(chunk.id) && number(footer, "version") == chunk.version) {
                newest = chunk;
            }
        }

        private void writing(ByteBuffer src, long position) throws IOException {
            if (position < HEADER) {
                var header = checked(page(src));
                if (position == 0 && header != null) { // it knows which one is the newest, also after it moved some
                    long block = number(header, "block") * BLOCK;
                    newest = block < HEADER ? null : Chunk.of(ByteBuffer.wrap(bytes(block, 1024)), block);
                    wayIsNewest();
                    named = false;
                }
                return;
            }
            var chunk = Chunk.of(src, position);
            if (chunk == null) {
                return;
            }
            if (newest != null && (!named || way.size() > 100 || way.stream().anyMatch(chunk::overlaps))) {
                nameNewest();
            }
            named = true;
            if (!wrote || newest == null || chunk.version >= newest.version) { // one that is moved is older
                newest = chunk;
            }
            way.add(chunk);
            wrote = true;
        }

        /** The newer one of the two copies of the header, or null if there is none */
        private Map<String, String> header() throws IOException {
            var first = checked(bytes(0, BLOCK));
            var second = checked(bytes(BLOCK, BLOCK));
            return first == null || (second != null && number(second, "version") > number(first, "version")) ? second
                                                                                                          : first;
        }

        private void nameNewest() throws IOException {
            wayIsNewest();
            var header = header();
            if (header == null || (number(header, "block") * BLOCK == newest.position && !header.containsKey("clean"))) {
                return;
            }
            var named = new HashMap<>(header);
            named.remove("clean");
            named.put("block", Long.toHexString(newest.position / BLOCK));
            named.put("chunk", newest.id);
            named.put("version", Long.toHexString(newest.version));
            var text = DataUtils.appendMap(new StringBuilder(), named);
            var bytes = text.toString().getBytes(ISO_8859_1);
            DataUtils.appendMap(text, "fletcher", DataUtils.getFletcher32(bytes, 0, bytes.length));
            bytes = text.append('\n').toString().getBytes(ISO_8859_1);
            writeAll(ByteBuffer.allocate(HEADER).put(0, bytes).put(BLOCK, bytes), 0);
        }

        private byte[] page(ByteBuffer src) {
            var page = new byte[Math.min(src.remaining(), BLOCK)];
            src.get(src.position(), page);
            return page;
        }

        /** What is there, with zeros after the end of the file */
        private byte[] bytes(long position, int length) throws IOException {
            var bytes = ByteBuffer.allocate(length);
            while (bytes.hasRemaining() && file.read(bytes, position + bytes.position()) > 0) {
            }
            return bytes.array();
        }

        private void wayIsNewest() {
            way.clear();
            if (newest != null) {
                way.add(newest);
            }
        }

        private void sync() throws IOException {
            if (unsynced) {
                force(false);
            }
        }

        private void writeAll(ByteBuffer src, long position) throws IOException {
            sync();
            unsynced = true;
            while (src.hasRemaining()) {
                position += file.write(src, position);
            }
        }
    }
}
