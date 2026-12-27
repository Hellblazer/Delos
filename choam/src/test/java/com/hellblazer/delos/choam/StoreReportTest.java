/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.MVBlockStore;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.ethereal.proto.LogEntry;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.IntStream;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The stores of four members, with a genesis and a block after it, are read as a person would */
public class StoreReportTest {
    private static final DigestAlgorithm DIGEST  = DigestAlgorithm.DEFAULT;
    private static final String          GOES_ON = "The chain can go on with these members.";

    private final List<Digest>         members = IntStream.range(0, 4).mapToObj(i -> DIGEST.digest("member " + i)).toList();
    @TempDir
    private       Path                 directory;
    private       SecureRandom         entropy;
    private       List<NextView>       keys;
    private       HashedCertifiedBlock genesis;
    private       HashedCertifiedBlock next;

    @BeforeEach
    public void before() throws Exception {
        entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        keys = members.stream().map(this::key).toList();
        genesis = certified(Header.newBuilder().setHeight(0).setLastCheckpoint(-1).setLastReconfig(-1),
                            Block.newBuilder().setGenesis(Genesis.newBuilder().setInitialView(committee(keys))), keys);
        next = certified(after(genesis), Block.newBuilder().setExecutions(Executions.newBuilder()), keys);
        for (int i = 0; i < 4; i++) {
            store(i, genesis, next);
            var records = new ConsensusRecords(file(i));
            records.add(keys.get(i));
            records.take(genesis, members.get(i), null).orElseThrow().journal().close();
        }
    }

    @Test
    public void aQuorumOfTheCommitteeIsEnough() throws Exception {
        var before = contents();
        var said = new ByteArrayOutputStream();

        assertTrue(report(said, 0, 1, 2), said.toString());

        assertTrue(said.toString().contains("newest block: 1 EXECUTIONS hash: " + next.hash), said.toString());
        assertTrue(said.toString().contains("missing: [" + members.get(3) + "]"), said.toString());
        assertEquals(before, contents(), "the files are changed");
        assertFalse(report(said, 0, 1));
    }

    /** A store that is behind knows of an older committee only. Its member may have the key for the newest */
    @Test
    public void theNewestCommitteeCounts() throws Exception {
        var others = members.stream().map(this::key).toList();
        var view = certified(after(next), Block.newBuilder().setReconfigure(committee(others)), keys);
        store(0, view);
        for (int i = 0; i < 3; i++) {
            new ConsensusRecords(file(i)).add(others.get(i));
        }
        var records = new ConsensusRecords(file(0));
        records.take(view, members.get(0), null).orElseThrow().journal().close();
        var said = new ByteArrayOutputStream();

        assertTrue(report(said, 0, 1, 2), said.toString());
        assertTrue(said.toString().contains("The newest committee is of block: 2 hash: " + view.hash), said.toString());
        assertTrue(said.toString().contains(file(0) + ": the seat of: " + members.get(0) + ", log whole"), said.toString());
        assertTrue(said.toString().contains(file(1) + ": the seat of: " + members.get(1) + ", not taken yet"), said.toString());
        assertFalse(report(said, 0, 1, 3), "the last one has no key for that committee");
        assertTrue(report(said, 1, 2, 3), "none of these knows of it");
    }

    @Test
    public void aDamagedLogHasNoSeat() throws Exception {
        try (var journal = new ConsensusRecords(file(0)).take(genesis, members.get(0), null).orElseThrow().journal()) {
            journal.append(LogEntry.newBuilder().setEquivocator(3).build());
            journal.sync();
            journal.append(LogEntry.newBuilder().setEquivocator(2).build()); // says that those before were synced
        }
        try (var files = Files.list(Path.of(file(0) + ".consensus"))) {
            var log = files.filter(f -> f.toString().endsWith(".log")).findFirst().orElseThrow();
            var bytes = Files.readAllBytes(log);
            bytes[40] ^= 1;
            Files.write(log, bytes);
        }
        var said = new ByteArrayOutputStream();

        assertFalse(report(said, 0, 1, 2));
        assertTrue(said.toString().contains("no seat, the log is damaged"), said.toString());
        assertTrue(report(said, 0, 1, 2, 3));
    }

    @Test
    public void aCopyIsNoSecondSeat() throws Exception {
        copy(file(0).toPath(), file(4).toPath());
        copy(Path.of(file(0) + ".consensus"), Path.of(file(4) + ".consensus"));
        var said = new ByteArrayOutputStream();

        assertFalse(report(said, 0, 1, 2, 4));
        assertTrue(said.toString().contains("Only one copy"), said.toString());
    }

    @Test
    public void twoChainsAreForAPersonToDecide() throws Exception {
        var other = certified(after(genesis), Block.newBuilder()
                                                   .setExecutions(Executions.newBuilder()
                                                                            .addExecutions(Transaction.newBuilder())), keys);
        Files.delete(file(2).toPath());
        store(2, genesis, other);
        var said = new ByteArrayOutputStream();

        assertFalse(report(said, 0, 1, 2, 3));
        assertTrue(said.toString().contains("differ at block: 1"), said.toString());
        assertFalse(said.toString().contains(GOES_ON), said.toString());

        // also if the one that differs has gone on, and no longer has what it differs at as its newest
        var after = certified(after(other), Block.newBuilder().setExecutions(Executions.newBuilder()), keys);
        store(2, after);
        said.reset();
        assertFalse(report(said, 0, 1, 2, 3));
        assertTrue(said.toString().contains("differ at block: 1"), said.toString());
    }

    @Test
    public void aBlockWithoutItsCertificationsDoesNotCount() throws Exception {
        var alone = certified(after(next), Block.newBuilder().setExecutions(Executions.newBuilder()), keys.subList(0, 1));
        store(0, alone);
        var said = new ByteArrayOutputStream();

        assertFalse(report(said, 0, 1, 2, 3));
        assertTrue(said.toString().contains("certified by: 1 of: 4, needed: 2"), said.toString());
    }

    @Test
    public void whatCannotBeReadIsNamed() throws Exception {
        var said = new ByteArrayOutputStream();
        assertFalse(report(said, 0, 1, 2, 5));
        assertTrue(said.toString().contains(file(5) + ": no such file"), said.toString());
        assertFalse(said.toString().contains(GOES_ON), said.toString());

        var open = new Parameters.MvStoreBuilder().setFileName(file(3)).build();
        try {
            assertFalse(report(said, 0, 1, 2, 3));
            assertTrue(said.toString().contains(file(3) + ": cannot be read"), said.toString());
        } finally {
            open.close();
        }
        try (var _ = new ConsensusRecords(file(3)).take(genesis, members.get(3), null).orElseThrow().journal()) {
            assertFalse(report(said, 0, 1, 2, 3));
            assertTrue(said.toString().contains(file(3) + ": the consensus records cannot be read"), said.toString());
        }
        assertTrue(report(said, 0, 1, 2, 3));
        assertTrue(said.toString().contains(GOES_ON), said.toString());
    }

    /** Whoever cannot look into the directory must not take it for one without the seat */
    @Test
    public void recordsThatCannotBeReadAreNoLostSeat() throws Exception {
        var home = Path.of(file(3) + ".consensus");
        assumeTrue(home.getFileSystem().supportedFileAttributeViews().contains("posix"));
        assumeFalse(System.getProperty("user.name").equals("root"));
        var said = new ByteArrayOutputStream();
        Files.setPosixFilePermissions(home, Set.of());
        try {
            assertFalse(report(said, 0, 1, 2, 3));
            assertTrue(said.toString().contains(file(3) + ": the consensus records cannot be read"), said.toString());
        } finally {
            Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
        }
        Files.move(home, directory.resolve("elsewhere"));
        assertTrue(report(said, 0, 1, 2, 3));
        assertTrue(said.toString().contains(file(3) + ": no seat, there is no directory"), said.toString());
    }

    /** Its member throws away what it has, or does not restore from it */
    @Test
    public void aStoreThatNobodyCanStartFromHasNoSeat() throws Exception {
        var store = new MVBlockStore(DIGEST, new Parameters.MvStoreBuilder().setFileName(file(0)).build());
        store.setJoining(true);
        store.close();
        var said = new ByteArrayOutputStream();

        assertFalse(report(said, 0, 1, 2));
        assertTrue(said.toString().contains("had not finished joining"), said.toString());
        assertTrue(report(said, 0, 1, 2, 3));
    }

    /** The founders sign it with other keys than those of the committee */
    @Test
    public void aGroupThatStoppedAfterItsGenesisGoesOn() throws Exception {
        for (int i = 0; i < 4; i++) {
            Files.delete(file(i).toPath());
            store(i, new HashedCertifiedBlock(DIGEST, genesis.certifiedBlock.toBuilder().clearCertifications().build()));
        }
        var said = new ByteArrayOutputStream();

        assertTrue(report(said, 0, 1, 2), said.toString());
    }

    private Header.Builder after(HashedCertifiedBlock block) {
        return Header.newBuilder()
                     .setHeight(block.height().longValue() + 1)
                     .setPrevious(block.hash.toDigeste())
                     .setLastCheckpoint(0)
                     .setLastCheckpointHash(genesis.hash.toDigeste())
                     .setLastReconfig(0)
                     .setLastReconfigHash(genesis.hash.toDigeste());
    }

    private HashedCertifiedBlock certified(Header.Builder header, Block.Builder body, List<NextView> by) {
        var block = body.setHeader(header.setBodyHash(HashedBlock.hashBody(body.build(), DIGEST).toDigeste())).build();
        var certified = CertifiedBlock.newBuilder().setBlock(block);
        for (var key : by) {
            var signer = new Signer.SignerImpl(key.consensusKeyPair().getPrivate(), ULong.valueOf(0));
            certified.addCertifications(Certification.newBuilder()
                                                     .setId(key.member().getId())
                                                     .setSignature(signer.sign(block.getHeader().toByteString()).toSig()));
        }
        return new HashedCertifiedBlock(DIGEST, certified.build());
    }

    private Reconfigure committee(List<NextView> of) {
        var committee = Reconfigure.newBuilder();
        of.forEach(key -> committee.addJoins(Join.newBuilder().setMember(SignedViewMember.newBuilder().setVm(key.member()))));
        return committee.build();
    }

    /** By name, all files with what is in them */
    private TreeMap<String, String> contents() throws Exception {
        var contents = new TreeMap<String, String>();
        try (var files = Files.walk(directory)) {
            for (var file : files.filter(Files::isRegularFile).toList()) {
                contents.put(file.toString(), DIGEST.digest(Files.readAllBytes(file)).toString());
            }
        }
        return contents;
    }

    private void copy(Path from, Path to) throws Exception {
        try (var files = Files.walk(from)) {
            for (var file : new ArrayList<>(files.toList())) {
                Files.copy(file, to.resolve(from.relativize(file).toString()));
            }
        }
    }

    private File file(int member) {
        return directory.resolve("blocks-" + member).toFile();
    }

    private NextView key(Digest member) {
        var pair = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy);
        return new NextView(
        ValueKeysTest.name(ViewMember.newBuilder().setId(member.toDigeste()).setConsensusKey(bs(pair.getPublic()))).build(),
        pair, ValueKeysTest.keyOf(member));
    }

    private boolean report(ByteArrayOutputStream said, int... of) {
        said.reset();
        return StoreReport.report(Arrays.stream(of).mapToObj(this::file).toList(), DIGEST, new PrintStream(said, true));
    }

    private void store(int member, HashedCertifiedBlock... blocks) {
        var store = new MVBlockStore(DIGEST, new Parameters.MvStoreBuilder().setFileName(file(member)).build());
        try {
            Arrays.stream(blocks).forEach(store::put);
        } finally {
            store.close();
        }
    }
}
