/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.memberships.ChRbcGossip;
import com.hellblazer.delos.ethereal.proto.*;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Gossip brings what is lost, and is slow while nothing is. In most of these nothing that the others send to the last member at
 * once arrives, and none of them is told. It has only what gossip brings, while they go on at full speed.
 *
 * @author hal.hildebrand
 */
public class LostPushesTest {
    private static final int WRITES = 200;

    private final List<Ethereal>               controllers = new ArrayList<>();
    private final List<ChRbcGossip>            gossipers   = new ArrayList<>();
    private final List<Router>                 comms       = new ArrayList<>();
    private final List<List<String>>           ordered     = new ArrayList<>();
    private final List<ScheduledExecutorService> schedulers = new ArrayList<>();

    @AfterEach
    public void after() {
        gossipers.forEach(ChRbcGossip::stop);
        controllers.forEach(Ethereal::stop);
        comms.forEach(c -> c.close(Duration.ZERO));
        schedulers.forEach(ExecutorService::shutdownNow);
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 13 })
    @Timeout(240)
    public void gossipBringsAllOfIt(int size) throws Exception {
        start(size, true, Numbers::new);

        assertTrue(Utils.waitForCondition(200_000, 10, () -> ordered.stream().allMatch(o -> o.size() >= WRITES)),
                   () -> "ordered: " + ordered.stream().map(List::size).toList());
        for (var o : ordered) {
            assertEquals(ordered.getFirst().subList(0, WRITES), o.subList(0, WRITES));
        }
    }

    /** Nothing keeps gossip at its full rate where there is nothing to say and nothing is lost */
    @Test
    @Timeout(120)
    public void gossipOfAnIdleCommitteeGetsSlow() throws Exception {
        start(4, false, _ -> new Nothing());
        for (var gossip : gossipers) {
            assertTrue(Utils.waitForCondition(60_000, 10, () -> gossip.round().equals(Duration.ofSeconds(1))),
                       () -> "rounds: " + gossipers.stream().map(ChRbcGossip::round).toList());
        }
    }

    /** @param lost - whether the last member hears only gossip */
    private void start(int size, boolean lost, IntFunction<DataSource> sources) throws Exception {
        List<SigningMember> members = TestMembers.of(size);
        var verifiers = members.stream().map(m -> (Verifier) m).toArray(Verifier[]::new);
        var seats = new HashMap<Digest, Short>();
        IntStream.range(0, size).forEach(i -> seats.put(members.get(i).getId(), (short) i));
        var prefix = UUID.randomUUID().toString();
        for (short pid = 0; pid < size; pid++) {
            var config = Config.newBuilder()
                               .setnProc((short) size)
                               .setNumberOfEpochs(-1)
                               .setSigner((Signer) members.get(pid))
                               .setPid(pid)
                               .setSeats(seats)
                               .build();
            var com = new LocalServer(prefix, members.get(pid)).router(ServerConnectionCache.newBuilder());
            comms.add(com);
            var mine = new CopyOnWriteArrayList<String>();
            ordered.add(mine);
            var source = sources.apply(pid);
            var controller = new Ethereal(config, 1024 * 1024, source,
                                          (data, _) -> data.stream()
                                                           .filter(d -> !d.isEmpty())
                                                           .map(ByteString::toStringUtf8)
                                                           .forEach(mine::add), _ -> {
            }, "Lost: " + pid, verifiers);
            controllers.add(controller);
            var scheduler = Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());
            schedulers.add(scheduler);
            var processor = lost && pid == size - 1 ? new OnlyGossip(controller.processor()) : controller.processor();
            gossipers.add(new ChRbcGossip(DigestAlgorithm.DEFAULT.getOrigin(), members.get(pid),
                                          List.<Member>copyOf(members), processor, com, null, scheduler, config));
        }
        controllers.forEach(Ethereal::start);
        comms.forEach(Router::start);
        gossipers.forEach(g -> g.start(Duration.ofMillis(100)));
    }

    private static class Nothing implements DataSource {
        @Override
        public ByteString getData() {
            return ByteString.EMPTY;
        }

        @Override
        public boolean hasData() {
            return false;
        }

        @Override
        public void whenFilled(Runnable wake) {
        }
    }

    /** There is always more to write */
    private static class Numbers implements DataSource {
        private final int pid;
        private       int next;

        private Numbers(int pid) {
            this.pid = pid;
        }

        @Override
        public synchronized ByteString getData() {
            return ByteString.copyFromUtf8(pid + ": " + next++);
        }
    }

    /** Only messages of gossip say what their sender has. The last one of an exchange does not, and is lost here too */
    private record OnlyGossip(Processor to) implements Processor {
        @Override
        public void updateFrom(Update update, Digest partner) {
            if (update.getMissingsList().stream().anyMatch(Missing::hasHaves)) {
                to.updateFrom(update, partner);
            }
        }

        @Override
        public void updateFrom(Update update) {
            to.updateFrom(update);
        }

        @Override
        public EpochAnswer ordered(EpochAsked asked) {
            return to.ordered(asked);
        }

        @Override
        public void answered(Digest partner, EpochAsked asked, EpochAnswer answer) {
            to.answered(partner, asked, answer);
        }

        @Override
        public EpochAsked asks(Digest partner) {
            return to.asks(partner);
        }

        @Override
        public Gossip gossip(Digest context) {
            return to.gossip(context);
        }

        @Override
        public Update gossip(Gossip gossip) {
            return to.gossip(gossip);
        }

        @Override
        public Update update(Update update) {
            return to.update(update);
        }

        @Override
        public Update update(Update update, Digest partner) {
            return to.update(update, partner);
        }

        @Override
        public void sync() {
            to.sync();
        }

        @Override
        public void whenNews(Consumer<Missing> listener) {
            to.whenNews(listener);
        }

        @Override
        public void whenLacking(Runnable listener) {
            to.whenLacking(listener);
        }
    }
}
