/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal.memberships;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.proto.*;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.MockMember;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class PushTest {
    private final Digest                       id        = DigestAlgorithm.DEFAULT.getOrigin();
    private final Member                       fast      = new MockMember(id.prefix(1));
    private final Map<Member, Queue>           got       = new ConcurrentHashMap<>();
    private final ScheduledExecutorService     scheduler = Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());
    private final Member                       slow      = new MockMember(id.prefix(2));
    private final AtomicInteger                syncs     = new AtomicInteger();
    private final AtomicInteger                lacks     = new AtomicInteger();
    private       Push                         push;

    private static Missing vote(int epoch, long unit) {
        return Missing.newBuilder()
                      .setEpoch(epoch)
                      .addPrevotes(SignedPreVote.newBuilder().setVote(PreVote.newBuilder().setUnit(unit)))
                      .build();
    }

    private static Missing unit(int size) {
        return Missing.newBuilder()
                      .addUnits(PreUnit_s.newBuilder().setData(ByteString.copyFrom(new byte[size])))
                      .build();
    }

    @AfterEach
    public void after() {
        push.stop();
        scheduler.shutdownNow();
    }

    /** A member that does not answer holds up neither the others nor who tells */
    @Test
    public void slowMemberHoldsUpNoOne() throws Exception {
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        push = push((to, made) -> {
            if (to.equals(slow)) {
                calls.incrementAndGet();
                await(release);
            }
            got(to).add(made);
            return true;
        });
        for (int i = 0; i < 1_000; i++) {
            push.tell(vote(1, i));
        }
        eventually(() -> votes(fast) == 1_000);
        eventually(() -> calls.get() > 0);
        assertTrue(calls.get() <= Push.MOST_CALLS, "calls: " + calls);
        assertEquals(0, votes(slow));

        // what waited comes with the next messages, and not each in its own
        release.countDown();
        eventually(() -> votes(slow) == 1_000);
        assertTrue(calls.get() <= 2 * Push.MOST_CALLS, "calls: " + calls);
    }

    @Test
    public void oneMessageHasAllEpochs() {
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        push = push((to, made) -> {
            if (to.equals(slow) && calls.incrementAndGet() <= Push.MOST_CALLS) {
                await(release);
                return true;
            }
            got(to).add(made);
            return true;
        });
        for (int i = 0; i < Push.MOST_CALLS; i++) {
            push.tell(vote(1, i));
            var expected = i + 1;
            eventually(() -> calls.get() == expected);
        }
        List.of(vote(1, 10), vote(2, 20), vote(1, 11)).forEach(push::tell);
        release.countDown();
        eventually(() -> !got(slow).isEmpty());
        var missings = got(slow).peek().getMissingsList();
        assertEquals(List.of(1, 2), missings.stream().map(Missing::getEpoch).toList());
        assertEquals(List.of(2, 1), missings.stream().map(Missing::getPrevotesCount).toList());
    }

    /** What waits for a member that takes nothing has a bound, and what is sent fits into a message */
    @Test
    public void whatWaitsIsBounded() {
        var release = new CountDownLatch(1);
        push = push((to, made) -> {
            if (to.equals(slow)) {
                await(release);
            }
            got(to).add(made);
            return true;
        });
        for (int i = 0; i < 40; i++) {
            push.tell(unit(1024 * 1024));
        }
        release.countDown();
        eventually(() -> !got(slow).isEmpty());
        for (var made : got(slow)) {
            assertTrue(made.getSerializedSize() <= Push.MOST_BYTES + 1024, "too large: " + made.getSerializedSize());
        }
    }

    /** Gossip brings what a message that failed had, so it is not sent again. The next one is tried */
    @Test
    public void failedIsNotSentAgain() {
        var calls = new AtomicInteger();
        push = push((to, made) -> {
            if (to.equals(slow) && calls.incrementAndGet() == 1) {
                return false;
            }
            got(to).add(made);
            return true;
        });
        push.tell(vote(1, 1));
        eventually(() -> calls.get() == 1);
        assertEquals(0, lacks.get(), "as long as it takes nothing there is nothing to bring it");
        push.tell(vote(1, 2));
        eventually(() -> votes(slow) == 1);
        eventually(() -> lacks.get() == 1);
        push.tell(vote(1, 3));
        eventually(() -> votes(slow) == 2);
        push.tell(vote(1, 4));
        eventually(() -> votes(slow) == 3); // so the one before has been seen to have arrived
        assertEquals(1, lacks.get());
        assertEquals(2, got(slow).peek().getMissings(0).getPrevotes(0).getVote().getUnit());
    }

    @Test
    public void nothingLeavesBeforeTheSync() {
        var before = new AtomicInteger();
        push = push((to, made) -> {
            if (syncs.get() == 0) {
                before.incrementAndGet();
            }
            got(to).add(made);
            return true;
        });
        push.tell(vote(1, 1));
        eventually(() -> votes(fast) == 1 && votes(slow) == 1);
        assertEquals(0, before.get());
        assertTrue(syncs.get() >= 2);
    }

    @Test
    public void nothingAfterTheStop() throws Exception {
        push = push((to, made) -> got(to).add(made));
        push.stop();
        push.tell(vote(1, 1));
        Thread.sleep(100);
        assertEquals(0, votes(fast));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void eventually(BooleanSupplier condition) {
        assertTrue(Utils.waitForCondition(20_000, 5, condition::getAsBoolean));
    }

    private Queue got(Member member) {
        return got.computeIfAbsent(member, _ -> new Queue());
    }

    private Push push(Push.Sender sender) {
        return new Push(id, id, List.of(slow, fast), sender, syncs::incrementAndGet, lacks::incrementAndGet,
                        scheduler);
    }

    private int votes(Member member) {
        return got(member).stream()
                          .flatMap(u -> u.getMissingsList().stream())
                          .mapToInt(Missing::getPrevotesCount)
                          .sum();
    }

    private static class Queue extends ConcurrentLinkedQueue<Update> {
    }
}
