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
import com.hellblazer.delos.choam.Parameters.BootstrapParameters;
import com.hellblazer.delos.choam.Parameters.MvStoreBuilder;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Members die, and the others are told by a new view of the group, as Fireflies does. The terms are so long that the
 * committee would not be another by itself within the test. Nobody sends transactions, so the epochs are slow ones too.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 600, unit = TimeUnit.SECONDS)
public class EarlyTermEndTest {
    private static final int CARDINALITY = 13;
    private static final int SEATS       = 4;
    private static final int LONG_TERM   = 1_000;

    private final List<Router> routers = new ArrayList<>();
    private final Set<Integer> dead    = new HashSet<>();
    private final List<CHOAM>  choams  = new ArrayList<>();
    private       List<Member> members = List.of();
    private       Maker        choam;
    @TempDir
    private       Path         directory;

    @AfterEach
    public void after() {
        choams.forEach(CHOAM::stop);
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
    }

    /** One after the other. Without an early end the second death would leave two of the four seats */
    @Test
    public void aCommitteeWithADeadMemberEndsItsTerm() throws Exception {
        start();
        for (var round = 0; round < 3; round++) {
            var seats = awaitNext();
            var term = terms();
            var dies = seats.present().stream().filter(id -> !seats.next().contains(id)).findFirst();
            if (dies.isEmpty()) {
                dies = seats.present().stream().findFirst(); // of both, so that the next is chosen again too
            }
            die(Set.of(dies.get()));
            awaitTermAfter(term);
        }
    }

    /**
     * With one seat dead nothing goes on without the member that restarts. It goes through the epochs again, and has to end
     * the term in the same one as the others, with the same draw.
     */
    @ParameterizedTest
    @ValueSource(ints = { 0, 100, 400, 1_600 })
    public void aMemberRestartsAsTheTermEnds(int after) throws Exception {
        start();
        var seats = awaitNext();
        var term = terms();
        var ids = seats.present().stream().sorted().toList();
        die(Set.of(ids.getFirst()));
        Utils.waitForCondition(after + 1, after + 1, () -> false);
        restart(IntStream.range(0, CARDINALITY)
                         .filter(i -> members.get(i).getId().equals(ids.getLast()))
                         .findFirst()
                         .orElseThrow());
        awaitTermAfter(term);
        var height = live().stream().mapToLong(c -> c.currentHeight().longValue()).min().orElseThrow();
        for (var h = 1L; h <= height; h++) {
            var at = ULong.valueOf(h);
            assertEquals(1, live().stream()
                                  .map(c -> c.getBlockStore().getCertifiedBlock(at))
                                  .filter(Objects::nonNull) // the member that came back may have begun later
                                  .map(CertifiedBlock::getBlock)
                                  .distinct()
                                  .count(), "blocks at height: " + h);
        }
    }

    /** With short terms and a quick pace, so that it is now and then in the epoch of the draw, or in the last one */
    @Test
    public void membersDieAtAnyPointOfATerm() throws Exception {
        start(4, Duration.ofMillis(100));
        for (var round = 0; round < 5; round++) {
            var term = terms();
            assertTrue(Utils.waitForCondition(60_000, 5, () -> terms() > term), "no other term");
            Utils.waitForCondition(1 + 150 * round, 1 + 150 * round, () -> false);
            var seats = seats(live().getFirst());
            die(Set.of((round % 2 == 0 || seats.next().isEmpty() ? seats.present() : seats.next()).iterator().next()));
            var ids = dead.stream().map(i -> members.get(i).getId()).toList();
            assertTrue(Utils.waitForCondition(90_000, 50, () -> live().stream()
                                                                      .allMatch(c -> Collections.disjoint(
                                                                      seats(c).present(), ids))),
                       () -> "a dead member is still seated: " + live().stream().map(CHOAM::logState).toList());
        }
    }

    /** They have two of the four seats of the next committee, which could not work */
    @Test
    public void aNextCommitteeWithDeadMembersIsChosenAgain() throws Exception {
        start();
        var seats = awaitNext();
        for (var i = 0; newOnes(seats).size() < 2 && i < 4; i++) { // the committees are others each time
            var before = terms();
            die(Set.of(seats.present().iterator().next()));
            awaitTermAfter(before);
            seats = awaitNext();
        }
        var term = terms();
        var die = Set.copyOf(newOnes(seats).subList(0, 2));
        var stays = seats.present();
        die(die);
        assertTrue(Utils.waitForCondition(60_000, 50, () -> {
            var now = seats(live().getFirst());
            return now.next().size() == SEATS && Collections.disjoint(now.next(), die);
        }), () -> "still chosen: " + seats(live().getFirst()));
        assertEquals(term, terms(), "the present committee is complete, and goes on");
        assertEquals(stays, seats(live().getFirst()).present());

        // Now it has to take over
        die(Set.of(stays.iterator().next()));
        awaitTermAfter(term);
    }

    private void awaitTermAfter(int term) {
        assertTrue(Utils.waitForCondition(60_000, 50, () -> live().stream().allMatch(c -> terms(c) > term)),
                   () -> "still in the term: " + live().stream().map(CHOAM::logState).toList());
        var ids = dead.stream().map(i -> members.get(i).getId()).toList();
        live().forEach(c -> assertTrue(Collections.disjoint(seats(c).present(), ids), "a dead member is seated"));
    }

    /** The committee of the last view, and the one chosen last to be the next, with nobody while there is none */
    private record Seats(Set<Digest> present, Set<Digest> next) {
    }

    private static List<Digest> newOnes(Seats seats) {
        return seats.next().stream().filter(id -> !seats.present().contains(id)).toList();
    }

    private Seats awaitNext() {
        assertTrue(Utils.waitForCondition(60_000, 50, () -> !seats(live().getFirst()).next().isEmpty()),
                   "no next committee");
        Utils.waitForCondition(3_000, 3_000, () -> false); // for its keys
        return seats(live().getFirst());
    }

    private interface Maker {
        CHOAM of(Member member, DynamicContext<Member> group, Path home);
    }

    /** With the files as they are now, and with the group as it is now */
    private void restart(int index) throws Exception {
        choams.get(index).stop();
        routers.get(index).close(Duration.ofSeconds(0));
        var home = directory.resolve("member-" + index);
        var copy = directory.resolve("restarted-" + index);
        try (var files = Files.walk(home)) {
            for (var file : files.toList()) {
                Files.copy(file, copy.resolve(home.relativize(file)));
            }
        }
        choams.set(index, choam.of(members.get(index), groupOf(left()), copy));
        routers.get(index).start();
        choams.get(index).start();
        choams.get(index).rotateViewKeys(view(List.of())); // it joins the view that the others have
    }

    private ViewChange view(Collection<Digest> leaving) {
        return new ViewChange(groupOf(left()).asStatic(), DigestAlgorithm.DEFAULT.digest("without: " + dead), List.of(),
                              leaving);
    }

    private List<Member> left() {
        return IntStream.range(0, CARDINALITY).filter(i -> !dead.contains(i)).mapToObj(members::get).toList();
    }

    private void die(Set<Digest> ids) {
        IntStream.range(0, CARDINALITY).filter(i -> ids.contains(members.get(i).getId())).forEach(i -> {
            dead.add(i);
            choams.get(i).stop();
            routers.get(i).close(Duration.ofSeconds(0));
        });
        live().forEach(c -> c.rotateViewKeys(view(ids)));
    }

    private List<CHOAM> live() {
        return IntStream.range(0, CARDINALITY).filter(i -> !dead.contains(i)).mapToObj(choams::get).toList();
    }

    private List<Block> blocks(CHOAM choam) {
        return LongStream.rangeClosed(0, choam.currentHeight().longValue())
                         .mapToObj(h -> choam.getBlockStore().getCertifiedBlock(ULong.valueOf(h)))
                         .filter(Objects::nonNull)
                         .map(CertifiedBlock::getBlock)
                         .toList();
    }

    private int terms() {
        return terms(live().getFirst());
    }

    private int terms(CHOAM choam) {
        return (int) blocks(choam).stream().filter(Block::hasReconfigure).count();
    }

    private Seats seats(CHOAM choam) {
        var seats = new Seats(Set.of(), Set.of());
        for (var block : blocks(choam)) {
            if (block.hasGenesis() || block.hasReconfigure()) {
                var view = block.hasGenesis() ? block.getGenesis().getInitialView() : block.getReconfigure();
                seats = new Seats(view.getJoinsList()
                                      .stream()
                                      .map(j -> Digest.from(j.getMember().getVm().getId()))
                                      .collect(Collectors.toSet()), Set.of());
            } else if (block.hasAssemble()) {
                seats = new Seats(seats.present(), block.getAssemble()
                                                        .getView()
                                                        .getCommitteeList()
                                                        .stream()
                                                        .map(Digest::from)
                                                        .collect(Collectors.toSet()));
            }
        }
        return seats;
    }

    private static DynamicContext<Member> groupOf(Collection<Member> members) {
        var context = (DynamicContext<Member>) DynamicContext.<Member>newBuilder()
                                                             .setpByz(0.2)
                                                             .setBias(3)
                                                             .setCardinality(SEATS)
                                                             .build();
        context.activate(members);
        assertEquals(SEATS, context.getRingCount(), "a committee seats a part of the members");
        return context;
    }

    private void start() throws Exception {
        start(LONG_TERM, Duration.ofSeconds(1));
    }

    private void start(int epochs, Duration pace) throws Exception {
        initialize(epochs, pace);
        assertTrue(Utils.waitForCondition(120_000, 100, () -> choams.stream().allMatch(CHOAM::active)),
                   () -> "group did not become active: " + choams.stream().map(CHOAM::logState).toList());
    }

    private void initialize(int epochs, Duration pace) throws Exception {
        var params = Parameters.newBuilder()
                               .setBootstrap(
                               BootstrapParameters.newBuilder().setGossipDuration(Duration.ofMillis(20)).build())
                               .setGossipDuration(Duration.ofMillis(10))
                               .setProducer(ProducerParameters.newBuilder()
                                                              .setGossipDuration(Duration.ofMillis(20))
                                                              .setBatchInterval(Duration.ofMillis(10))
                                                              .setMaxBatchByteSize(1024 * 1024)
                                                              .setMaxBatchCount(10_000)
                                                              .setEthereal(Config.newBuilder()
                                                                                 .setEpochLength(11)
                                                                                 .setNumberOfEpochs(epochs)
                                                                                 .setSlowestPace(pace))
                                                              .build())
                               .setCheckpointBlockDelta(1_000);

        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        members = IntStream.range(0, CARDINALITY)
                           .mapToObj(_ -> stereotomy.newIdentifier())
                           .map(ControlledIdentifierMember::new)
                           .map(e -> (Member) e)
                           .toList();
        var group = groupOf(members);
        params.setFoundWithoutStore(true)
              .setFounding(Founders.among(group, params.settings(_ -> List.of()), DigestAlgorithm.DEFAULT.getOrigin()));

        var prefix = UUID.randomUUID().toString();
        final TransactionExecutor processor = (_, _, _, f) -> {
            if (f != null) {
                f.completeAsync(Object::new);
            }
        };
        choam = (m, context, home) -> {
            var router = new LocalServer(prefix, m).router(ServerConnectionCache.newBuilder().setTarget(CARDINALITY));
            routers.set(members.indexOf(m), router);
            home.toFile().mkdirs();
            params.setMvBuilder(new MvStoreBuilder().setFileName(home.resolve("blocks").toFile()));
            params.getProducer().ethereal().setSigner((SigningMember) m);
            return new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                           .setMember((SigningMember) m)
                                                           .setCommunications(router)
                                                           .setProcessor(processor)
                                                           .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                           .setContext(context)
                                                           .build()));
        };
        members.forEach(m -> {
            routers.add(null);
            choams.add(choam.of(m, group, directory.resolve("member-" + members.indexOf(m))));
        });
        routers.forEach(Router::start);
        choams.forEach(CHOAM::start);
    }
}
