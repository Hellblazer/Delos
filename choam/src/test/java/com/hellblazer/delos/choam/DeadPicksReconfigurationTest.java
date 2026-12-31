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
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.context.DynamicContext;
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

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A third of the group is dead. The next committee is picked from the whole membership, so sooner or later more members
 * without a key are picked than a committee can do without, and another has to be picked.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 600, unit = TimeUnit.SECONDS)
public class DeadPicksReconfigurationTest {
    private static final int CARDINALITY = 13;
    private static final int SEATS       = 4;
    private static final int DEAD        = 4;

    private final List<Router>  routers = new ArrayList<>();
    private       List<CHOAM>   choams  = List.of();
    private       List<Member>  members = List.of();
    private       DynamicContext<Member> group;

    @AfterEach
    public void after() {
        choams.forEach(CHOAM::stop);
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
    }

    @Test
    public void picksAnotherCommitteeWhenTooManyOfTheFirstAreDead() throws Exception {
        initialize();
        assertTrue(Utils.waitForCondition(120_000, 100, () -> choams.stream().allMatch(CHOAM::active)),
                   "group did not become active: " + choams.stream().map(CHOAM::logState).toList());

        // Those stopped are in neither the current committee nor the next, which both go on
        var spare = new ArrayList<Integer>();
        assertTrue(Utils.waitForCondition(120_000, 20, () -> {
            var seated = seated(choams.getFirst());
            spare.clear();
            IntStream.range(1, CARDINALITY).filter(i -> !seated.contains(members.get(i).getId())).forEach(spare::add);
            return !seated.isEmpty() && spare.size() >= DEAD;
        }), "no view with its next committee chosen");
        var dead = Set.copyOf(spare.subList(0, DEAD));
        dead.parallelStream().forEach(i -> {
            choams.get(i).stop();
            routers.get(i).close(Duration.ofSeconds(0));
        });
        var live = IntStream.range(0, CARDINALITY).filter(i -> !dead.contains(i)).mapToObj(choams::get).toList();

        assertTrue(Utils.waitForCondition(400_000, 200, () -> pickedAgain(live.getFirst()) > 0),
                   () -> "no view was formed after another pick, height: " + height(live) + " blocks: " + bodies(
                   live.getFirst()));
        var target = height(List.of(live.getFirst())) + 8;
        assertTrue(Utils.waitForCondition(120_000, 100, () -> height(live) >= target),
                   () -> "group stopped at: " + height(live) + " wanted: " + target);
        live.forEach(this::assertPickedByTheDraw);
    }

    private List<Block> blocks(CHOAM choam) {
        return LongStream.rangeClosed(0, choam.currentHeight().longValue())
                         .mapToObj(h -> choam.getBlockStore().getCertifiedBlock(ULong.valueOf(h)))
                         .filter(Objects::nonNull)
                         .map(CertifiedBlock::getBlock)
                         .toList();
    }

    private List<Block.BodyCase> bodies(CHOAM choam) {
        return blocks(choam).stream().map(Block::getBodyCase).toList();
    }

    /** The members of the current committee and of the next, or none if the next has not been chosen */
    private Set<Digest> seated(CHOAM choam) {
        var seated = new HashSet<Digest>();
        var chosen = false;
        for (var block : blocks(choam)) {
            if (block.hasGenesis() || block.hasReconfigure()) {
                var view = block.hasGenesis() ? block.getGenesis().getInitialView() : block.getReconfigure();
                seated.clear();
                view.getJoinsList()
                    .forEach(j -> seated.add(Digest.from(j.getMember().getVm().getId())));
                chosen = false;
            } else if (block.hasAssemble()) {
                block.getAssemble().getView().getCommitteeList().forEach(d -> seated.add(Digest.from(d)));
                chosen = !seated.isEmpty();
            }
        }
        return chosen ? seated : Set.of();
    }

    /** The views that were formed after more than one pick */
    private int pickedAgain(CHOAM choam) {
        var picks = 0;
        var again = 0;
        for (var block : blocks(choam)) {
            if (block.hasAssemble()) {
                picks++;
            } else if (block.hasReconfigure()) {
                assertEquals(SEATS, block.getReconfigure().getJoinsCount());
                if (picks > 1) {
                    again++;
                }
                picks = 0;
            }
        }
        return again;
    }

    /** Each view has a draw of its own, and that is what picks the first committee chosen in it */
    private void assertPickedByTheDraw(CHOAM choam) {
        var draws = new HashSet<Digest>();
        Digest draw = null;
        for (var block : blocks(choam)) {
            if (block.hasReconfigure()) {
                assertTrue(block.getReconfigure().hasDraw(), "no draw at height: " + block.getHeader().getHeight());
                draw = Digest.from(block.getReconfigure().getDraw());
                assertTrue(draws.add(draw), "the same draw again");
            } else if (block.hasAssemble() && draw != null) {
                var cut = CommitteeDraw.cut(draw, DigestAlgorithm.DEFAULT);
                assertEquals(group.bftSubset(cut).stream().map(Member::getId).collect(Collectors.toSet()),
                             block.getAssemble().getView().getCommitteeList().stream().map(Digest::from).collect(
                             Collectors.toSet()));
                draw = null; // the picks after the first are by later draws, which are in no block
            }
        }
        assertTrue(draws.size() > 1);
    }

    private long height(List<CHOAM> group) {
        return group.stream()
                    .map(CHOAM::currentHeight)
                    .mapToLong(h -> h == null ? -1 : h.longValue())
                    .min()
                    .orElse(-1);
    }

    private void initialize() throws Exception {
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
                                                                                 .setNumberOfEpochs(2))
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
        DynamicContext<Member> context = (DynamicContext<Member>) DynamicContext.<Member>newBuilder()
                                                                               .setpByz(0.2)
                                                                               .setBias(3)
                                                                               .setCardinality(SEATS)
                                                                               .build();
        context.activate(members);
        group = context;
        params.setFoundWithoutStore(true)
              .setFounding(Founders.among(context, params.settings(_ -> List.of()), DigestAlgorithm.DEFAULT.getOrigin()));
        assertEquals(SEATS, context.getRingCount(), "a committee seats a part of the members");

        var prefix = UUID.randomUUID().toString();
        final TransactionExecutor processor = (_, _, _, f) -> {
            if (f != null) {
                f.completeAsync(Object::new);
            }
        };
        choams = members.stream().map(m -> {
            var router = new LocalServer(prefix, m).router(ServerConnectionCache.newBuilder().setTarget(CARDINALITY));
            routers.add(router);
            params.getProducer().ethereal().setSigner((SigningMember) m);
            return new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                           .setMember((SigningMember) m)
                                                           .setCommunications(router)
                                                           .setProcessor(processor)
                                                           .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                           .setContext(context)
                                                           .build()));
        }).toList();
        routers.forEach(Router::start);
        choams.forEach(CHOAM::start);
    }
}
