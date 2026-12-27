/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy.db;

import org.h2.store.fs.FileBaseDefault;
import org.h2.store.fs.FilePath;
import org.h2.store.fs.FilePathWrapper;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.util.regex.Pattern;

/**
 * The file of an MVStore, or of an H2 database, that opens with whole chunks when the power has failed.
 * <p>
 * A disk may keep what was written last and not what was written before it, unless the file was synced in between. H2
 * does not sync a database while it is open, nor a store, and goes by the order of its writes: a chunk that has its
 * header and its footer is taken as good, the header of the store names a chunk that is there, and the space of a chunk
 * is only used again once others have replaced it. So each write here starts once the one before it is on the disk, and
 * the last block of a chunk, which has the footer, is written once the rest of the chunk is on the disk. What was
 * written last is only sure to last after a sync, or once something else has been written.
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
     * lost, until something is written after it. The URL of a database which has no file of its own here is returned as it is.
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
        return new Channel(super.open(mode), false);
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
            return new Channel(super.open(mode), true);
        }
    }

    private static class Channel extends FileBaseDefault {
        private final FileChannel file;
        private final boolean     synced;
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
            return file.read(dst, position);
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
            sync();
            file.truncate(size);
            unsynced = true;
        }

        /**
         * Whether the footer of the chunk is in its place before it is written. A chunk that was whole, and was given up
         * when the store was opened, leaves the one of a chunk with the same number, and that would do for this one
         */
        private boolean hasFooterOf(ByteBuffer chunk, long position) throws IOException {
            var there = ByteBuffer.allocate(FOOTER);
            while (there.hasRemaining()) {
                if (file.read(there, position + chunk.remaining() - there.remaining()) < 0) {
                    return false;
                }
            }
            return there.flip().equals(chunk.slice(chunk.limit() - FOOTER, FOOTER));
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
