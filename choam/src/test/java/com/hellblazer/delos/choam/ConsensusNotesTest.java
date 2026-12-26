/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.Checkpoint;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.FileConsensusLog;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.SecureRandom;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a committee member finds in its consensus log when it starts again
 *
 * @author hal.hildebrand
 */
public class ConsensusNotesTest {
    @TempDir
    Path dir;
    private SigningMember member;
    private SigningMember other;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        member = new ControlledIdentifierMember(stereotomy.newIdentifier());
        other = new ControlledIdentifierMember(stereotomy.newIdentifier());
    }

    @Test
    public void signsNoOtherBlockForAHeightThanBeforeTheRestart() {
        try (var log = log()) {
            var notes = new ConsensusNotes(log);
            assertTrue(notes.maySign(block(5, "a")));
            assertTrue(notes.maySign(block(6, "b")));
        }
        try (var log = log()) {
            var notes = new ConsensusNotes(log);
            assertTrue(notes.maySign(block(5, "a")), "the same again");
            assertFalse(notes.maySign(block(6, "other")));
            assertFalse(notes.maySign(block(7, "c")), "a block after one that differs");
        }
        try (var log = log()) {
            var notes = new ConsensusNotes(log);
            assertTrue(notes.maySign(block(6, "b")));
            assertTrue(notes.maySign(block(7, "d")), "refused before, so not signed");
        }
    }

    @Test
    public void keepsTheCheckpointItMade() {
        var made = Block.newBuilder()
                        .setHeader(Header.newBuilder().setHeight(1))
                        .setCheckpoint(Checkpoint.newBuilder().setByteSize(17))
                        .build();
        try (var log = log()) {
            var notes = new ConsensusNotes(log);
            assertNull(notes.checkpoint());
            notes.checkpointed(made);
        }
        try (var log = log()) {
            assertEquals(made, new ConsensusNotes(log).checkpoint());
        }
    }

    /** A unit in the log can have a transaction of a member that does not come back */
    @Test
    public void vouchesForTransactionsOfAMemberItKnewBeforeTheRestart() {
        var transaction = transactionOf(member);
        try (var log = log()) {
            var notes = new ConsensusNotes(log);
            notes.knows(member);
            notes.knows(member);
            assertFalse(notes.vouches(transaction), "while running, the member is known by the views");
        }
        try (var log = log()) {
            assertEquals(1, log.entries().size(), "written once");
            var notes = new ConsensusNotes(log);
            assertTrue(notes.vouches(transaction));
            assertFalse(notes.vouches(transaction.toBuilder().setContent(ByteString.copyFromUtf8("other")).build()));
            assertFalse(notes.vouches(transactionOf(other)), "never known");
        }
    }

    private Transaction transactionOf(SigningMember from) {
        return Session.transactionOf(from.getId(), 1, DigestAlgorithm.DEFAULT.getOrigin(),
                                     DigestAlgorithm.DEFAULT.digest("content").toDigeste(), from);
    }

    private FileConsensusLog log() {
        return new FileConsensusLog(dir.resolve("view.log"));
    }

    private HashedBlock block(long height, String content) {
        return new HashedBlock(DigestAlgorithm.DEFAULT, Block.newBuilder()
                                                             .setHeader(Header.newBuilder()
                                                                              .setHeight(height)
                                                                              .setBodyHash(DigestAlgorithm.DEFAULT.digest(
                                                                              content).toDigeste()))
                                                             .build());
    }
}
