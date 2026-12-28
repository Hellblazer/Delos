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
import com.hellblazer.delos.archipelago.RouterImpl;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The signatures on the blocks of a committee of four, and how they get to those who need them
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class BlockSignaturesTest {
    private static final int MAJORITY = 3;

    private final List<Seat>               seats = new ArrayList<>();
    private       Context<Member>          context;
    private       ExecutorService          executor;
    private       List<ServerInterceptor>  interceptors = List.of();
    private       List<SigningMember>      members;
    private       String                   prefix;
    private       ScheduledExecutorService scheduler;

    private static HashedBlock block(long height) {
        return new HashedBlock(DigestAlgorithm.DEFAULT, Block.newBuilder()
                                                             .setHeader(Header.newBuilder().setHeight(height))
                                                             .build());
    }

    private static Validations of(Validate... signatures) {
        return Validations.newBuilder().addAllValidations(List.of(signatures)).build();
    }

    private static void eventually(String what, Callable<Boolean> condition) {
        assertTrue(Utils.waitForCondition(20_000, 10, () -> {
            try {
                return condition.call();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }), what);
    }

    @AfterEach
    public void after() {
        seats.forEach(s -> {
            s.signatures.stop();
            s.router.close(Duration.ofSeconds(0));
        });
        scheduler.shutdownNow();
        executor.shutdownNow();
    }

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        members = IntStream.range(0, 4)
                           .mapToObj(i -> stereotomy.newIdentifier())
                           .map(ControlledIdentifierMember::new)
                           .map(SigningMember.class::cast)
                           .toList();
        context = new StaticContext<>(DigestAlgorithm.DEFAULT.getOrigin().prefix(2), 0.2, List.copyOf(members), 3);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        scheduler = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
        prefix = UUID.randomUUID().toString();
    }

    @Test
    public void sentToAllOnceTheBlockIsMade() {
        var all = members.stream().map(m -> seat(m, 1_000)).toList();
        var block = block(1);
        all.forEach(s -> s.make(block));
        all.forEach(s -> eventually("not all signatures at: " + s.member.getId(), () -> s.on(block).size() == 4));
        all.forEach(s -> assertEquals(0, s.unsynced.get(), "a signature left before the log was on the disk"));
    }

    @Test
    public void waitsForTheBlock() {
        var a = seat(members.get(0), 1_000);
        var b = seat(members.get(1), 1_000);
        var block = block(1);
        a.make(block);
        eventually("did not come", () -> b.signatures.waiting(block.hash).size() == 1);
        assertEquals(List.of(), b.signatures.waiting(block.hash), "given twice");
    }

    @Test
    public void onlyTheSendersOwn() {
        var a = seat(members.get(0), 1_000);
        var one = members.get(1);
        var block = block(1);
        a.make(block);

        a.signatures.certify(of(sign(members.get(2), block)), one.getId());
        assertEquals(1, a.on(block).size(), "took the signature of another member than the sender");

        a.signatures.certify(of(sign(one, block(2)).toBuilder().setHash(block.hash.toDigeste()).build()), one.getId());
        assertEquals(1, a.on(block).size(), "took a signature of another block");

        a.signatures.certify(of(sign(one, block)), DigestAlgorithm.DEFAULT.digest("a stranger"));
        assertEquals(1, a.on(block).size(), "took a signature from one without a seat");

        a.signatures.certify(of(sign(one, block)), one.getId());
        assertEquals(Set.of(members.get(0), one), a.on(block).keySet());
    }

    @Test
    public void onlySeatsAreAnswered() {
        var a = seat(members.get(0), 1_000);
        var block = block(1);
        a.make(block);
        var asked = Uncertified.newBuilder()
                               .addBlocks(Uncertified.Made.newBuilder().setHash(block.hash.toDigeste()).setHeight(1))
                               .addBlocks(Uncertified.Made.newBuilder().setHash(block.hash.toDigeste()).setHeight(2))
                               .build();
        assertEquals(0, a.signatures.lacking(asked, DigestAlgorithm.DEFAULT.digest("a stranger")).getValidationsCount());
        assertEquals(1, a.signatures.lacking(asked, members.get(1).getId()).getValidationsCount());
    }

    /** One member fills up only what is its own */
    @Test
    public void boundIsOfEachMember() {
        var a = seat(members.get(0), 30); // 10 of each of the three others
        var block = block(1);
        a.signatures.certify(of(sign(members.get(1), block)), members.get(1).getId());
        for (int i = 2; i < 100; i++) {
            a.signatures.certify(of(sign(members.get(2), block(i))), members.get(2).getId());
        }
        assertEquals(1, a.signatures.waiting(block.hash).size(), "another member's signature had to go");
        var kept = IntStream.range(2, 100).filter(i -> !a.signatures.waiting(block(i).hash).isEmpty()).toArray();
        assertArrayEquals(IntStream.range(90, 100).toArray(), kept);
    }

    /** What was lost is had from any one member that has it, also the signatures of those which are gone */
    @Test
    public void asksForWhatItLacks() {
        var b = seat(members.get(1), 1_000);
        var c = seat(members.get(2), 1_000);
        var d = seat(members.get(3), 1_000);
        var blocks = IntStream.range(1, 200).mapToObj(BlockSignaturesTest::block).toList(); // more than one request takes
        blocks.forEach(block -> List.of(b, c, d).forEach(s -> s.make(block)));
        blocks.forEach(block -> eventually("no majority", () -> b.on(block).size() == 3));
        List.of(c, d).forEach(s -> {
            s.signatures.stop();
            s.router.close(Duration.ofSeconds(0));
        });

        var a = seat(members.get(0), 1_000);
        blocks.forEach(a::made);
        a.signatures.start();
        blocks.forEach(block -> eventually("still lacks: " + block.height(), () -> a.on(block).size() >= MAJORITY));
        assertEquals(0, b.unsynced.get());
    }

    /** An answer can have the signature of the member that gives it, which may not have left it yet */
    @Test
    public void nothingIsAnsweredBeforeTheLogIsOnTheDisk() {
        var b = seat(members.get(1), 1_000);
        var block = block(1);
        b.made(block);
        members.subList(1, 4).forEach(m -> b.valid.computeIfAbsent(block.hash, _ -> new ConcurrentHashMap<>())
                                                  .put(m, sign(m, block)));
        var a = seat(members.get(0), 1_000);
        a.made(block);
        a.signatures.start();
        eventually("did not get them", () -> a.on(block).size() == 3);
        assertEquals(0, b.unsynced.get());
    }

    /** One that gives a majority for one block at a time is not asked for the next before the others were */
    @Test
    public void goesOnToTheNextMember() {
        var one = seat(members.get(1), 1_000);
        var other = seat(members.get(2), 1_000);
        var blocks = IntStream.range(1, 9).mapToObj(BlockSignaturesTest::block).toList(); // all are asked for at once
        for (var s : List.of(one, other)) {
            s.stingy = true;
            for (var block : blocks) {
                s.made(block);
                members.subList(1, 4).forEach(m -> s.valid.computeIfAbsent(block.hash, _ -> new ConcurrentHashMap<>())
                                                          .put(m, sign(m, block)));
            }
        }
        var a = seat(members.get(0), 1_000);
        blocks.forEach(a::made);
        a.signatures.start();
        blocks.forEach(block -> eventually("still lacks: " + block.height(), () -> a.on(block).size() >= MAJORITY));
        assertEquals(blocks.size(), one.syncs.get() + other.syncs.get(), "answers");
        assertTrue(Math.abs(one.syncs.get() - other.syncs.get()) <= 1,
                   "one is asked over and over: " + one.syncs + ", " + other.syncs);
    }

    /** The first to have the last block of a view leaves while its signature is on the way, and that gets lost */
    @Test
    public void whatWasOnItsWayAtTheStopIsSentOnceMore() throws Exception {
        var arrived = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        interceptors = List.of(new ServerInterceptor() {
            @Override
            public <Q, A> ServerCall.Listener<Q> interceptCall(ServerCall<Q, A> call, Metadata headers,
                                                               ServerCallHandler<Q, A> next) {
                if (arrived.getCount() == 0) {
                    return next.startCall(call, headers);
                }
                arrived.countDown();
                try {
                    stopped.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                call.close(Status.UNAVAILABLE, new Metadata());
                return new ServerCall.Listener<>() {
                };
            }
        });
        var b = seat(members.get(1), 1_000);
        interceptors = List.of();
        var a = seat(members.get(0), 1_000);
        var block = block(1);
        a.make(block);
        assertTrue(arrived.await(20, TimeUnit.SECONDS));
        a.signatures.stop();
        stopped.countDown();
        eventually("did not come", () -> b.signatures.waiting(block.hash).size() == 1);
    }

    /** Whoever passes a block on can add to its signatures. Those which are none do no harm */
    @Test
    public void onlyWhatIsValidIsTakenFromTheChain() {
        var block = block(1);
        var good = sign(members.get(1), block).getWitness();
        var malformed = Certification.newBuilder().setId(Digeste.newBuilder().setType(99)).build();
        var forged = Certification.newBuilder(good).setId(members.get(2).getId().toDigeste()).build();
        var producer = mock(BlockProducer.class);
        when(producer.certified(ULong.valueOf(1), block.hash)).thenReturn(CertifiedBlock.newBuilder()
                                                                                        .setBlock(block.block)
                                                                                        .addCertifications(malformed)
                                                                                        .addCertifications(forged)
                                                                                        .addCertifications(good)
                                                                                        .build());
        var view = seat(members.get(0), 1_000).view(producer);
        assertEquals(Set.of(members.get(1)), view.certified(ULong.valueOf(1), block.hash).keySet());
        assertNull(view.certified(ULong.valueOf(2), block.hash));
    }

    /** A member takes up a view later than others: they go on until it takes what they send */
    @Test
    public void sendsAgainUntilItArrives() {
        var a = seat(members.get(0), 1_000);
        var block = block(1);
        a.make(block);
        var b = seat(members.get(1), 1_000); // was not there
        eventually("did not come", () -> b.signatures.waiting(block.hash).size() == 1);
    }

    private Seat seat(SigningMember member, int mostWaiting) {
        var seat = new Seat(member, mostWaiting);
        seats.add(seat);
        return seat;
    }

    private Validate sign(SigningMember member, HashedBlock block) {
        return Validate.newBuilder()
                       .setHash(block.hash.toDigeste())
                       .setWitness(Certification.newBuilder()
                                                .setId(member.getId().toDigeste())
                                                .setSignature(
                                                member.sign(block.block.getHeader().toByteString()).toSig()))
                       .build();
    }

    private class Seat implements BlockSignatures.Blocks {
        private final Map<Digest, HashedBlock>           blocks       = new ConcurrentHashMap<>();
        private final SigningMember                      member;
        private volatile boolean                         given; // something in the present answer
        private final AtomicInteger                      syncs        = new AtomicInteger();
        private final Parameters                         params;
        private final Router                             router;
        private volatile boolean                         stingy; // it answers for one block of a request
        private final BlockSignatures                    signatures;
        private final Set<Digest>                        synced       = ConcurrentHashMap.newKeySet();
        private final AtomicInteger                      unsynced     = new AtomicInteger();
        private final Map<Digest, Map<Member, Validate>> valid        = new ConcurrentHashMap<>();

        private Seat(SigningMember member, int mostWaiting) {
            this.member = member;
            router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder(),
                                                              RouterImpl::defaultServerLimit, null, interceptors, null,
                                                              executor);
            params = Parameters.newBuilder()
                                   .build(RuntimeParameters.newBuilder()
                                                           .setContext(context)
                                                           .setMember(member)
                                                           .setCommunications(router)
                                                           .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                           .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                           .build());
            signatures = new BlockSignatures(view(mock(BlockProducer.class)), scheduler, mostWaiting, this);
            router.start();
        }

        private ViewContext view(BlockProducer producer) {
            Map<Member, Verifier> validators = members.stream().collect(Collectors.toMap(m -> m, m -> m));
            return new ViewContext(context, params, () -> null, member, validators, producer);
        }

        @Override
        public boolean has(Digest hash, Digest signer) {
            return valid.getOrDefault(hash, Map.of()).keySet().stream().anyMatch(m -> m.getId().equals(signer));
        }

        @Override
        public List<HashedBlock> lacking(Duration patience) {
            return blocks.values().stream().filter(b -> on(b).size() < MAJORITY).toList();
        }

        @Override
        public HashedBlock made(Digest hash) {
            return blocks.get(hash);
        }

        @Override
        public Collection<Validate> signaturesOf(ULong height, Digest hash) {
            if (stingy) {
                if (given) {
                    return List.of();
                }
                given = true;
            }
            return valid.getOrDefault(hash, Map.of()).values();
        }

        @Override
        public void signed(Digest hash, Map<Member, Validate> signatures) {
            // what others have means that their logs were on the disk
            signatures.keySet()
                      .forEach(m -> seats.stream()
                                         .filter(s -> s.member.equals(m) && !s.synced.contains(hash))
                                         .forEach(s -> s.unsynced.incrementAndGet()));
            valid.computeIfAbsent(hash, _ -> new ConcurrentHashMap<>()).putAll(signatures);
        }

        @Override
        public void sync() {
            synced.addAll(blocks.keySet());
            syncs.incrementAndGet(); // the last thing done for an answer
            given = false;
        }

        private void made(HashedBlock block) {
            blocks.put(block.hash, block);
        }

        /** As the producer does */
        private void make(HashedBlock block) {
            made(block);
            var own = sign(member, block);
            valid.computeIfAbsent(block.hash, _ -> new ConcurrentHashMap<>()).put(member, own);
            signatures.send(own);
            signatures.waiting(block.hash)
                      .forEach(v -> signatures.certify(of(v), Digest.from(v.getWitness().getId())));
        }

        private Map<Member, Validate> on(HashedBlock block) {
            return valid.getOrDefault(block.hash, Map.of());
        }
    }
}
