/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayInputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** Every algorithm makes a digest of the length it says, and the same one from an array and from a stream */
public class DigestAlgorithmTest {

    @ParameterizedTest
    @EnumSource(DigestAlgorithm.class)
    public void digestsHaveTheirLength(DigestAlgorithm algorithm) {
        for (var text : new String[] { "", "abc", "a longer text ".repeat(100) }) {
            var bytes = text.getBytes(UTF_8);
            var digest = algorithm.digest(bytes);
            assertEquals(algorithm.digestLength(), digest.getBytes().length);
            assertEquals(digest, algorithm.digest(bytes, bytes.length));
            assertEquals(digest, algorithm.digest(new ByteArrayInputStream(bytes)));
            assertEquals(digest, Digest.from(digest.toDigeste()));
        }
        assertEquals(algorithm, algorithm.getLast().getAlgorithm());
        assertEquals(algorithm.longLength(), algorithm.getOrigin().toDigeste().getHashCount());
        if (algorithm != DigestAlgorithm.NONE) {
            assertNotEquals(algorithm.digest("a"), algorithm.digest("b"));
        }
    }
}
