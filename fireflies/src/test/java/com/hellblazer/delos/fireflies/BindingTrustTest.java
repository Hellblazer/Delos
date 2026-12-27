/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.RoutableService;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.HexBloom;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.View.Seed;
import com.hellblazer.delos.fireflies.comm.entrance.Entrance;
import com.hellblazer.delos.fireflies.comm.entrance.EntranceClient;
import com.hellblazer.delos.fireflies.comm.entrance.EntranceServer;
import com.hellblazer.delos.fireflies.proto.*;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EventValidation;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a joining member does with the answers of the members it joins through. The seed and the members it introduces
 * are stand ins that answer as each test says.
 *
 * @author hal.hildebrand
 */
public class BindingTrustTest {
    private static final int CARDINALITY = 10;

    private final List<ControlledIdentifierMember> members = new ArrayList<>();
    private final List<Runnable>                   closing = new ArrayList<>();
    private final Digest                           offered = DigestAlgorithm.DEFAULT.digest("the offered view");
    private final String                           prefix  = UUID.randomUUID().toString();
    private       DynamicContext<Participant>      context;
    private       ExecutorService                  executor;
    private       CompletableFuture<Void>          joined;
    private       View                             view;

    @AfterEach
    public void after() {
        view.stop();
        closing.forEach(Runnable::run);
        executor.shutdown();
    }

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 8, 8, 8 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        for (int i = 0; i < 6; i++) {
            members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
        }
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var node = members.getFirst();
        var comms = router(UUID.randomUUID().toString(), node);
        var gateway = router(prefix, node);
        context = DynamicContext.<Participant>newBuilder().setBias(3).setpByz(0.1).setCardinality(CARDINALITY).build();
        view = new View(context, node, "0", EventValidation.NONE, Verifiers.from(kerl), comms,
                        Parameters.newBuilder().setRetryDelay(Duration.ofMillis(10)).setJoinRetries(20).build(), gateway,
                        DigestAlgorithm.DEFAULT, null);
        joined = new CompletableFuture<>();
    }

    /**
     * A seed that bootstrapped its view goes on saying so however large the view has grown. That does not make the word
     * of one introduced member enough.
     */
    @Test
    public void oneGatewayIsNotEnoughWhenThereAreOthersToAsk() {
        var asked = new CopyOnWriteArrayList<Digest>();
        introduce(true, asked);

        assertTrue(Utils.waitForCondition(20_000, () -> asked.size() >= 3 || joined.isDone() || !view.started.get()),
                   "asked: " + asked.size());

        assertFalse(joined.isDone(), "joined on the word of one member");
        assertTrue(view.started.get(), "stopped on the word of one member");
        assertTrue(asked.size() >= 3, "asked: " + asked.size());
    }

    @Test
    public void oneGatewayDoesNotChangeTheViewThatIsAskedFor() {
        var asked = new CopyOnWriteArrayList<Digest>();
        introduce(false, asked);

        assertTrue(Utils.waitForCondition(20_000, () -> asked.size() >= 3), "asked: " + asked.size());

        assertEquals(List.of(offered), asked.stream().distinct().toList());
    }

    /** The view is too small for a quorum, and one of its members is silent */
    @Test
    public void oneSilentMemberDoesNotKeepOthersOutOfASmallView() throws Exception {
        assertEquals(1, joinPastTheOneThatIsGone(true));
    }

    /** Every introduction has to answer, and one of them has left. The seed knows others by then. */
    @Test
    public void aMemberThatIsGoneIsReplacedByTheSeeds() throws Exception {
        assertEquals(2, joinPastTheOneThatIsGone(false));
    }

    /** @return how often the seed was asked */
    private int joinPastTheOneThatIsGone(boolean bootstrap) throws Exception {
        var seed = members.get(1);
        var gone = members.get(2);
        var gateways = members.subList(3, 6);
        var view = Stream.concat(Stream.of(members.getFirst()), gateways.stream()).toList();
        var diadem = HexBloom.construct(view.size(), view.stream().map(ControlledIdentifierMember::getId),
                                        this.view.bootstrapView(), 2);
        var requests = new AtomicInteger();
        serve(seed, (_, _) -> {
        }, () -> {
            var introduced = requests.incrementAndGet() == 1 ? List.of(gone, gateways.get(0), gateways.get(1)) : gateways;
            return Redirect.newBuilder()
                           .setView(diadem.compactWrapped().toDigeste())
                           .setCardinality(view.size())
                           .setRings(7) // a quorum of 3
                           .setBootstrap(bootstrap)
                           .addAllIntroductions(introduced.stream().map(m -> note(m, offered)).toList())
                           .build();
        });
        serve(gone, (_, response) -> response.onError(Status.UNAVAILABLE.asRuntimeException()),
              Redirect::getDefaultInstance);
        for (var gateway : gateways) {
            serve(gateway, (_, response) -> {
                response.onNext(JoinResponse.newBuilder()
                                            .setGateway(Gateway.newBuilder()
                                                               .addAllInitialSeedSet(
                                                               gateways.stream().map(m -> note(m, offered)).toList())
                                                               .setTrust(BootstrapTrust.newBuilder()
                                                                                       .addSuccessors(
                                                                                       note(gateway, offered))
                                                                                       .setDiadem(
                                                                                       diadem.toHexBloome())
                                                                                       .setLink(DigestAlgorithm.DEFAULT.getOrigin().toDigeste())))
                                            .build());
                response.onCompleted();
            }, Redirect::getDefaultInstance);
        }
        this.view.start(joined, Duration.ofMillis(10), List.of(seedOf(seed)));

        joined.get(20, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(diadem.compactWrapped(), this.view.getCurrentViewId());
        return requests.get();
    }

    @Test
    public void givingUpIsReported() {
        introduce(false, new CopyOnWriteArrayList<>());

        assertTrue(Utils.waitForCondition(30_000, () -> joined.isDone()), "still waiting to join");

        assertTrue(joined.isCompletedExceptionally());
        assertFalse(view.started.get());
    }

    /** The first redirect is the one gone by, so one that says nothing must not be taken for it */
    @Test
    public void aRedirectToNoViewIsPassedOver() throws Exception {
        var requests = new AtomicInteger();
        var seed = members.get(1);
        serve(seed, (_, _) -> {
        }, () -> {
            requests.incrementAndGet();
            return Redirect.newBuilder().setCardinality(4).setView(Digeste.newBuilder().setType(99).addHash(1)).build();
        });
        view.start(joined, Duration.ofMillis(10), List.of(seedOf(seed)));

        assertTrue(Utils.waitForCondition(10_000, () -> requests.get() >= 3), "seeds asked: " + requests);
    }

    @Test
    public void seedingEndsWhenTheViewIsStopped() throws Exception {
        var requests = new AtomicInteger();
        var seed = members.get(1);
        serve(seed, (_, _) -> {
        }, () -> {
            requests.incrementAndGet();
            return Redirect.getDefaultInstance(); // not ready yet
        });
        view.start(joined, Duration.ofMillis(10), List.of(seedOf(seed)));
        assertTrue(Utils.waitForCondition(10_000, () -> requests.get() >= 3), "not seeding: " + requests);

        view.stop();
        Thread.sleep(200); // a request may have been on its way
        var settled = requests.get();
        Thread.sleep(500);

        assertEquals(settled, requests.get(), "seed requests after the view was stopped");
        assertTrue(joined.isCompletedExceptionally(), "nobody is told that the member will not join");
    }

    /**
     * The seed introduces three members. The first answers every join with a view of its own, made of itself and the
     * joiner; the other two cannot answer. The view named in each join that reaches the second is recorded.
     */
    private void introduce(boolean bootstrap, List<Digest> asked) {
        var seed = members.get(1);
        var lone = members.get(2);
        var introductions = Stream.of(lone, members.get(3), members.get(4)).map(m -> note(m, offered)).toList();
        serve(seed, (_, _) -> {
        }, () -> Redirect.newBuilder()
                         .setView(offered.toDigeste())
                         .setCardinality(CARDINALITY)
                         .setRings(context.getRingCount())
                         .setBootstrap(bootstrap)
                         .addAllIntroductions(introductions)
                         .build());
        serve(lone, (_, response) -> {
            var diadem = HexBloom.construct(2, Stream.of(view.getNodeId(), lone.getId()), view.bootstrapView(), 2);
            var its = note(lone, diadem.compact());
            response.onNext(JoinResponse.newBuilder()
                                        .setGateway(Gateway.newBuilder()
                                                           .addInitialSeedSet(its)
                                                           .setTrust(BootstrapTrust.newBuilder()
                                                                                   .addSuccessors(its)
                                                                                   .setDiadem(diadem.toHexBloome())
                                                                                   .setLink(DigestAlgorithm.DEFAULT.getOrigin().toDigeste())))
                                        .build());
            response.onCompleted();
        }, Redirect::getDefaultInstance);
        serve(members.get(3), (join, response) -> {
            asked.add(Digest.from(join.getView()));
            response.onError(Status.UNAVAILABLE.asRuntimeException());
        }, Redirect::getDefaultInstance);
        serve(members.get(4), (_, response) -> response.onError(Status.UNAVAILABLE.asRuntimeException()),
              Redirect::getDefaultInstance);

        view.start(joined, Duration.ofMillis(10), List.of(seedOf(seed)));
    }

    private SignedNote note(ControlledIdentifierMember member, Digest in) {
        var note = Note.newBuilder()
                       .setEpoch(1)
                       .setCurrentView(in.toDigeste())
                       .setIdentifier(member.getIdentifier().getIdentifier().toIdent())
                       .setMask(ByteString.copyFrom(View.Node.createInitialMask(context).toByteArray()))
                       .setEndpoint("0")
                       .build();
        return SignedNote.newBuilder().setNote(note).setSignature(member.sign(note.toByteString()).toSig()).build();
    }

    private Router router(String name, ControlledIdentifierMember member) {
        var router = new LocalServer(name, member).router(ServerConnectionCache.newBuilder(), executor);
        router.start();
        closing.add(() -> router.close(Duration.ofSeconds(0)));
        return router;
    }

    private Seed seedOf(ControlledIdentifierMember member) {
        return new Seed(member.getIdentifier().getIdentifier(), "0");
    }

    /** Answer the entrance protocol as the member */
    private void serve(ControlledIdentifierMember member, BiConsumer<Join, StreamObserver<JoinResponse>> join,
                       Supplier<Redirect> seed) {
        var router = router(prefix, member);
        View.Service standIn = view.new Service() {
            @Override
            public void join(Join request, Digest from, StreamObserver<JoinResponse> responseObserver,
                             long startNanos) {
                join.accept(request, responseObserver);
            }

            @Override
            public Redirect seed(Registration registration, Digest from) {
                return seed.get();
            }
        };
        router.create(member, context.getId(), standIn, "stand in",
                      (RoutableService<View.Service> r) -> new EntranceServer(router.getClientIdentityProvider(), r,
                                                                              null), EntranceClient.getCreate(null),
                      Entrance.getLocalLoopback(view.getNode(), standIn));
    }
}
