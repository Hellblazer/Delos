/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import org.h2.store.fs.FileBaseDefault;
import org.h2.store.fs.FilePath;
import org.h2.store.fs.FilePathWrapper;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;

/**
 * The file of an MVStore that holds a chunk as a whole or not at all when the power fails.
 * <p>
 * A commit of the store is one write of a chunk, with a header at its start and a footer at its end. When the store is
 * opened, a chunk that has both is taken as good. But a disk may keep the ends of what was written last and not the
 * middle. So the last block of a chunk, with the footer, is written once all before it is on the disk. The chunk itself
 * is only sure to last after a sync, or once the next chunk is there.
 *
 * @author hal.hildebrand
 */
public class WholeChunks extends FilePathWrapper {
    private static final int    BLOCK  = 4096; // of an MVStore. A disk writes it as a whole
    private static final int    HEADER = 2 * BLOCK; // two copies of the header of the store
    private static final String SCHEME = "chunks";

    /** The name to open the file with */
    public static String name(File file) {
        FilePath.register(new WholeChunks());
        return SCHEME + ":" + file.getAbsolutePath();
    }

    @Override
    public String getScheme() {
        return SCHEME;
    }

    @Override
    public FileChannel open(String mode) throws IOException {
        return new Channel(super.open(mode));
    }

    private static class Channel extends FileBaseDefault {
        private final FileChannel file;

        private Channel(FileChannel file) {
            this.file = file;
        }

        @Override
        public void force(boolean metaData) throws IOException {
            file.force(metaData);
        }

        @Override
        public int read(ByteBuffer dst, long position) throws IOException {
            return file.read(dst, position);
        }

        @Override
        public long size() throws IOException {
            return file.size();
        }

        @Override
        public FileLock tryLock(long position, long size, boolean shared) throws IOException {
            return file.tryLock(position, size, shared);
        }

        @Override
        public int write(ByteBuffer src, long position) throws IOException {
            int length = src.remaining();
            if (position >= HEADER && length > BLOCK) {
                int end = src.limit();
                src.limit(end - BLOCK);
                try {
                    writeAll(src, position);
                } finally {
                    src.limit(end);
                }
                file.force(false);
                writeAll(src, position + length - BLOCK);
                return length;
            }
            return file.write(src, position);
        }

        @Override
        protected void implCloseChannel() throws IOException {
            file.close();
        }

        @Override
        protected void implTruncate(long size) throws IOException {
            file.truncate(size);
        }

        private void writeAll(ByteBuffer src, long position) throws IOException {
            while (src.hasRemaining()) {
                position += file.write(src, position);
            }
        }
    }
}
