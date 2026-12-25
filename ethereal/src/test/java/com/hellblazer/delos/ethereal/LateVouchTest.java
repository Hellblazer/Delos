/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One of four processes is silent, so every unit needs the prevotes of the other three. One of those learns only later
 * who the source of some data is.
 */
public class LateVouchTest {
    private static final short N         = 4;
    private static final int   PREBLOCKS = 60;

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void dataVouchedForLateDoesNotHoldUpTheOthers() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var members = IntStream.range(0, N)
                               .mapToObj(_ -> new ControlledIdentifierMember(stereotomy.newIdentifier()))
                               .toList();
        var verifiers = members.stream().map(m -> (Verifier) m).toArray(Verifier[]::new);
        var builder = Config.newBuilder().setnProc(N).setNumberOfEpochs(-1).setEpochLength(12);
        var late = ByteString.copyFromUtf8("late");
        var known = new AtomicBoolean();
        var refusals = new AtomicInteger();
        var ordered = new AtomicInteger();
        var controllers = new ArrayList<Ethereal>();
        var preblocks = new ArrayList<AtomicInteger>();
        for (short i = 0; i < N - 1; i++) {
            final var pid = i;
            var made = new AtomicInteger();
            var count = new AtomicInteger();
            preblocks.add(count);
            DataSource ds = () -> {
                var k = made.getAndIncrement();
                return pid == 0 && k == 2 ? late : ByteString.copyFromUtf8("pid " + pid + " #" + k);
            };
            Predicate<ByteString> vouches = data -> {
                if (pid != 1 || known.get() || !late.equals(data)) {
                    return true;
                }
                refusals.incrementAndGet();
                return false;
            };
            controllers.add(new Ethereal(builder.setSigner((Signer) members.get(i)).setPid(pid).build(), 1024 * 1024, ds,
                                         (data, _) -> {
                                             count.incrementAndGet();
                                             ordered.addAndGet((int) data.stream().filter(late::equals).count());
                                         }, _ -> {
            }, "p" + i, verifiers, vouches));
        }
        try {
            controllers.forEach(Ethereal::start);
            for (int i = 0; refusals.get() == 0 || i < 100; i++) {
                exchange(controllers);
            }
            known.set(true);
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (preblocks.stream().anyMatch(c -> c.get() < PREBLOCKS) && System.nanoTime() < deadline) {
                exchange(controllers);
            }
            assertTrue(preblocks.stream().allMatch(c -> c.get() >= PREBLOCKS), "stopped at: " + preblocks);
            assertTrue(ordered.get() > 0, "the data vouched for late was never output");
        } finally {
            controllers.forEach(Ethereal::stop);
        }
    }

    private void exchange(ArrayList<Ethereal> controllers) throws InterruptedException {
        for (var a : controllers) {
            for (var b : controllers) {
                if (a != b) {
                    var update = b.processor().gossip(a.processor().gossip(DigestAlgorithm.DEFAULT.getOrigin()));
                    b.processor().updateFrom(a.processor().update(update));
                }
            }
        }
        Thread.sleep(1);
    }
}
