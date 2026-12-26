/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.proto.CastVotes;
import com.hellblazer.delos.fireflies.proto.SignedViewChange;
import com.hellblazer.delos.fireflies.proto.ViewChange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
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
        assertEquals(Optional.empty(), load(file));
        for (int i = 1; i <= 2; i++) {
            var votes = new VoteFile(file);
            votes.load();
            votes.store(votes(i));
            votes.close();
        }
        assertEquals(Optional.of(votes(2)), load(file));
        try (var files = Files.list(file.getParent())) {
            assertEquals(2, files.count(), "more is left behind than the votes and the lock");
        }
    }

    /** If it were empty, the member would vote again for what it has voted on */
    @Test
    public void aFileThatCannotBeReadIsNotEmpty() throws Exception {
        var file = dir.resolve("votes");
        Files.write(file, new byte[] { 1, 2, 3 });
        assertThrows(UncheckedIOException.class, () -> load(file));
        var whole = votes(3).toByteArray();
        Files.write(file, java.util.Arrays.copyOf(whole, whole.length - 1));
        assertThrows(UncheckedIOException.class, () -> load(file));
        var votes = new VoteFile(file);
        assertThrows(UncheckedIOException.class, votes::load);
        votes.store(votes(4)); // of the new run
        assertEquals(Optional.of(votes(4)), votes.load());
        votes.close();
    }

    @Test
    public void votesThatCannotBeWrittenAreRefused() throws Exception {
        var file = Files.createDirectories(dir.resolve("votes").resolve("not empty")).getParent();
        var votes = new VoteFile(file);
        assertThrows(UncheckedIOException.class, votes::load);
        assertThrows(UncheckedIOException.class, () -> votes.store(votes(1)));
        votes.close();
    }

    /** Two that vote for one member could say two things */
    @Test
    public void oneAtATimeHasTheFile() {
        var file = dir.resolve("votes");
        var first = new VoteFile(file);
        first.load();
        first.store(votes(1));
        var second = new VoteFile(file);
        assertEquals(Optional.empty(), second.load());
        assertThrows(IllegalStateException.class, () -> second.store(votes(2)));
        first.store(votes(3));
        first.close();
        assertThrows(IllegalStateException.class, () -> first.store(votes(4)));
        assertThrows(IllegalStateException.class, () -> second.store(votes(2)), "it has not seen what is there");
        assertEquals(Optional.of(votes(3)), second.load());
        second.store(votes(4));
        second.close();
        assertEquals(Optional.of(votes(4)), load(file));
    }

    private static Optional<CastVotes> load(Path file) {
        var votes = new VoteFile(file);
        try {
            return votes.load();
        } finally {
            votes.close();
        }
    }

    private static CastVotes votes(int attempts) {
        var votes = CastVotes.newBuilder().setRun(ByteString.copyFromUtf8("a run")).setLink(DigestAlgorithm.DEFAULT.digest("view").toDigeste());
        for (int i = 0; i < attempts; i++) {
            votes.addSaid(SignedViewChange.newBuilder().setChange(ViewChange.newBuilder().setAttempt(i + 1)));
        }
        return votes.build();
    }
}
