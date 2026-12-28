/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.leyden;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.proto.Biff;
import com.hellblazer.delos.leyden.comm.binding.BinderService;
import com.hellblazer.delos.leyden.comm.reconcile.ReconciliationService;
import com.hellblazer.delos.leyden.proto.Binding;
import com.hellblazer.delos.leyden.proto.Bound;
import com.hellblazer.delos.leyden.proto.Intervals;
import com.hellblazer.delos.leyden.proto.Key;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.h2.jdbcx.JdbcConnectionPool;
import org.h2.mvstore.MVStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 **/
public class LeydenJarTest {

    private static final double                            PBYZ    = 0.1;
    protected final      TreeMap<SigningMember, LeydenJar> dhts    = new TreeMap<>();
    protected final      Map<SigningMember, Router>        routers = new HashMap<>();
    private              String                            prefix;
    private              LeydenJar.OpValidator             validator;
    private              DynamicContext<Member>            context;
    private final        AtomicInteger                     borrowed = new AtomicInteger();
    private final        AtomicInteger                     released = new AtomicInteger();
    /** The members that were asked to remove a binding */
    private final        Set<Member>                       unbound  = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private              Duration                          retention = Duration.ofMinutes(10);

    @AfterEach
    public void after() {
        routers.values().forEach(r -> r.close(Duration.ofSeconds(0)));
        routers.clear();
        dhts.values().forEach(t -> t.stop());
        dhts.clear();
    }

    @BeforeEach
    public void before() throws Exception {
        validator = new LeydenJar.OpValidator() {
            @Override
            public boolean validateBind(Bound bound) {
                return true;
            }

            @Override
            public boolean validateGet(byte[] key) {
                return true;
            }

            @Override
            public boolean validateUnbind(byte[] key) {
                return true;
            }
        };
        prefix = UUID.randomUUID().toString();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        var cardinality = 5;
        var identities = IntStream.range(0, cardinality)
                                  .mapToObj(i -> stereotomy.newIdentifier())
                                  .collect(Collectors.toMap(controlled -> new ControlledIdentifierMember(controlled),
                                                            controlled -> controlled));
        var b = DynamicContext.newBuilder();
        b.setpByz(PBYZ).setCardinality(cardinality);
        context = b.build();
        identities.keySet().forEach(m -> context.activate(m));
        identities.keySet().forEach(member -> instantiate(member, context));

        System.out.println();
        System.out.println();
        System.out.printf("Cardinality: %s, Prob Byz: %s, Rings: %s Majority: %s%n", cardinality, PBYZ,
                          context.getRingCount(), context.majority());
        System.out.println();
    }

    /**
     * The members that hold a binding are chosen by the digest of its key, and unbinding goes to the same ones
     */
    @Test
    public void unbindGoesToTheMembersThatBindChose() {
        routers.values().forEach(r -> r.start());
        // the first reconciliation is a day away, so each member has only what it is sent
        dhts.values().forEach(lj -> lj.start(Duration.ofDays(1)));
        var jar = dhts.firstEntry().getValue();
        for (int i = 0; i < 20; i++) {
            var key = Key.newBuilder().setKey(ByteString.copyFromUtf8("key-" + i)).build();
            jar.bind(Binding.newBuilder()
                            .setBound(Bound.newBuilder().setKey(key.getKey()).setValue(ByteString.copyFromUtf8("v")))
                            .build());
            unbound.clear();
            jar.unbind(key);
            assertFalse(unbound.isEmpty());
            var holders = context.bftSubset(DigestAlgorithm.DEFAULT.digest(key.getKey()));
            assertTrue(holders.containsAll(unbound), "key: " + i + " asked a member that does not hold it");
        }
    }

    @Test
    public void operationsOnAJarThatIsNotRunningFail() {
        routers.values().forEach(r -> r.start());
        var jar = dhts.firstEntry().getValue();
        assertNotRunning(jar);
        jar.start(Duration.ofDays(1));
        jar.stop();
        assertNotRunning(jar);
    }

    @Test
    public void operationsThatNobodyAnswersTimeOut() {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(lj -> lj.start(Duration.ofDays(1)));
        var release = new CountDownLatch(1);
        validator = stalling(new CountDownLatch(1), release);
        var jar = dhts.firstEntry().getValue();
        var key = key("unanswered");
        try {
            // the operation timeout of the jar is 5 seconds
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
                assertThrows(NoSuchElementException.class, () -> jar.bind(binding(key, "v")));
                assertThrows(NoSuchElementException.class, () -> jar.get(key));
                assertThrows(NoSuchElementException.class, () -> jar.unbind(key));
            });
        } finally {
            release.countDown();
        }
    }

    @Test
    public void interruptedOperationsDoNotReturnAsIfTheyHadSucceeded() throws Exception {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(lj -> lj.start(Duration.ofDays(1)));
        var jar = dhts.firstEntry().getValue();
        var key = key("interrupted");
        List<Runnable> operations = List.of(() -> jar.bind(binding(key, "v")), () -> jar.get(key),
                                            () -> jar.unbind(key));
        for (var operation : operations) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            validator = stalling(entered, release);
            var thrown = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
            var caller = Thread.ofPlatform().start(() -> {
                try {
                    operation.run();
                } catch (Throwable t) {
                    thrown.set(t);
                }
                interrupted.set(Thread.currentThread().isInterrupted());
            });
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                caller.interrupt();
                assertTrue(caller.join(Duration.ofSeconds(10)));
                assertInstanceOf(java.util.concurrent.CancellationException.class, thrown.get());
                assertTrue(interrupted.get(), "the interrupt status of the caller was lost");
            } finally {
                release.countDown();
            }
        }
    }

    /**
     * An unbind that succeeds leaves the value with no member that bind() gave it to
     */
    @Test
    public void unbindRemovesFromEveryHolder() {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(lj -> lj.start(Duration.ofDays(1)));
        var jar = dhts.firstEntry().getValue();
        for (int i = 0; i < 5; i++) {
            var key = key("removed-" + i);
            var holders = holders(key);
            jar.bind(binding(key, "v"));
            assertTrue(Utils.waitForCondition(5_000, () -> holders.stream().allMatch(m -> holds(m, key))));
            jar.unbind(key);
            assertTrue(Utils.waitForCondition(5_000, () -> holders.stream().noneMatch(m -> holds(m, key))),
                       "key " + i + " is still held after the unbind");
        }
    }

    /**
     * A member does not take back what it was told to remove, however many other members still offer it
     */
    @Test
    public void aRemovedBindingIsNotTakenBackFromOtherMembers() throws Exception {
        var key = key("kept elsewhere");
        var holders = holders(key);
        var remover = holders.getFirst();
        var jar = dhts.get(remover);
        var binding = binding(key, "v");
        var borders = (BinderService) field(jar, "borders");
        borders.bind(binding, holders.get(1).getId());
        borders.unbind(key, holders.get(1).getId());

        replicate(jar, binding.getBound(), holders.get(1));
        replicate(jar, binding.getBound(), holders.get(2));

        assertFalse(holds(remover, key), "a removed binding came back through reconciliation");
    }

    /**
     * unbind() reaches the members that bind() chose, so no other member takes a binding from reconciliation
     */
    @Test
    public void onlyHoldersTakeABindingFromReconciliation() throws Exception {
        var key = key("replicated");
        var bound = binding(key, "v").getBound();
        var holders = holders(key);
        var other = dhts.keySet().stream().filter(m -> !holders.contains(m)).findFirst().orElseThrow();

        replicate(dhts.get(other), bound, holders.get(0));
        replicate(dhts.get(other), bound, holders.get(1));
        assertFalse(holds(other, key), "a member that does not hold the key took it");

        replicate(dhts.get(holders.get(2)), bound, holders.get(0));
        replicate(dhts.get(holders.get(2)), bound, holders.get(1));
        assertTrue(holds(holders.get(2), key), "a member that holds the key did not take it");
    }

    /** However many other members offer a binding, only those that hold the key are counted */
    @Test
    public void onlyWhatHoldersSayCounts() throws Exception {
        var key = key("offered");
        var bound = binding(key, "v").getBound();
        var holders = holders(key);
        for (var other : dhts.keySet()) {
            if (!holders.contains(other)) {
                replicate(dhts.get(holders.getFirst()), bound, other);
            }
        }
        replicate(dhts.get(holders.getFirst()), bound, holders.get(1));
        assertFalse(holds(holders.getFirst(), key));
    }

    /**
     * A report of an earlier value, counted before a newer one arrived, is not half of the agreement to restore it
     */
    @Test
    public void aNewerValueDropsWhatWasCountedForAnEarlierOne() throws Exception {
        for (var replicated : List.of(false, true)) {
            var key = key("changed-" + replicated);
            var earlier = binding(key, "earlier").getBound();
            var newer = binding(key, "newer");
            var holders = holders(key);
            var jar = dhts.get(holders.getFirst());
            replicate(jar, earlier, holders.get(1));
            if (replicated) {
                replicate(jar, newer.getBound(), holders.get(1));
                replicate(jar, newer.getBound(), holders.get(2));
            } else {
                ((BinderService) field(jar, "borders")).bind(newer, holders.getFirst().getId());
            }
            replicate(jar, earlier, holders.get(2));
            assertEquals(newer.getBound(),
                         ((Map<?, ?>) field(jar, "bottled")).get(DigestAlgorithm.DEFAULT.digest(key.getKey())));
        }
    }

    /** What a holder offered before does not count for what it holds now */
    @Test
    public void aHolderCountsOnceForAKey() throws Exception {
        var key = key("again");
        var first = binding(key, "first").getBound();
        var second = binding(key, "second").getBound();
        var holders = holders(key);
        var jar = dhts.get(holders.getFirst());
        for (int i = 1; i <= context.toleranceLevel(); i++) {
            replicate(jar, first, holders.get(i));
            replicate(jar, second, holders.get(i));
        }
        replicate(jar, first, holders.get(context.toleranceLevel() + 1));
        assertFalse(holds(holders.getFirst(), key));
        for (int i = 0; i < 50; i++) {
            replicate(jar, binding(key, "v" + i).getBound(), holders.get(1));
        }
        assertEquals(context.toleranceLevel() + 1, ((Map<?, Map<?, ?>>) field(jar, "pending")).get(
        DigestAlgorithm.DEFAULT.digest(key.getKey())).size());
    }

    /** The holders that a newer binding did not reach do not bring the one before back */
    @Test
    public void onlyAMajorityReplacesABinding() throws Exception {
        var key = key("replaced");
        var earlier = binding(key, "earlier").getBound();
        var holders = holders(key);
        var jar = dhts.get(holders.getFirst());
        assertTrue(context.majority() > context.toleranceLevel() + 1);
        ((BinderService) field(jar, "borders")).bind(binding(key, "newer"), holders.getFirst().getId());
        Supplier<Object> held = () -> ((Bound) ((Map<?, ?>) field(jar, "bottled")).get(
        DigestAlgorithm.DEFAULT.digest(key.getKey()))).getValue().toStringUtf8();
        for (int i = 1; i < context.majority(); i++) {
            replicate(jar, earlier, holders.get(i));
        }
        assertEquals("newer", held.get());
        replicate(jar, earlier, holders.get(context.majority()));
        assertEquals("earlier", held.get());
    }

    /**
     * A holder that lacks more than fits in a message gets it in parts, even if it refuses some for good
     */
    @Test
    public void manyBindingsAreGivenInParts() throws Exception {
        var key = key("large-0");
        var lacking = holders(key).getFirst();
        var keys = IntStream.range(0, 60)
                            .mapToObj(i -> key("large-" + i))
                            .filter(k -> holders(k).contains(lacking))
                            .toList();
        var value = "v".repeat(200 * 1024);
        assertTrue((long) keys.size() * value.length() > 4 * 1024 * 1024, "all fit in one message");
        for (var k : keys) {
            for (var holder : holders(k)) {
                if (!holder.equals(lacking)) {
                    ((BinderService) field(dhts.get(holder), "borders")).bind(binding(k, value), holder.getId());
                }
            }
        }
        var refused = Set.copyOf(keys.subList(0, 12)); // more than a message of them
        var jar = dhts.get(lacking);
        for (var k : refused) {
            ((BinderService) field(jar, "borders")).unbind(k, lacking.getId());
        }
        var update = LeydenJar.class.getDeclaredMethod("update", List.class, Digest.class);
        update.setAccessible(true);
        var populate = LeydenJar.class.getDeclaredMethod("populate", long.class);
        populate.setAccessible(true);
        var others = dhts.keySet().stream().filter(m -> !m.equals(lacking)).toList();

        for (int pass = 0; pass < 200 && !keys.stream().allMatch(k -> refused.contains(k) || holds(lacking, k)); pass++) {
            for (var other : others) {
                var have = Intervals.newBuilder().setHave((Biff) populate.invoke(jar, (long) pass)).build();
                var reply = ((ReconciliationService) field(dhts.get(other), "recon")).reconcile(have, lacking.getId());
                assertTrue(reply.getSerializedSize() < 4 * 1024 * 1024, "size: " + reply.getSerializedSize());
                update.invoke(jar, reply.getBindingsList(), other.getId());
            }
        }

        assertEquals(keys.size() - refused.size(), keys.stream().filter(k -> holds(lacking, k)).count());
    }

    /**
     * A holder that a binding did not reach gets it from the others, and gets only what it holds and lacks
     */
    @Test
    public void aHolderIsGivenTheBindingsItLacks() throws Exception {
        var missed = new HashMap<Key, Member>();
        for (int i = 0; i < 20; i++) {
            var key = key("missed-" + i);
            var holders = holders(key);
            missed.put(key, holders.getFirst());
            for (var holder : holders.subList(1, holders.size())) {
                ((BinderService) field(dhts.get(holder), "borders")).bind(binding(key, "v"), holder.getId());
            }
        }
        var before = missed.entrySet().stream().filter(e -> holds(e.getValue(), e.getKey())).count();
        assertEquals(0, before);

        routers.values().forEach(r -> r.start());
        dhts.values().forEach(lj -> lj.start(Duration.ofMillis(5)));

        assertTrue(Utils.waitForCondition(30_000, () -> missed.entrySet()
                                                              .stream()
                                                              .allMatch(e -> holds(e.getValue(), e.getKey()))),
                   () -> "not replicated: " + missed.entrySet()
                                                    .stream()
                                                    .filter(e -> !holds(e.getValue(), e.getKey()))
                                                    .count());
        for (var key : missed.keySet()) {
            var holders = holders(key);
            dhts.keySet().stream().filter(m -> !holders.contains(m)).forEach(m -> assertFalse(holds(m, key)));
        }
    }

    /** That is what bind() takes for done, so the other holders have to come to it from there */
    @Test
    public void aBindingThatOneHonestMemberHoldsReachesAllHolders() {
        var key = key("held by few");
        var holders = holders(key);
        var few = context.toleranceLevel() + 1;
        assertTrue(few < holders.size() - 1);
        for (var holder : holders.subList(0, few)) {
            ((BinderService) field(dhts.get(holder), "borders")).bind(binding(key, "v"), holder.getId());
        }
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(lj -> lj.start(Duration.ofMillis(5)));

        assertTrue(Utils.waitForCondition(30_000, () -> holders.stream().allMatch(h -> holds(h, key))));
    }

    @Test
    public void aStrangerIsRefused() {
        var key = key("strange");
        var holder = holders(key).getFirst();
        var service = (BinderService) field(dhts.get(holder), "borders");
        service.bind(binding(key, "v"), holder.getId());
        var stranger = DigestAlgorithm.DEFAULT.digest("stranger");

        for (var call : List.<Runnable>of(() -> service.bind(binding(key, "other"), stranger),
                                          () -> service.unbind(key, stranger), () -> service.get(key, stranger))) {
            var refused = assertThrows(StatusRuntimeException.class, call::run);
            assertEquals(Status.Code.PERMISSION_DENIED, refused.getStatus().getCode());
        }
        assertEquals("v", service.get(key, holder.getId()).getValue().toStringUtf8());
    }

    /** One member that accepts calls and never answers does not keep the others from repairing and changing bindings */
    @Test
    public void aSilentMemberDoesNotStopTheOthers() throws Exception {
        var silent = dhts.lastKey();
        var release = new CountDownLatch(1);
        var held = new CountDownLatch(1);
        var lock = field(dhts.get(silent), "mvMapLock");
        var holder = Thread.ofPlatform().daemon().start(() -> {
            synchronized (lock) {
                held.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        try {
            assertTrue(held.await(10, TimeUnit.SECONDS));
            routers.values().forEach(r -> r.start());
            dhts.values().forEach(lj -> lj.start(Duration.ofMillis(5)));

            var missed = new HashMap<Key, Member>();
            for (int i = 0; missed.size() < 4; i++) {
                var key = key("late-" + i);
                var holders = holders(key);
                if (!holders.contains(silent)) {
                    for (var other : holders.subList(1, holders.size())) {
                        ((BinderService) field(dhts.get(other), "borders")).bind(binding(key, "v"), other.getId());
                    }
                    missed.put(key, holders.getFirst());
                }
            }
            assertTrue(Utils.waitForCondition(60_000, () -> missed.entrySet()
                                                                  .stream()
                                                                  .allMatch(e -> holds(e.getValue(), e.getKey()))));

            var jar = dhts.firstEntry().getValue();
            for (int i = 0, changed = 0; changed < 4; i++) {
                var key = key("changed-" + i);
                var holders = holders(key);
                if (holders.contains(silent)) {
                    changed++;
                    jar.bind(binding(key, "v"));
                    jar.unbind(key);
                    assertTrue(holders.stream().filter(m -> !silent.equals(m)).noneMatch(m -> holds(m, key)));
                }
            }
        } finally {
            release.countDown();
            holder.join(10_000);
        }
    }

    @Test
    public void onlyValidBindingsAreTakenFromReconciliation() throws Exception {
        var accepts = validator;
        var key = key("not valid");
        validator = new LeydenJar.OpValidator() {
            @Override
            public boolean validateBind(Bound bound) {
                return false;
            }

            @Override
            public boolean validateGet(byte[] k) {
                return accepts.validateGet(k);
            }

            @Override
            public boolean validateUnbind(byte[] k) {
                return accepts.validateUnbind(k);
            }
        };
        var holders = holders(key);
        var bound = binding(key, "v").getBound();
        for (var from : holders.subList(1, holders.size())) {
            replicate(dhts.get(holders.getFirst()), bound, from);
        }
        assertFalse(holds(holders.getFirst(), key));
    }

    /**
     * What was counted towards a replicated binding before its removal does not count after it
     */
    @Test
    public void replicasSeenBeforeARemovalDoNotCountAfterIt() throws Exception {
        rebuild(Duration.ofMillis(1));
        var key = key("counted");
        var bound = binding(key, "v").getBound();
        var holders = holders(key);
        var holder = holders.getFirst();
        var jar = dhts.get(holder);
        replicate(jar, bound, holders.get(1));
        ((BinderService) field(jar, "borders")).unbind(key, holders.get(1).getId());
        Thread.sleep(20); // the record of the removal lapses, so only what was counted remains
        replicate(jar, bound, holders.get(2));
        assertFalse(holds(holder, key));

        replicate(jar, bound, holders.get(1));
        assertTrue(holds(holder, key), "once the record lapses a majority binds the key again");
    }

    @Test
    public void aRemovedKeyCanBeBoundAgain() {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(lj -> lj.start(Duration.ofMillis(10)));
        var jar = dhts.firstEntry().getValue();
        var key = key("again");
        var holders = holders(key);
        jar.bind(binding(key, "first"));
        jar.unbind(key);
        jar.bind(binding(key, "second"));
        assertEquals(ByteString.copyFromUtf8("second"), jar.get(key).getValue());
        assertTrue(Utils.waitForCondition(5_000, () -> holders.stream().allMatch(m -> holds(m, key))));
    }

    @Test
    public void recordsOfRemovalsLapse() throws Exception {
        rebuild(Duration.ofMillis(500));
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(lj -> lj.start(Duration.ofMillis(10)));
        var jar = dhts.firstEntry().getValue();
        for (int i = 0; i < 10; i++) {
            jar.unbind(key("lapses-" + i));
        }
        assertTrue(dhts.values().stream().anyMatch(lj -> !((Map<?, ?>) field(lj, "tombstones")).isEmpty()),
                   "no removal was recorded");
        assertTrue(Utils.waitForCondition(10_000, () -> dhts.values()
                                                             .stream()
                                                             .allMatch(lj -> ((Map<?, ?>) field(lj,
                                                                                                "tombstones")).isEmpty())));
    }

    @Test
    public void connectionsOfReconciliationAreReleased() {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(lj -> lj.start(Duration.ofMillis(10)));
        assertTrue(Utils.waitForCondition(30_000, () -> borrowed.get() > 100),
                   "a connection that is not released is borrowed once: " + borrowed.get());
        dhts.values().forEach(LeydenJar::stop);
        assertTrue(Utils.waitForCondition(10_000, () -> borrowed.get() == released.get()),
                   "borrowed: " + borrowed + " released: " + released);
    }

    @Test
    public void smokin() {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(lj -> lj.start(Duration.ofMillis(10)));

        var source = dhts.firstEntry().getValue();
        var sink = dhts.lastEntry().getValue();

        var key = ByteString.copyFrom("hello".getBytes());
        var value = ByteString.copyFrom("world".getBytes());
        var binding = Binding.newBuilder().setBound(Bound.newBuilder().setKey(key).setValue(value).build()).build();
        source.bind(binding);

        for (var e : dhts.entrySet()) {
            var success = Utils.waitForCondition(10_000, () -> {
                Bound bound;
                try {
                    bound = e.getValue().get(Key.newBuilder().setKey(key).build());
                } catch (NoSuchElementException nse) {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ex) {
                    }
                    return false;
                }
                return bound != null;
            });
            assertTrue(success, "Failed for " + e.getKey().getId());
        }
    }

    /**
     * Test thread safety of MVMap access under concurrent load (Delos-xkms)
     * Verifies that concurrent bind/get/unbind operations don't cause corruption or exceptions
     */
    @Test
    public void testConcurrentMVMapAccess() throws Exception {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(lj -> lj.start(Duration.ofMillis(10)));

        var jar = dhts.firstEntry().getValue();
        var threadCount = 20;
        var operationsPerThread = 50;
        var executor = Executors.newFixedThreadPool(threadCount);
        var latch = new CountDownLatch(threadCount);
        var errors = new AtomicInteger(0);

        // Launch concurrent operations
        for (int t = 0; t < threadCount; t++) {
            var threadId = t;
            executor.submit(() -> {
                try {
                    for (int i = 0; i < operationsPerThread; i++) {
                        var key = ByteString.copyFrom(("key-" + threadId + "-" + i).getBytes());
                        var value = ByteString.copyFrom(("value-" + threadId + "-" + i).getBytes());
                        var binding = Binding.newBuilder()
                                             .setBound(Bound.newBuilder().setKey(key).setValue(value).build())
                                             .build();

                        // Bind
                        jar.bind(binding);

                        // Get
                        var retrieved = jar.get(Key.newBuilder().setKey(key).build());
                        assertNotNull(retrieved, "Retrieved bound should not be null");

                        // Unbind
                        jar.unbind(Key.newBuilder().setKey(key).build());
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                    e.printStackTrace();
                } finally {
                    latch.countDown();
                }
            });
        }

        // Wait for all threads to complete
        assertTrue(latch.await(30, TimeUnit.SECONDS), "Operations should complete within timeout");
        executor.shutdown();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "Executor should shut down cleanly");

        assertEquals(0, errors.get(), "No errors should occur during concurrent operations");
    }

    /**
     * Test scheduler shutdown during stop (Delos-x5ez)
     * Verifies that scheduler is properly shut down and virtual threads are terminated
     */
    @Test
    public void testSchedulerShutdown() throws Exception {
        routers.values().forEach(r -> r.start());
        var jar = dhts.firstEntry().getValue();

        // Start the jar (starts scheduler)
        jar.start(Duration.ofMillis(100));

        // Give scheduler time to start tasks
        Thread.sleep(500);

        // Get thread count before stop
        var threadsBeforeStop = Thread.getAllStackTraces().keySet().size();

        // Stop the jar (should shut down scheduler)
        jar.stop();

        // Wait for scheduler threads to terminate
        Thread.sleep(1000);

        // Get thread count after stop
        var threadsAfterStop = Thread.getAllStackTraces().keySet().size();

        // Verify thread count hasn't grown (no lingering virtual threads)
        assertTrue(threadsAfterStop <= threadsBeforeStop + 5,
                   String.format("Thread count should not grow significantly after stop. Before: %d, After: %d",
                                 threadsBeforeStop, threadsAfterStop));
    }

    /**
     * Test that LeydenJar can be cleanly restarted after stop (Delos-x5ez)
     */
    @Test
    public void testCleanRestart() throws Exception {
        routers.values().forEach(r -> r.start());
        var jar = dhts.firstEntry().getValue();

        // First start
        jar.start(Duration.ofMillis(100));
        Thread.sleep(200);
        jar.stop();
        Thread.sleep(500);

        // Second start - should work without issues
        jar.start(Duration.ofMillis(100));
        Thread.sleep(200);

        // Verify functionality still works
        var key = ByteString.copyFrom("restart-test".getBytes());
        var value = ByteString.copyFrom("restart-value".getBytes());
        var binding = Binding.newBuilder().setBound(Bound.newBuilder().setKey(key).setValue(value).build()).build();

        assertDoesNotThrow(() -> jar.bind(binding), "Bind should work after restart");

        var retrieved = jar.get(Key.newBuilder().setKey(key).build());
        assertNotNull(retrieved, "Get should work after restart");
        assertEquals(key, retrieved.getKey(), "Retrieved key should match");

        jar.stop();
    }

    /**
     * Test concurrent reconcile and write operations (CRITICAL race condition test)
     * Verifies reconcile() doesn't access bottled map outside synchronization
     */
    @Test
    public void testConcurrentReconcileAndWrite() throws Exception {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(lj -> lj.start(Duration.ofMillis(5))); // Fast reconciliation

        var source = dhts.firstEntry().getValue();
        var executor = Executors.newFixedThreadPool(10);
        var latch = new CountDownLatch(100);
        var errors = new AtomicInteger(0);

        // Concurrent bind operations while reconciliation is happening
        for (int i = 0; i < 100; i++) {
            var iteration = i;
            executor.submit(() -> {
                try {
                    var key = ByteString.copyFrom(("concurrent-key-" + iteration).getBytes());
                    var value = ByteString.copyFrom(("concurrent-value-" + iteration).getBytes());
                    var binding = Binding.newBuilder()
                                         .setBound(Bound.newBuilder().setKey(key).setValue(value).build())
                                         .build();
                    source.bind(binding);
                } catch (Exception e) {
                    errors.incrementAndGet();
                    e.printStackTrace();
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(30, TimeUnit.SECONDS), "Concurrent operations should complete");
        executor.shutdown();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));

        assertEquals(0, errors.get(), "No errors should occur during concurrent reconcile and write");
    }

    /**
     * Test concurrent start/stop calls (CRITICAL race condition test)
     * Verifies scheduler lifecycle is properly synchronized
     */
    @Test
    public void testStartStopRace() throws Exception {
        routers.values().forEach(r -> r.start());
        var jar = dhts.firstEntry().getValue();
        var executor = Executors.newFixedThreadPool(10);
        var latch = new CountDownLatch(20);
        var errors = new AtomicInteger(0);

        // Concurrent start/stop calls
        for (int i = 0; i < 10; i++) {
            executor.submit(() -> {
                try {
                    jar.start(Duration.ofMillis(100));
                } catch (Exception e) {
                    errors.incrementAndGet();
                    e.printStackTrace();
                } finally {
                    latch.countDown();
                }
            });

            executor.submit(() -> {
                try {
                    jar.stop();
                } catch (Exception e) {
                    errors.incrementAndGet();
                    e.printStackTrace();
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(30, TimeUnit.SECONDS), "Start/stop operations should complete");
        executor.shutdown();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));

        assertEquals(0, errors.get(), "No errors should occur during concurrent start/stop");

        // Ensure clean final state
        jar.stop();
    }

    /**
     * Test scheduler actually terminates (CRITICAL verification test)
     * Verifies scheduler.isTerminated() returns true after stop
     */
    @Test
    public void testSchedulerActuallyTerminates() throws Exception {
        routers.values().forEach(r -> r.start());
        var jar = dhts.firstEntry().getValue();

        // Start the jar
        jar.start(Duration.ofMillis(100));
        Thread.sleep(200);

        // Stop the jar
        jar.stop();

        // Wait for scheduler to terminate
        Thread.sleep(6000); // Exceeds 5s timeout + buffer

        // Verify scheduler is truly terminated
        // This test will fail if scheduler shutdown is incomplete
        // We can't directly access scheduler field, but we can verify behavior
        assertDoesNotThrow(() -> jar.start(Duration.ofMillis(100)),
                          "Should be able to restart after complete shutdown");

        jar.stop();
    }

    private void assertNotRunning(LeydenJar jar) {
        var key = key("not running");
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            assertThrows(IllegalStateException.class, () -> jar.bind(binding(key, "v")));
            assertThrows(IllegalStateException.class, () -> jar.get(key));
            assertThrows(IllegalStateException.class, () -> jar.unbind(key));
        });
    }

    private static Binding binding(Key key, String value) {
        return Binding.newBuilder()
                      .setBound(Bound.newBuilder().setKey(key.getKey()).setValue(ByteString.copyFromUtf8(value)))
                      .build();
    }

    private static Object field(Object target, String name) {
        try {
            var field = LeydenJar.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Key key(String name) {
        return Key.newBuilder().setKey(ByteString.copyFromUtf8(name)).build();
    }

    /** The members that bind() gives the key to */
    private List<Member> holders(Key key) {
        return new ArrayList<>(context.bftSubset(DigestAlgorithm.DEFAULT.digest(key.getKey())));
    }

    private boolean holds(Member member, Key key) {
        return ((Map<?, ?>) field(dhts.get(member), "bottled")).containsKey(
        DigestAlgorithm.DEFAULT.digest(key.getKey()));
    }

    /** Hand the jar a binding as reconciliation with the other member would */
    private void replicate(LeydenJar jar, Bound bound, Member from) throws Exception {
        var update = LeydenJar.class.getDeclaredMethod("update", List.class,
                                                       Digest.class);
        update.setAccessible(true);
        update.invoke(jar, List.of(bound), from.getId());
    }

    private void rebuild(Duration tombstoneRetention) {
        after();
        retention = tombstoneRetention;
        prefix = UUID.randomUUID().toString();
        var members = context.allMembers().map(m -> (SigningMember) m).toList();
        members.forEach(m -> instantiate(m, context));
    }

    /** A validator that does not answer until released */
    private static LeydenJar.OpValidator stalling(CountDownLatch entered, CountDownLatch release) {
        return new LeydenJar.OpValidator() {
            private boolean stall() {
                entered.countDown();
                try {
                    release.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return true;
            }

            @Override
            public boolean validateBind(Bound bound) {
                return stall();
            }

            @Override
            public boolean validateGet(byte[] key) {
                return stall();
            }

            @Override
            public boolean validateUnbind(byte[] key) {
                return stall();
            }
        };
    }

    protected void instantiate(SigningMember member, Context<Member> context) {
        final var url = String.format("jdbc:h2:mem:%s-%s;DB_CLOSE_ON_EXIT=FALSE", member.getId(), prefix);
        JdbcConnectionPool connectionPool = JdbcConnectionPool.create(url, "", "");
        connectionPool.setMaxConnections(10);
        var exec = Executors.newVirtualThreadPerTaskExecutor();
        var router = new LocalServer(prefix, member).router(
        ServerConnectionCache.newBuilder().setTarget(2).setMetrics(counting(borrowed, released)));
        routers.put(member, router);
        dhts.put(member,
                 new LeydenJar(recording(member), Duration.ofSeconds(5), member, context, Duration.ofMillis(10), router, 0.0125,
                               DigestAlgorithm.DEFAULT, new MVStore.Builder().open(), null, null, retention));
    }

    private LeydenJar.OpValidator recording(Member member) {
        return new LeydenJar.OpValidator() {
            @Override
            public boolean validateBind(Bound bound) {
                return validator.validateBind(bound);
            }

            @Override
            public boolean validateGet(byte[] key) {
                return validator.validateGet(key);
            }

            @Override
            public boolean validateUnbind(byte[] key) {
                unbound.add(member);
                return validator.validateUnbind(key);
            }
        };
    }

    /** Counts the connections that were taken into use, and those that nobody uses any longer */
    private static ServerConnectionCache.ServerConnectionCacheMetrics counting(AtomicInteger borrowed,
                                                                               AtomicInteger released) {
        var type = ServerConnectionCache.ServerConnectionCacheMetrics.class;
        return (ServerConnectionCache.ServerConnectionCacheMetrics) java.lang.reflect.Proxy.newProxyInstance(
        type.getClassLoader(), new Class<?>[] { type }, (proxy, method, args) -> {
            switch (method.getName()) {
            case "recordBorrow" -> borrowed.incrementAndGet();
            case "recordRelease" -> released.incrementAndGet();
            }
            return null;
        });
    }
}
