/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.ethereal.proto.LogEntry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.List;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class ConsensusRecordsTest {
    private final Digest member = DigestAlgorithm.DEFAULT.getOrigin().prefix(1);

    private File         blocks;
    @TempDir
    private Path         directory;
    private SecureRandom entropy;

    @BeforeEach
    public void before() throws Exception {
        entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        blocks = directory.resolve("blocks").toFile();
    }

    @Test
    public void aKeyIsUsedInOneCommitteeOnly() {
        var key = key();
        var records = new ConsensusRecords(blocks);
        records.add(key);
        records.take(view(1, key), member, key).orElseThrow().journal().close();

        assertTrue(records.newest().isEmpty());
        assertTrue(new ConsensusRecords(blocks).take(view(2, key), member, null).isEmpty());
    }

    @Test
    public void aLostLogTakesTheKeyWithIt() throws Exception {
        var key = key();
        var view = view(1, key);
        var records = new ConsensusRecords(blocks);
        records.add(key);
        records.take(view, member, key).orElseThrow().journal().close();
        for (var log : logs()) {
            Files.delete(log);
        }

        assertTrue(new ConsensusRecords(blocks).take(view, member, null).isEmpty());
    }

    @Test
    public void aSeatIsTakenUpAgain() throws Exception {
        var key = key();
        var next = key();
        var view = view(1, key);
        var records = new ConsensusRecords(blocks);
        records.add(key);
        records.add(next);
        try (var journal = records.take(view, member, key).orElseThrow().journal()) {
            journal.append(LogEntry.newBuilder().setEquivocator(3).build());
            journal.sync();
        }

        var restarted = new ConsensusRecords(blocks);
        assertEquals(next.member(), restarted.newest().orElseThrow().member());
        var seat = restarted.take(view, member, next).orElseThrow();
        try (var journal = seat.journal()) {
            assertEquals(key.member(), seat.key().member());
            assertArrayEquals(key.consensusKeyPair().getPrivate().getEncoded(),
                              seat.key().consensusKeyPair().getPrivate().getEncoded());
            assertArrayEquals(key.valueKeyPair().secretKey().getScalar(),
                              seat.key().valueKeyPair().secretKey().getScalar());
            assertEquals(2, journal.entries().size());
            assertEquals(3, journal.entries().getLast().getEquivocator());
        }
    }

    @Test
    public void noSeatWithoutTheKeyTheCommitteeKnows() throws Exception {
        var records = new ConsensusRecords(blocks);
        var offered = key();
        records.add(offered);

        assertTrue(records.take(view(1, key()), member, offered).isEmpty());
        assertTrue(records.take(view(1, offered), member.prefix(2), offered).isEmpty());
        assertEquals(List.of(), logs());
        assertEquals(offered.member(), records.newest().orElseThrow().member());
    }

    @Test
    public void onlyTheOwnerCanRead() throws Exception {
        var key = key();
        var records = new ConsensusRecords(blocks);
        records.add(key);
        records.add(key());
        records.take(view(1, key), member, key).orElseThrow().journal().close();

        assertEquals("rwx------", permissions(home()));
        try (var files = Files.list(home())) {
            var all = files.toList();
            assertEquals(2, all.size(), all.toString());
            for (var file : all) {
                assertEquals("rw-------", permissions(file), file.toString());
            }
        }
    }

    @Test
    public void whatIsOfFormerViewsIsDeleted() throws Exception {
        var first = key();
        var second = key();
        var records = new ConsensusRecords(blocks);
        records.add(first);
        records.take(view(1, first), member, first).orElseThrow().journal().close();
        records.add(second);
        records.add(key());
        var newest = key();
        records.add(newest);
        var view = view(2, second);
        records.take(view, member, second).orElseThrow().journal().close();
        assertEquals(2, logs().size());

        records.entered(view.hash);

        assertEquals(1, logs().size());
        var restarted = new ConsensusRecords(blocks);
        assertEquals(newest.member(), restarted.newest().orElseThrow().member());
        assertTrue(restarted.take(view(1, first), member, null).isEmpty());
        restarted.take(view, member, null).orElseThrow().journal().close();
    }

    @Test
    public void withoutAFileNothingIsWritten() throws Exception {
        var key = key();
        var records = new ConsensusRecords(null);
        records.add(key);
        assertEquals(key, records.take(view(1, key), member, key).orElseThrow().key());
        records.entered(view(1, key).hash);
        try (var files = Files.list(directory)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    public void aDamagedLogTakesNoSeatAndIsLeftAsItIs() throws Exception {
        var key = key();
        var view = view(1, key);
        var records = new ConsensusRecords(blocks);
        records.add(key);
        try (var journal = records.take(view, member, key).orElseThrow().journal()) {
            journal.append(LogEntry.newBuilder().setEquivocator(3).build());
            journal.sync();
        }
        var file = logs().getFirst();
        var bytes = Files.readAllBytes(file);
        bytes[40] ^= 1; // in the first entry, which had been synced
        Files.write(file, bytes);
        // as if stopped before the key was gone from the file of keys
        new ConsensusRecords(blocks).add(key);

        var restarted = new ConsensusRecords(blocks);
        var logged = capture(() -> {
            assertTrue(restarted.take(view, member, key).isEmpty(), "took a seat with a damaged log");
        });

        assertArrayEquals(bytes, Files.readAllBytes(file), "the log is left as it is");
        assertTrue(logged.stream()
                         .anyMatch(e -> e.getLevel() == Level.ERROR && e.getFormattedMessage().contains(file.toString())),
                   "no error which names the file: " + logged);
        assertTrue(new ConsensusRecords(blocks).newest().isEmpty(), "the key is still in the file of keys");
        Files.delete(file);
        assertTrue(restarted.take(view, member, null).isEmpty());
        assertTrue(new ConsensusRecords(blocks).take(view, member, null).isEmpty());
    }

    @Test
    public void anExistingFileOfKeysIsMadeReadableByItsOwnerOnly() throws Exception {
        new ConsensusRecords(blocks).add(key());
        var keys = home().resolve("keys");
        Files.setPosixFilePermissions(keys, PosixFilePermissions.fromString("rw-r--r--"));

        new ConsensusRecords(blocks);

        assertEquals("rw-------", permissions(keys));
    }

    @Test
    public void warnsOnceWhereFileModesProtectNothing() throws Exception {
        var key = key();
        var logged = capture(() -> {
            var records = new ConsensusRecords(blocks, false);
            records.add(key);
            records.add(key());
            records.take(view(1, key), member, key).orElseThrow().journal().close();
            records.entered(view(1, key).hash);
        });

        assertEquals(1, logged.stream()
                              .filter(e -> e.getLevel() == Level.WARN
                              && e.getFormattedMessage().contains("not protected"))
                              .count(), logged.toString());
    }

    private List<ILoggingEvent> capture(Runnable run) {
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        var logger = (Logger) LoggerFactory.getLogger(ConsensusRecords.class);
        logger.addAppender(appender);
        try {
            run.run();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list;
    }

    private Path home() {
        return directory.resolve("blocks.consensus");
    }

    private NextView key() {
        var pair = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy);
        return new NextView(
        ValueKeysTest.name(ViewMember.newBuilder().setId(member.toDigeste()).setConsensusKey(bs(pair.getPublic()))).build(),
        pair, ValueKeysTest.keyOf(member));
    }

    private List<Path> logs() throws IOException {
        try (var files = Files.list(home())) {
            return files.filter(f -> f.toString().endsWith(".log")).toList();
        }
    }

    private String permissions(Path path) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
    }

    private HashedCertifiedBlock view(long height, NextView key) {
        var join = Join.newBuilder().setMember(SignedViewMember.newBuilder().setVm(key.member()));
        return new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder()
                                                                               .setBlock(Block.newBuilder()
                                                                                              .setHeader(
                                                                                              Header.newBuilder()
                                                                                                    .setHeight(height))
                                                                                              .setReconfigure(
                                                                                              Reconfigure.newBuilder()
                                                                                                         .addJoins(
                                                                                                         join)))
                                                                               .build());
    }
}
