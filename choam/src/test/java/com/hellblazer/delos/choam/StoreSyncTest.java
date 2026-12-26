/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.MvStoreBuilder;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.h2.mvstore.MVStore;
import org.h2.store.fs.FileBaseDefault;
import org.h2.store.fs.FilePath;
import org.h2.store.fs.FilePathWrapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a member writes elsewhere must not outlast the blocks that it rests on when the power fails.
 *
 * @author hal.hildebrand
 */
public class StoreSyncTest {
    private static volatile Runnable onSync = () -> {
    };

    private CHOAM           choam;
    @TempDir
    private Path            directory;
    private ExecutorService executor;
    private Router          router;

    @BeforeEach
    public void before() throws Exception {
        FilePath.register(new Watched());
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var members = IntStream.range(0, 4)
                               .mapToObj(_ -> (Member) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                               .toList();
        var member = (SigningMember) members.getFirst();
        router = new LocalServer("sync", member).router(ServerConnectionCache.newBuilder(), executor);
        var origin = DigestAlgorithm.DEFAULT.getOrigin();
        var params = Parameters.newBuilder()
                               .setGossipDuration(Duration.ofMillis(25))
                               .setMvBuilder(new WatchedStore().setFileName(directory.resolve("blocks").toFile()));
        params.setFounding(Founding.of(members, params.settings(_ -> List.of()), origin));
        choam = new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                        .setMember(member)
                                                        .setCommunications(router)
                                                        .setProcessor((_, _, _, _) -> {
                                                        })
                                                        .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                        .setContext(
                                                        new StaticContext<>(origin, members, (short) 4, 3, 0.99999, 0.2, 4))
                                                        .build()));
    }

    @AfterEach
    public void after() {
        onSync = () -> {
        };
        choam.stop();
        router.close(Duration.ZERO);
        executor.shutdown();
    }

    /** The key file is synced as it is written */
    @Test
    public void theBlocksAreSyncedBeforeTheNextKeyIsKept() throws Exception {
        var keys = directory.resolve("blocks.consensus").resolve("keys");
        var before = Files.readAllBytes(keys);
        var kept = new ConcurrentLinkedQueue<byte[]>();
        onSync = () -> {
            try {
                kept.add(Files.readAllBytes(keys));
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        };
        choam.rotateViewKeys();

        assertFalse(Arrays.equals(before, Files.readAllBytes(keys)));
        assertFalse(kept.isEmpty(), "the blocks were not synced");
        assertArrayEquals(before, kept.peek());
    }

    /** The state is synced and marked once this has stopped */
    @Test
    public void theBlocksAreSyncedAsTheMemberStops() {
        router.start();
        choam.start();
        var synced = new AtomicBoolean();
        onSync = () -> synced.set(true);
        choam.stop();
        assertTrue(synced.get());
    }

    private static class WatchedStore extends MvStoreBuilder {
        @Override
        public MVStore build() {
            return new MVStore.Builder().fileName("watched:" + getFileName().getAbsolutePath()).open();
        }
    }

    public static class Watched extends FilePathWrapper {
        @Override
        public String getScheme() {
            return "watched";
        }

        @Override
        public FileChannel open(String mode) throws IOException {
            return new WatchedFile(super.open(mode));
        }
    }

    private static class WatchedFile extends FileBaseDefault {
        private final FileChannel file;

        private WatchedFile(FileChannel file) {
            this.file = file;
        }

        @Override
        public void force(boolean metaData) throws IOException {
            file.force(metaData);
            onSync.run();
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
    }
}
