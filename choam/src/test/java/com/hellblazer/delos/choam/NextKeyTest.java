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
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.fsm.Combine.Mercantile;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * A member that cannot get its next consensus key has only the one that it is using in the view that begins. It must not
 * offer that again for the view after, so it fails.
 *
 * @author hal.hildebrand
 */
public class NextKeyTest {
    private final CompletableFuture<Void>    failed = new CompletableFuture<>();
    private       CHOAM                      choam;
    private       ControlledIdentifierMember member;
    private       Router                     router;

    @AfterEach
    public void after() {
        router.close(Duration.ofSeconds(0));
    }

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        List<Member> members = IntStream.range(0, 4)
                                        .mapToObj(_ -> (Member) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                                        .toList();
        member = spy((ControlledIdentifierMember) members.getFirst());
        router = new LocalServer(UUID.randomUUID().toString(), member).router(ServerConnectionCache.newBuilder());
        choam = new CHOAM(Parameters.newBuilder()
                                    .setGenesisViewId(DigestAlgorithm.DEFAULT.getOrigin())
                                    .build(RuntimeParameters.newBuilder()
                                                            .setContext(new StaticContext<>(
                                                            DigestAlgorithm.DEFAULT.getOrigin(), 0.2, members, 3))
                                                            .setMember(member)
                                                            .setCommunications(router)
                                                            .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                            .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                            .setOnFailure(failed)
                                                            .build()));
    }

    @Test
    public void aKeyFollowsTheOneInUse() {
        var used = choam.viewStateHolder().getNext();
        choam.rotateViewKeys();
        assertNotSame(used, choam.viewStateHolder().getNext());
        assertFalse(failed.isDone());
    }

    @Test
    public void aKeyStoreThatThrowsFailsTheMember() {
        doThrow(new IllegalStateException("no key store")).when(member).sign(any(InputStream.class));
        assertFailsWithoutKey();
    }

    @Test
    public void aKeyThatIsNotSignedFailsTheMember() {
        doReturn(null).when(member).sign(any(InputStream.class));
        assertFailsWithoutKey();
    }

    private void assertFailsWithoutKey() {
        assertDoesNotThrow(() -> choam.rotateViewKeys());
        assertEquals(Mercantile.PROTOCOL_FAILURE, choam.getCurrentState());
        assertTrue(failed.isDone(), "whoever runs the member is not told");
    }
}
