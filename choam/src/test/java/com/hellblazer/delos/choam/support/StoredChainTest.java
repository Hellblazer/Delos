/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.TransactionExecutor;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.QualifiedBase64;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.type.DataType;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a member makes of the blocks in its store when it starts
 */
public class StoredChainTest {
    private static final int             CARDINALITY = 4;
    private static final DigestAlgorithm DIGEST      = DigestAlgorithm.DEFAULT;

    private final Executor              executor = new Executor();
    private       BlockChainStateHolder chain;
    private       HashedCertifiedBlock  checkpoint;
    private       CheckpointManagerImpl checkpoints;
    @TempDir
    private       File                  directory;
    private       SecureRandom          entropy;
    private       HashedCertifiedBlock  head;
    private       MVStore               mvStore;
    private       Parameters            params;
    private       List<Signer>          pending;
    private       List<Signer>          signers;
    private       MVBlockStore          store;
    private       HashedCertifiedBlock  view;

    @Test
    public void aBlockOfAnotherChainIsPast() throws Exception {
        genesis();
        var first = executions(1);
        var restored = restored();

        assertTrue(restored.isPast(first));
        var foreign = certify(header(1).setBodyHash(DIGEST.getLast().toDigeste()), Block.newBuilder().setExecutions(
        Executions.newBuilder().addExecutions(transaction(66))));
        assertTrue(restored.isPast(foreign));
        assertFalse(restored.isPast(
        certify(header(2), Block.newBuilder().setExecutions(Executions.getDefaultInstance()))));
    }

    @Test
    public void aBlockThatDoesNotFollowIsRefused() throws Exception {
        genesis();
        var first = executions(1);
        head = certify(header(1), Block.newBuilder().setExecutions(Executions.getDefaultInstance()));
        executions(1);
        executor.executed = new TransactionExecutor.Executed(first.height(), first.hash, 0);

        assertThrows(IllegalStateException.class, chain()::restore);
        assertNull(chain.getGenesis());
    }

    /** The certifications hold for any body under the header */
    @Test
    public void aBlockWithTheBodyOfAnotherIsRefused() throws Exception {
        genesis();
        var genuine = executions(1);
        var forged = genuine.certifiedBlock.toBuilder();
        forged.getBlockBuilder().setExecutions(Executions.newBuilder().addExecutions(transaction(7)));
        store.put(new HashedCertifiedBlock(DIGEST, forged.build()));

        assertThrows(IllegalStateException.class, chain()::restore);
        assertEquals(List.of("genesis"), executor.log);
    }

    @Test
    public void aBlockWithTooFewCertificationsIsRefused() throws Exception {
        genesis();
        signers = signers.subList(0, 1);
        executions(1);

        assertThrows(IllegalStateException.class, chain()::restore);
        assertEquals(List.of("genesis"), executor.log);
    }

    @Test
    public void aPartlyExecutedBlockIsRefused() throws Exception {
        genesis();
        var first = executions(3);
        executor.executed = new TransactionExecutor.Executed(first.height(), first.hash, 1);

        assertThrows(IllegalStateException.class, chain()::restore);
        assertEquals(List.of(), executor.log);
    }

    @Test
    public void anEmptyStoreIsNothingToRestore() {
        assertFalse(chain().exists());
        assertFalse(chain().restore());
        assertNull(chain.getGenesis());
    }

    @Test
    public void blocksThatTheExecutorHasAreNotExecutedAgain() throws Exception {
        genesis();
        executions(2);
        reconfigure();
        var executed = executions(2);
        var last = executions(1);
        executor.executed = new TransactionExecutor.Executed(executed.height(), executed.hash, 1);

        restored();

        assertEquals(List.of("begin 4", "execute 0", "end 4"), executor.log);
        assertEquals(last.hash, chain.getHead().hash);
        assertEquals(view.hash, chain.getView().hash);
        assertEquals(checkpoint.hash, checkpoints.currentCheckpoint().hash);
    }

    @Test
    public void joinThatDidNotCompleteIsNotRestored() throws Exception {
        genesis();
        store = new MVBlockStore(DIGEST, new MVStore.Builder().open());
        executions(1);

        assertTrue(chain().exists());
        assertFalse(chain().restore());
        assertNull(chain.getGenesis());
    }

    /** The member stopped while it fetched: there is a genesis, and what follows it is neither complete nor validated */
    @Test
    public void whatAnUnfinishedJoinFetchedIsDiscarded() throws Exception {
        genesis();
        executions(1);
        checkpoint();
        executions(1);
        store.setJoining(true);
        store.remove(ULong.valueOf(1));

        assertFalse(chain().restore());

        assertEquals(List.of(), executor.log);
        assertFalse(chain().exists());
        assertFalse(store.isJoining());
        assertEquals(0, store.createCheckpoint(checkpoint.height()).size());
        assertNull(store.hash(ULong.valueOf(0)));
    }

    @Test
    public void whatAFinishedJoinFetchedIsRestored() throws Exception {
        genesis();
        store.setJoining(true);
        executions(1);
        store.setJoining(false);

        restored();

        assertEquals(List.of("genesis", "begin 1", "execute 0", "end 1"), executor.log);
    }

    @Test
    public void stateOfAnotherChainIsRefused() throws Exception {
        genesis();
        executions(1);
        executor.executed = new TransactionExecutor.Executed(ULong.valueOf(1), DIGEST.getLast(), 0);

        assertThrows(IllegalStateException.class, chain()::restore);
    }

    @Test
    public void stateWithoutBlocksIsRefused() {
        executor.executed = new TransactionExecutor.Executed(ULong.valueOf(1), DIGEST.getLast(), 0);

        assertThrows(IllegalStateException.class, chain()::restore);
    }

    @Test
    public void withoutStateTheChainIsExecutedFromGenesis() throws Exception {
        genesis();
        executions(1);
        reconfigure();
        executions(2);

        restored();

        assertEquals(
        List.of("genesis", "begin 1", "execute 0", "end 1", "begin 2", "end 2", "begin 3", "execute 0", "execute 1",
                "end 3"), executor.log);
    }

    @Test
    public void withoutStateTheChainIsExecutedFromTheCheckpoint() throws Exception {
        genesis();
        executions(1);
        checkpoint();
        var last = executions(1);

        restored();

        assertEquals(List.of("restore 2", "begin 3", "execute 0", "end 3"), executor.log);
        assertEquals(last.hash, chain.getHead().hash);
        assertEquals(checkpoint.hash, checkpoints.currentCheckpoint().hash);
        assertNotNull(checkpoints.getCheckpointState(checkpoint.height()));
    }

    /** The executor has a state that it cannot go on with */
    @Test
    public void stateToBeBuiltAgainIsExecutedFromGenesis() throws Exception {
        genesis();
        var last = executions(1);
        executor.executed = toBeBuiltAgain(last);

        restored();

        assertEquals(List.of("genesis", "begin 1", "execute 0", "end 1"), executor.log);
        assertEquals(last.hash, chain.getHead().hash);
    }

    @Test
    public void stateToBeBuiltAgainIsExecutedFromTheCheckpoint() throws Exception {
        genesis();
        executions(1);
        checkpoint();
        var last = executions(1);
        executor.executed = toBeBuiltAgain(last);
        store.remove(ULong.valueOf(1));

        restored();

        assertEquals(List.of("restore 2", "begin 3", "execute 0", "end 3"), executor.log);
    }

    @Test
    public void stateToBeBuiltAgainWithoutBlocksIsRefused() {
        executor.executed = new TransactionExecutor.Executed(ULong.valueOf(1), DIGEST.getLast(), StoredChain.REBUILD);

        assertThrows(IllegalStateException.class, chain()::restore);
        assertEquals(List.of(), executor.log);
    }

    /** Nothing is executed, so the executor keeps what it has */
    @Test
    public void stateToBeBuiltAgainIsRefusedWhenABlockIsMissing() throws Exception {
        genesis();
        executions(1);
        executions(1);
        var last = executions(1);
        executor.executed = toBeBuiltAgain(last);
        store.remove(ULong.valueOf(2));

        assertThrows(IllegalStateException.class, chain()::restore);
        assertEquals(List.of(), executor.log);
    }

    @Test
    public void stateToBeBuiltAgainIsRefusedWhenABlockAfterTheCheckpointIsMissing() throws Exception {
        genesis();
        checkpoint();
        executions(1);
        var last = executions(1);
        executor.executed = toBeBuiltAgain(last);
        store.remove(ULong.valueOf(2));

        assertThrows(IllegalStateException.class, chain()::restore);
        assertEquals(List.of(), executor.log);
    }

    /**
     * MVStore commits by itself, in the middle of a put too. Whichever write it follows, the member starts from what is
     * then in the file.
     */
    @Test
    public void aCommitAfterAnyWriteOfAPutLeavesAStoreThatRestores() throws Exception {
        genesis();
        var blocks = new ArrayList<>(List.of(head));
        blocks.add(executions(1));
        reconfigure();
        blocks.add(head);
        blocks.add(executions(1));

        var file = new File(directory, "blocks");
        var written = new MVStore.Builder().fileName(file.getPath()).open();
        new MVBlockStore(DIGEST, written); // the maps, as a member creates them
        written.close();
        written = new MVStore.Builder().fileName(file.getPath()).open();
        written.setAutoCommitDelay(0);
        var putting = new HashedCertifiedBlock[1];
        var broken = new ArrayList<String>();
        var writes = new AtomicInteger();
        var live = written;
        Runnable commit = () -> {
            live.commit();
            var write = writes.incrementAndGet();
            try {
                startFrom(file, putting[0]);
            } catch (Throwable t) {
                broken.add("write " + write + ", in the put of " + putting[0].height() + ": " + t.getMessage());
            }
        };
        written.openMap("BLOCKS", new Watched.Builder<ULong, byte[]>(commit).keyType(new HeightType()));
        written.openMap("HASHES", new Watched.Builder<ULong, Digest>(commit).keyType(new HeightType())
                                                                             .valueType(new DigestType()));
        written.openMap("HASH_TO_HEIGHT", new Watched.Builder<Digest, ULong>(commit).keyType(new DigestType())
                                                                                     .valueType(new HeightType()));
        written.openMap("CERTIFICATIONS", new Watched.Builder<ULong, byte[]>(commit).keyType(new HeightType()));
        written.openMap("VIEW_CHAIN", new Watched.Builder<ULong, ULong>(commit).keyType(new HeightType())
                                                                               .valueType(new HeightType()));
        var writing = new MVBlockStore(DIGEST, written);
        for (var block : blocks) {
            putting[0] = block;
            writing.put(block);
        }
        written.close();

        assertEquals(List.of(), broken);
        // four writes of each block, and one more of each view
        assertEquals(4 * blocks.size() + 2, writes.get());
    }

    @Test
    public void aCheckpointThatIsNotStoredTakesNothingFromABlockBeingPut() throws Exception {
        aFailureOfAnotherThreadDuringAPut(
        other -> other.putCheckpoint(ULong.valueOf(9), new File(directory, "none"),
                                     Checkpoint.newBuilder().setSegmentSize(8).setCount(1).build()));
    }

    @Test
    public void aCheckpointChainThatDoesNotValidateTakesNothingFromABlockBeingPut() throws Exception {
        aFailureOfAnotherThreadDuringAPut(other -> other.validateCheckpointChain(ULong.valueOf(99)));
    }

    @Test
    public void aMalformedCertificationDoesNotCount() throws Exception {
        genesis();
        var good = executions(1).certifiedBlock;
        // not verifiable by this method, and unknown
        for (int code : new int[] { SignatureAlgorithm.BLS_12_381.signatureCode(), 99 }) {
            var malformed = Certification.newBuilder()
                                         .setId(id(0))
                                         .setSignature(Sig.newBuilder()
                                                          .setCode(code)
                                                          .addSignatures(ByteString.copyFrom(new byte[64])));
            store.put(new HashedCertifiedBlock(DIGEST, good.toBuilder().setCertifications(0, malformed).build()));
            chain = new BlockChainStateHolder(DIGEST, 10);
            executor.log.clear();
            restored();
            assertTrue(executor.log.contains("end 1"));

            var few = CertifiedBlock.newBuilder()
                                    .setBlock(good.getBlock())
                                    .addCertifications(malformed)
                                    .addCertifications(good.getCertifications(1));
            store.put(new HashedCertifiedBlock(DIGEST, few.build()));
            chain = new BlockChainStateHolder(DIGEST, 10);
            assertThrows(IllegalStateException.class, chain()::restore);
        }
    }

    @BeforeEach
    public void setUp() throws Exception {
        entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        mvStore = new MVStore.Builder().open();
        store = new MVBlockStore(DIGEST, mvStore);
        chain = new BlockChainStateHolder(DIGEST, 10);
        var member = new ControlledIdentifierMember(
        new StereotomyImpl(new MemKeyStore(), new MemKERL(DIGEST), entropy).newIdentifier());
        params = Parameters.newBuilder()
                           .build(RuntimeParameters.newBuilder()
                                                   .setMember(member)
                                                   .setProcessor(executor)
                                                   .setRestorer(
                                                   (block, _) -> executor.log.add("restore " + block.height()))
                                                   .build());
        checkpoints = new CheckpointManagerImpl(store, params);
    }

    @AfterEach
    public void tearDown() {
        mvStore.close();
    }

    private HashedCertifiedBlock certify(Header.Builder header, Block.Builder body) {
        if (!header.hasBodyHash()) {
            header.setBodyHash(HashedBlock.hashBody(body.build(), DIGEST).toDigeste());
        }
        var block = body.setHeader(header).build();
        var certified = CertifiedBlock.newBuilder().setBlock(block);
        for (int i = 0; i < signers.size(); i++) {
            certified.addCertifications(Certification.newBuilder()
                                                     .setId(id(i))
                                                     .setSignature(signers.get(i)
                                                                          .sign(block.getHeader().toByteString())
                                                                          .toSig()));
        }
        return new HashedCertifiedBlock(DIGEST, certified.build());
    }

    private StoredChain chain() {
        return new StoredChain(store, executor, checkpoints, chain, DIGEST, DIGEST.getOrigin());
    }

    private void checkpoint() throws Exception {
        var state = new File(directory, "state");
        Files.writeString(state.toPath(), "the state of the executor");
        var body = BlockBuilders.checkpoint(DIGEST, state, 8, checkpoint.hash, 2, DIGEST.getOrigin());
        put(Block.newBuilder().setCheckpoint(body));
        store.putCheckpoint(head.height(), state, body);
        checkpoint = head;
    }

    private HashedCertifiedBlock executions(int transactions) {
        var body = Executions.newBuilder();
        for (int i = 0; i < transactions; i++) {
            body.addExecutions(transaction(i));
        }
        return put(Block.newBuilder().setExecutions(body));
    }

    private void genesis() {
        signers = new ArrayList<>();
        head = certify(Header.newBuilder().setHeight(0).setLastCheckpoint(-1).setLastReconfig(-1),
                       Block.newBuilder().setGenesis(Genesis.newBuilder().setInitialView(newView())));
        store.put(head);
        view = checkpoint = head;
    }

    private Header.Builder header(long height) {
        return Header.newBuilder()
                     .setHeight(height)
                     .setPrevious(head.hash.toDigeste())
                     .setLastCheckpoint(checkpoint.height().longValue())
                     .setLastCheckpointHash(checkpoint.hash.toDigeste())
                     .setLastReconfig(view.height().longValue())
                     .setLastReconfigHash(view.hash.toDigeste());
    }

    private com.hellblazer.delos.cryptography.proto.Digeste id(int member) {
        return DIGEST.digest("member: " + member).toDigeste();
    }

    // The committee gets new keys
    private Reconfigure newView() {
        var next = new ArrayList<Signer>();
        var reconfigure = Reconfigure.newBuilder();
        for (int i = 0; i < CARDINALITY; i++) {
            var keys = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy);
            next.add(new Signer.SignerImpl(keys.getPrivate(), ULong.valueOf(0)));
            reconfigure.addJoins(Join.newBuilder()
                                     .setMember(SignedViewMember.newBuilder()
                                                                .setVm(ViewMember.newBuilder()
                                                                                 .setId(id(i))
                                                                                 .setConsensusKey(
                                                                                 QualifiedBase64.bs(keys.getPublic())))));
        }
        pending = next;
        if (signers.isEmpty()) {
            signers = next;
        }
        return reconfigure.build();
    }

    private HashedCertifiedBlock put(Block.Builder body) {
        head = certify(header(head.height().longValue() + 1), body);
        store.put(head);
        return head;
    }

    private void reconfigure() {
        // the block is certified by the committee before it
        view = put(Block.newBuilder().setReconfigure(newView()));
        signers = pending;
    }

    private StoredChain restored() {
        var restored = chain();
        assertTrue(restored.restore());
        return restored;
    }

    /**
     * Another thread fails at its work on the store between two writes of a put, and the member is then started from the
     * file
     */
    private void aFailureOfAnotherThreadDuringAPut(Consumer<MVBlockStore> failing) throws Exception {
        genesis();
        var genesis = head;
        var block = executions(1);

        var file = new File(directory, "blocks");
        var written = new MVStore.Builder().fileName(file.getPath()).open();
        new MVBlockStore(DIGEST, written); // the maps, as a member creates them
        written.close();
        written = new MVStore.Builder().fileName(file.getPath()).open();
        written.setAutoCommitDelay(0);
        var other = new AtomicReference<Runnable>();
        var failure = new AtomicReference<Throwable>();
        written.openMap("CERTIFICATIONS", new Watched.Builder<ULong, byte[]>(() -> {
            var meanwhile = other.getAndSet(null);
            if (meanwhile == null) {
                return;
            }
            var thread = Thread.ofPlatform().start(() -> {
                try {
                    meanwhile.run();
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
            try {
                assertTrue(thread.join(Duration.ofSeconds(10)), "the other thread is held up");
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }).keyType(new HeightType()));
        var writing = new MVBlockStore(DIGEST, written);
        writing.put(genesis);
        other.set(() -> failing.accept(writing));
        writing.put(block);
        written.close();

        assertNotNull(failure.get(), "the other thread did not fail");
        var opened = new MVStore.Builder().fileName(file.getPath()).open();
        try {
            var found = new MVBlockStore(DIGEST, opened);
            assertTrue(new StoredChain(found, executor, new CheckpointManagerImpl(found, params), chain, DIGEST,
                                       DIGEST.getOrigin()).restore());
            assertEquals(block.hash, chain.getHead().hash);
            assertEquals(block.certifiedBlock, found.getCertifiedBlock(block.height()));
        } finally {
            opened.close();
        }
    }

    /** Start a member from a copy of the file, while the put of the block is under way */
    private void startFrom(File file, HashedCertifiedBlock putting) throws Exception {
        var copy = new File(directory, "copy");
        Files.copy(file.toPath(), copy.toPath(), StandardCopyOption.REPLACE_EXISTING);
        var opened = new MVStore.Builder().fileName(copy.getPath()).open();
        try {
            var found = new MVBlockStore(DIGEST, opened);
            var state = new BlockChainStateHolder(DIGEST, 10);
            var restored = new StoredChain(found, new Executor(), new CheckpointManagerImpl(found, params), state, DIGEST,
                                           DIGEST.getOrigin()).restore();
            var height = putting.height().longValue();
            if (restored) {
                var last = state.getHead().height().longValue();
                assertTrue(last == height || last == height - 1, "restored to: " + last);
                var view = state.getView().height();
                assertTrue(found.viewChainFrom(view, ULong.valueOf(0)).hasNext(), "no view chain from: " + view);
                found.validateViewChain(view);
            } else {
                assertEquals(0, height, "nothing restored");
            }
            // as a member that joins asks for it
            found.fetchViewChain(new BloomFilter.ULongBloomFilter(0, 1, 0.1), Blocks.newBuilder(), 100, putting.height(),
                                 ULong.valueOf(0));
        } finally {
            opened.closeImmediately();
        }
    }

    private TransactionExecutor.Executed toBeBuiltAgain(HashedCertifiedBlock block) {
        return new TransactionExecutor.Executed(block.height(), block.hash, StoredChain.REBUILD);
    }

    private Transaction transaction(int content) {
        return Transaction.newBuilder().setContent(ByteString.copyFromUtf8("transaction: " + content)).build();
    }

    /** A map after each write of which something happens */
    private static class Watched<K, V> extends MVMap<K, V> {
        private final Runnable written;

        private Watched(Map<String, Object> config, DataType<K> keys, DataType<V> values, Runnable written) {
            super(config, keys, values);
            this.written = written;
        }

        @Override
        public V put(K key, V value) {
            var previous = super.put(key, value);
            written.run();
            return previous;
        }

        private static class Builder<K, V> extends MVMap.BasicBuilder<MVMap<K, V>, K, V> {
            private final Runnable written;

            private Builder(Runnable written) {
                this.written = written;
            }

            @Override
            protected MVMap<K, V> create(Map<String, Object> config) {
                return new Watched<>(config, getKeyType(), getValueType(), written);
            }
        }
    }

    private static class Executor implements TransactionExecutor {
        private final List<String> log = new ArrayList<>();
        private       Executed     executed;

        @Override
        public void beginBlock(ULong height, Digest hash) {
            log.add("begin " + height);
        }

        @Override
        public void endBlock(ULong height, Digest hash) {
            log.add("end " + height);
        }

        @Override
        public void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete) {
            log.add("execute " + index);
        }

        @Override
        public void genesis(Digest hash, List<Transaction> initialization) {
            log.add("genesis");
        }

        @Override
        public Executed lastExecuted() {
            return executed;
        }
    }
}
