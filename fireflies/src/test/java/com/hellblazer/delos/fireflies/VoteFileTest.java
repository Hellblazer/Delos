/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.proto.CastVotes;
import com.hellblazer.delos.fireflies.proto.SignedViewChange;
import com.hellblazer.delos.fireflies.proto.ViewChange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class VoteFileTest {
    @TempDir
    private Path dir;

    @Test
    public void theLastVotesAreThereAfterARestart() throws Exception {
        var file = dir.resolve("a").resolve("votes");
        assertEquals(Optional.empty(), new VoteFile(file).load());
        new VoteFile(file).store(votes(1));
        new VoteFile(file).store(votes(2));
        assertEquals(Optional.of(votes(2)), new VoteFile(file).load());
        try (var files = Files.list(file.getParent())) {
            assertEquals(1, files.count(), "something is left behind");
        }
    }

    /** Then the member is silent, as when there is no file */
    @Test
    public void aFileThatCannotBeReadHoldsNothing() throws Exception {
        var file = dir.resolve("votes");
        for (var content : new byte[][] { {}, { 1, 2, 3 } }) {
            Files.write(file, content);
            assertEquals(Optional.empty(), new VoteFile(file).load());
        }
        var whole = votes(3).toByteArray();
        Files.write(file, java.util.Arrays.copyOf(whole, whole.length - 1));
        assertEquals(Optional.empty(), new VoteFile(file).load());
    }

    @Test
    public void votesThatCannotBeWrittenAreRefused() throws Exception {
        var file = Files.createDirectories(dir.resolve("votes").resolve("not empty")).getParent();
        assertThrows(RuntimeException.class, () -> new VoteFile(file).store(votes(1)));
    }

    private static CastVotes votes(int attempts) {
        var votes = CastVotes.newBuilder().setLink(DigestAlgorithm.DEFAULT.digest("view").toDigeste());
        for (int i = 0; i < attempts; i++) {
            votes.addSaid(SignedViewChange.newBuilder().setChange(ViewChange.newBuilder().setAttempt(i + 1)));
        }
        return votes.build();
    }
}
