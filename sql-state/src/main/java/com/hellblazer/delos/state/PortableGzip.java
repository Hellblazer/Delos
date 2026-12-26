/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.zip.CRC32;

/**
 * Writes the gzip format, with the same bytes for the same content on every platform. The JDK compresses with the zlib it
 * finds, and versions of that differ in what they write. The members of a chain compare the hashes of their checkpoints,
 * and take the parts of one from each other.
 * <p>
 * Each block of the content is compressed for itself, with the fixed codes of RFC 1951. Any gzip reader can read it.
 */
final class PortableGzip {

    private static final int   BLOCK        = 64 * 1024;
    private static final int   MAX_DISTANCE = 32 * 1024;
    private static final int   MIN_MATCH    = 3;
    private static final int   MAX_MATCH    = 258;
    private static final int   HASH_BITS    = 15;
    private static final int[] LENGTHS      = { 3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59,
                                                67, 83, 99, 115, 131, 163, 195, 227, 258 };
    private static final int[] LENGTH_BITS  = { 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4,
                                                5, 5, 5, 5, 0 };
    private static final int[] DISTANCES    = { 1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513,
                                                769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577 };

    private final OutputStream out;
    private       long         bits;
    private       int          count;

    private PortableGzip(OutputStream out) {
        this.out = out;
    }

    static void compress(InputStream in, OutputStream out) throws IOException {
        // no name, no time, an unknown system
        out.write(new byte[] { 0x1f, (byte) 0x8b, 8, 0, 0, 0, 0, 0, 0, (byte) 0xff });
        var gzip = new PortableGzip(out);
        var crc = new CRC32();
        long size = 0;
        var block = new byte[BLOCK];
        for (int n = in.readNBytes(block, 0, BLOCK); n > 0; n = in.readNBytes(block, 0, BLOCK)) {
            crc.update(block, 0, n);
            size += n;
            gzip.write(block, n, false);
        }
        gzip.write(block, 0, true);
        gzip.align();
        gzip.fourBytes(crc.getValue());
        gzip.fourBytes(size);
        out.flush();
    }

    private void write(byte[] block, int size, boolean last) throws IOException {
        put(last ? 1 : 0, 1);
        put(1, 2); // the fixed codes
        var latest = new int[1 << HASH_BITS];
        Arrays.fill(latest, -1);
        int at = 0;
        while (at < size) {
            int length = 0;
            int distance = 0;
            if (at + MIN_MATCH <= size) {
                var hash = hash(block, at);
                var candidate = latest[hash];
                latest[hash] = at;
                if (candidate >= 0 && at - candidate <= MAX_DISTANCE) {
                    distance = at - candidate;
                    var most = Math.min(MAX_MATCH, size - at);
                    while (length < most && block[candidate + length] == block[at + length]) {
                        length++;
                    }
                }
            }
            if (length < MIN_MATCH) {
                symbol(block[at] & 0xff);
                at++;
                continue;
            }
            var l = indexOf(LENGTHS, length);
            symbol(257 + l);
            put(length - LENGTHS[l], LENGTH_BITS[l]);
            var d = indexOf(DISTANCES, distance);
            code(d, 5);
            put(distance - DISTANCES[d], Math.max(0, d / 2 - 1));
            for (int i = at + 1; i < at + length && i + MIN_MATCH <= size; i++) {
                latest[hash(block, i)] = i;
            }
            at += length;
        }
        symbol(256);
    }

    private static int hash(byte[] block, int at) {
        var three = (block[at] & 0xff) << 16 | (block[at + 1] & 0xff) << 8 | block[at + 2] & 0xff;
        return three * 0x9E3779B1 >>> 32 - HASH_BITS;
    }

    // of the last that is not greater
    private static int indexOf(int[] from, int value) {
        var i = Arrays.binarySearch(from, value);
        return i >= 0 ? i : -i - 2;
    }

    private void symbol(int symbol) throws IOException {
        if (symbol < 144) {
            code(0x30 + symbol, 8);
        } else if (symbol < 256) {
            code(0x190 + symbol - 144, 9);
        } else if (symbol < 280) {
            code(symbol - 256, 7);
        } else {
            code(0xc0 + symbol - 280, 8);
        }
    }

    // a code goes with its highest bit first, all else with its lowest
    private void code(int code, int length) throws IOException {
        put(Integer.reverse(code) >>> 32 - length, length);
    }

    private void put(int value, int length) throws IOException {
        bits |= (long) value << count;
        count += length;
        while (count >= 8) {
            out.write((int) bits);
            bits >>>= 8;
            count -= 8;
        }
    }

    private void align() throws IOException {
        if (count > 0) {
            put(0, 8 - count);
        }
    }

    private void fourBytes(long value) throws IOException {
        for (int i = 0; i < 4; i++) {
            out.write((int) (value >>> 8 * i));
        }
    }
}
