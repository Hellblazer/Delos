/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import java.util.Random;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class PortableGzipTest {

    private static byte[] compressed(byte[] content) throws Exception {
        var out = new ByteArrayOutputStream();
        PortableGzip.compress(new ByteArrayInputStream(content), out);
        return out.toByteArray();
    }

    private static byte[] read(byte[] compressed) throws Exception {
        try (var in = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            return in.readAllBytes();
        }
    }

    // much of it repeats, near and far, and some of it does not
    private static byte[] content(int size, int values) {
        var random = new Random(0x1638);
        var content = new byte[size];
        for (int at = 0; at < size; ) {
            var length = Math.min(size - at, 1 + random.nextInt(600));
            if (at > 0 && random.nextBoolean()) {
                var from = random.nextInt(at);
                for (int i = 0; i < length; i++) {
                    content[at + i] = content[from + i];
                }
            } else {
                for (int i = 0; i < length; i++) {
                    content[at + i] = (byte) random.nextInt(values);
                }
            }
            at += length;
        }
        return content;
    }

    @Test
    public void anyReaderReadsIt() throws Exception {
        for (int size : new int[] { 0, 1, 2, 3, 4, 257, 258, 259, 65535, 65536, 65537, 300_000 }) {
            for (int values : new int[] { 1, 2, 60, 256 }) {
                var content = content(size, values);
                assertArrayEquals(content, read(compressed(content)), size + " of " + values);
            }
        }
    }

    @Test
    public void textGetsSmaller() throws Exception {
        var script = "INSERT INTO PUBLIC.ITEMS VALUES (1, 'the name of the item');\n".repeat(2000).getBytes();
        assertTrue(compressed(script).length < script.length / 20);
    }

    /** The members compare the hash: another result for the same content is another format */
    @Test
    public void theBytesAreTheSameEverywhere() throws Exception {
        var hash = DigestAlgorithm.SHA2_256.digest(compressed(content(200_000, 60))).getBytes();
        assertEquals("266566ea818e83ad401ef82d8bf6441e0cd770b245331c372a18b141c32251be", HexFormat.of().formatHex(hash));
    }
}
