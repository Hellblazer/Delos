/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.context;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Entropy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** Members come and go while the number of rings changes */
public class ConcurrentRebalanceTest {
    private static List<SigningMember> members;

    @BeforeAll
    public static void beforeClass() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 9, 9, 9 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        members = IntStream.range(0, 52)
                           .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                           .toList();
    }

    @Test
    public void everyMemberIsOnEveryRing() throws Exception {
        for (int i = 0; i < 10; i++) {
            var context = contextOf(4);
            together(() -> context.rebalance(60), () -> members.subList(12, 52).forEach(context::activate));
            onEveryRing(context, 52);

            together(() -> context.rebalance(4), () -> members.subList(12, 52).forEach(context::remove));
            onEveryRing(context, 12);
        }
    }

    @Test
    public void aMemberRemovedAndAddedIsOnEveryRingOrNone() throws Exception {
        var context = contextOf(60);
        var member = members.get(20);
        for (int i = 0; i < 500; i++) {
            context.add(member);
            together(() -> context.remove(member), () -> context.add(member));
            onEveryRing(context, context.size());
        }
    }

    @Test
    public void readersSeeWholeRingsWhileTheirNumberChanges() throws Exception {
        var context = contextOf(60);
        var done = new AtomicBoolean();
        together(() -> {
            try {
                for (int i = 0; i < 300; i++) {
                    context.rebalance(i % 2 == 0 ? 4 : 60);
                }
            } finally {
                done.set(true);
            }
        }, () -> {
            while (!done.get()) {
                context.rings().forEach(ring -> {
                    assertEquals(12, ring.stream().count(), "on ring: " + ring.getIndex());
                    assertNotNull(ring.successor(members.getFirst()));
                });
                assertEquals(3, context.sample(3, Entropy.bitsStream(), (Digest) null).size());
            }
        });
    }

    private static DynamicContextImpl<SigningMember> contextOf(int cardinality) {
        var context = new DynamicContextImpl<SigningMember>(DigestAlgorithm.DEFAULT.getOrigin(), cardinality, 0.2, 2);
        members.subList(0, 12).forEach(context::activate);
        return context;
    }

    private static void onEveryRing(DynamicContextImpl<SigningMember> context, int count) {
        assertEquals(count, context.size());
        context.rings().forEach(ring -> assertEquals(count, ring.stream().count(), "on ring: " + ring.getIndex()));
    }

    private static void together(Runnable one, Runnable other) throws Exception {
        var barrier = new CyclicBarrier(2);
        CompletableFuture.allOf(at(barrier, one), at(barrier, other)).get(60, TimeUnit.SECONDS);
    }

    private static CompletableFuture<Void> at(CyclicBarrier barrier, Runnable action) {
        return CompletableFuture.runAsync(() -> {
            try {
                barrier.await(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            action.run();
        }, r -> Thread.ofPlatform().daemon().start(r));
    }
}
