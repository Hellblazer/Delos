/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.choam.Parameters.MvStoreBuilder;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.context.DynamicContextImpl;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachments;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Status;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The founders of a group, over a network that the test cuts, with block stores in files, so that they can be restarted.
 * Whatever happens, no founder certifies two blocks or countersigns two joins of one founder, and none takes another
 * genesis than the others: this is checked after each test.
 *
 * @author hal.hildebrand
 */
public class GenesisExchangeTest {
    private static final DigestAlgorithm ALGO        = DigestAlgorithm.DEFAULT;
    private static final int             DEADLINE_MS = 20_000;

    private final Map<Digest, Set<Digest>>        countersigned = new ConcurrentHashMap<>(); // joins, by founder and who
    private final Map<Integer, Integer>           asked         = new ConcurrentHashMap<>(); // see late
    private final Set<Digest>                     signers       = ConcurrentHashMap.newKeySet(); // of joins or blocks
    private final Map<Integer, Node>              nodes         = new ConcurrentHashMap<>();
    private final Set<Digest>                     taken         = ConcurrentHashMap.newKeySet();
    private final Map<Digest, Set<Certification>> votes         = new ConcurrentHashMap<>();
    @TempDir
    private       Path                            directory;
    private       List<SigningMember>             members;
    private       ScheduledExecutorService        scheduler;
    private       SecureRandom                    entropy;

    @BeforeEach
    public void before() throws Exception {
        scheduler = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
        entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(ALGO), entropy);
        members = IntStream.range(0, 9)
                           .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                           .toList();
    }

    @AfterEach
    public void after() {
        nodes.values().forEach(Node::stop);
        scheduler.shutdownNow();
        votes.forEach((founder, of) -> assertEquals(1, of.size(), "two blocks certified by: " + founder));
        countersigned.forEach((of, by) -> assertEquals(1, by.size(), "two joins countersigned: " + of));
        assertTrue(taken.size() <= 1, "more than one genesis: " + taken);
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 5, 7 })
    public void allTakeTheSameGenesis(int founders) {
        start(founders);
        assertFounded(nodes.values());

        var founding = founding(founders);
        var genesis = nodes.get(0).genesis();
        assertTrue(Founding.isGenesisOf(founding.digest(ALGO), genesis.block, ALGO));
        assertTrue(genesis.certifiedBlock.getCertificationsCount() >= founding.quorum());
    }

    /** Members that are not founders come and go, and each founder sees that at another time */
    @Test
    public void viewsPlayNoPart() {
        for (int i = 0; i < 4; i++) {
            var node = new Node(i, 4);
            for (int j = 4; j < 5 + i; j++) {
                node.context.activate(members.get(j));
            }
            node.start();
        }
        assertFounded(nodes.values());
    }

    /** Two of the founders do not see each other. The others pass on what they say */
    @Test
    public void foundersThatNeverMeet() {
        for (int i = 0; i < 4; i++) {
            var node = new Node(i, 4);
            if (i < 2) {
                node.unreachable.add(1 - i);
            }
            node.start();
        }
        assertFounded(nodes.values());
    }

    /** It takes all the founders to choose the joins, so there is no genesis without this one, and one with it */
    @Test
    public void waitsForAFounder() throws Exception {
        for (int i = 0; i < 3; i++) {
            new Node(i, 4).start();
        }
        Thread.sleep(300);
        assertTrue(nodes.values().stream().allMatch(n -> n.genesis() == null));
        assertTrue(votes.isEmpty());

        new Node(3, 4).start();
        assertFounded(nodes.values());
    }

    /** All that is left of it is its join, and the others certify without it */
    @Test
    public void aFounderLeavesOnceItsJoinIsFixed() {
        start(4);
        var gone = nodes.get(3);
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> nodes.values().stream().allMatch(n -> n.fixed(gone))));
        gone.stop();
        for (int i = 0; i < 3; i++) {
            nodes.get(i).context.offline(members.get(3));
            nodes.get(i).context.remove(members.get(3));
        }
        assertFounded(List.of(nodes.get(0), nodes.get(1), nodes.get(2)));
    }

    /** One that comes late knows only the keys that the others have by then, and there is no genesis without it */
    @Test
    public void aFounderReplacesItsKeysBeforeTheLastOneComes() {
        startAllButTheLast();
        nodes.get(0).stop();
        ((ControlledIdentifierMember) members.get(1)).getIdentifier().rotate();
        startTheLast();
        assertFounded(List.of(nodes.get(1), nodes.get(2), nodes.get(3)));
    }

    /** The last one cannot verify what it has said, but the others have */
    @Test
    public void aFounderReplacesItsKeysAndLeavesBeforeTheLastOneComes() {
        startAllButTheLast();
        ((ControlledIdentifierMember) members.get(1)).getIdentifier().rotate();
        nodes.get(1).stop();
        startTheLast();
        assertFounded(List.of(nodes.get(0), nodes.get(2), nodes.get(3)));
    }

    /** Nobody has countersigned its join by then. It cannot make another one, but says with its new keys that it is its own */
    @Test
    public void aFounderReplacesItsKeysBeforeItsJoinIsFixed() {
        var early = new Node(1, 4);
        early.start();
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> !early.joinsOf(early).isEmpty()));
        ((ControlledIdentifierMember) members.get(1)).getIdentifier().rotate();
        for (int i : new int[] { 0, 2, 3 }) {
            var node = new Node(i, 4);
            node.knowPresentKeysOf(1);
            node.start();
        }
        assertFounded(nodes.values());
    }

    /** One of them can be faulty, so its word alone does not fix a join */
    @Test
    public void theWordOfOneFounderFixesNoJoin() throws Exception {
        var founding = founding(4);
        var node = new Node(0, 4);
        node.start();
        var join = join(members.get(1), founding);
        var made = members.subList(1, 4)
                          .stream()
                          .map(m -> countersignature(members.get(2), members.get(1), join, founding).toBuilder()
                                                                                                    .setId(m.getId()
                                                                                                            .toDigeste())
                                                                                                    .build())
                          .toArray(Certification[]::new);
        for (int i = 0; i < 3; i++) {
            node.exchange.adopt(members.get(2).getId(), answerWith(join, made), System.nanoTime());
        }
        assertEquals(List.of(), node.joinsOf(new Node(1, 4)));
        node.exchange.adopt(members.get(3).getId(), answerWith(join, made), System.nanoTime());
        assertEquals(1, node.joinsOf(nodes.get(1)).size());
    }

    private void startAllButTheLast() {
        for (int i = 0; i < 3; i++) {
            new Node(i, 4).start();
        }
        var first = List.copyOf(nodes.values());
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1,
                                          () -> first.stream().allMatch(n -> first.stream().allMatch(n::fixed))));
    }

    private void startTheLast() {
        var last = new Node(3, 4);
        last.knowPresentKeysOf(0, 1, 2);
        last.start();
    }

    /** Whoever has a key that a founder has replaced can write what it has not said. It must not make that its own */
    @Test
    public void aFounderDoesNotSignWhatOthersSayInItsName() {
        var node = new Node(1, 4);
        var self = (ControlledIdentifierMember) members.get(1);
        var faulty = members.get(2);
        var founding = founding(4);
        node.start();
        var one = join(faulty, founding);
        node.exchange.adopt(faulty.getId(), answerWith(one, countersignature(faulty, faulty, one, founding)),
                            System.nanoTime());
        var two = join(faulty, founding);
        var another = join(self, founding);
        var forged = List.of(countersignature(self, faulty, two, founding), countersignature(self, self, another, founding));
        self.getIdentifier().rotate();
        node.exchange.adopt(faulty.getId(), answerWith(two, countersignature(faulty, faulty, two, founding),
                                                       countersignature(members.get(3), faulty, two, founding),
                                                       forged.getFirst()), System.nanoTime());
        node.exchange.adopt(faulty.getId(), answerWith(another, forged.getLast(),
                                                       countersignature(faulty, self, another, founding),
                                                       countersignature(members.get(3), self, another, founding)),
                            System.nanoTime());

        var present = new WithPresentKeys(self);
        for (var founder : List.of(faulty, self)) {
            Supplier<List<Join>> signed = () -> node.ask()
                                                    .getJoinsList()
                                                    .stream()
                                                    .filter(j -> founderOf(j).equals(founder.getId()))
                                                    .filter(j -> isCountersigned(j, present, founding))
                                                    .map(FoundingJoin::getJoin)
                                                    .toList();
            assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> !signed.get().isEmpty()));
            assertEquals(1, signed.get().size());
            assertFalse(List.of(two, another).contains(signed.get().getFirst()));
        }
    }

    /** Nor does it take a certification in its name for its own, unless it has made it with its present keys */
    @Test
    public void aFounderDoesNotTakeItsCertificationFromOthers() throws Exception {
        for (int i = 0; i < 4; i++) {
            new Node(i, 4).start();
        }
        assertFounded(nodes.values());
        var genesis = nodes.get(0).genesis();
        nodes.values().forEach(Node::stop);

        var node = new Node(3, 4, new File(directory.toFile(), "again"), Integer.MAX_VALUE, true);
        node.cut = true;
        node.start();
        var by = members.subList(0, 4).stream().map(m -> certification(m, genesis)).toList();
        ((ControlledIdentifierMember) members.get(3)).getIdentifier().rotate();
        node.exchange.heard(new HashedCertifiedBlock(ALGO, CertifiedBlock.newBuilder()
                                                                         .setBlock(genesis.block)
                                                                         .addAllCertifications(by.subList(1, 4))
                                                                         .build()));
        assertNull(node.genesis());
        var again = new ArrayList<>(by.subList(1, 3));
        again.add(certification(members.get(3), genesis));
        node.exchange.heard(new HashedCertifiedBlock(ALGO, CertifiedBlock.newBuilder()
                                                                         .setBlock(genesis.block)
                                                                         .addAllCertifications(again)
                                                                         .build()));
        assertNotNull(node.genesis());
    }

    private static Certification certification(SigningMember by, HashedCertifiedBlock block) {
        return Certification.newBuilder()
                            .setId(by.getId().toDigeste())
                            .setSignature(by.sign(block.block.getHeader().toByteString()).toSig())
                            .build();
    }

    private static boolean isCountersigned(FoundingJoin join, Member by, Founding founding) {
        var signed = Countersigned.newBuilder()
                                  .setPurpose("the join of a founder")
                                  .setFounding(founding.digest(ALGO).toDigeste())
                                  .setFounder(founderOf(join).toDigeste())
                                  .setJoin(ALGO.digest(join.getJoin().toByteString()).toDigeste())
                                  .build();
        return join.getCountersignaturesList()
                   .stream()
                   .anyMatch(c -> c.getId().equals(by.getId().toDigeste())
                   && by.verify(JohnHancock.from(c.getSignature()), signed.toByteString()));
    }

    /**
     * The first of the founders stop at the given step, and start again from what they have kept
     *
     * @param step - how many times a founder has kept what it is about to say, when it stops
     * @param kept - whether the last of that has been kept
     */
    @ParameterizedTest
    @CsvSource({ "1,1", "1,2", "1,4", "2,1", "2,2", "2,3", "2,4", "2,5", "4,1", "4,2", "4,3", "4,4", "4,5", "4,6" })
    public void foundersThatStopGoOn(int stopping, int step) {
        for (var kept : new boolean[] { true, false }) {
            var seed = stopping * 100 + step * 10 + (kept ? 1 : 0);
            var run = new File(directory.toFile(), "run-" + seed);
            nodes.clear();
            taken.clear(); // the chain of another group
            nonce = ALGO.getOrigin().prefix(seed);
            for (int i = 0; i < 4; i++) {
                new Node(i, 4, run, i < stopping ? step : Integer.MAX_VALUE, kept).start();
            }
            var stopped = List.copyOf(nodes.values()).subList(0, stopping);
            // a founder that is behind learns all at once, and has fewer steps
            var ended = Utils.waitForCondition(1_000, 1,
                                               () -> stopped.stream().allMatch(n -> n.failed || n.genesis() != null));
            assertTrue(step > 1 || ended && stopped.stream().allMatch(n -> n.failed)); // each makes a join
            for (int i = 0; i < stopping; i++) {
                nodes.get(i).stop();
                new Node(i, 4, run, Integer.MAX_VALUE, true).start();
            }
            assertFounded(nodes.values());
            nodes.values().forEach(Node::stop);
            votes.forEach((founder, of) -> assertEquals(1, of.size(), "two blocks certified by: " + founder));
            votes.clear();
        }
    }

    /** Those that restart have what they certified, and the one that did not has the genesis */
    @Test
    public void foundersThatRestartOnceOneHasTheGenesis() {
        start(4);
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1,
                                          () -> nodes.values().stream().anyMatch(n -> n.genesis() != null)));
        var first = nodes.values().stream().filter(n -> n.genesis() != null).findFirst().orElseThrow();
        taken.add(first.genesis().hash);
        var restarted = nodes.values().stream().filter(n -> n != first).limit(2).toList();
        restarted.forEach(Node::stop);
        restarted.forEach(n -> new Node(n.index, 4).start());
        assertFounded(nodes.values());
    }

    /** What the others make would not be what it makes. It still takes the genesis, once there is one */
    @Test
    public void aFounderWithOtherSettingsSignsNothing() throws Exception {
        for (int i = 0; i < 4; i++) {
            new Node(i, 4, directory.toFile(), Integer.MAX_VALUE, true, i == 0 ? 66 : 50).start();
        }
        Thread.sleep(300);
        assertTrue(nodes.values().stream().allMatch(n -> n.genesis() == null));
        assertTrue(signers.contains(members.get(1).getId()));
        assertFalse(signers.contains(members.getFirst().getId()));

        nodes.get(0).stop();
        new Node(0, 4).start();
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> nodes.get(1).fixed(nodes.get(0))));
        nodes.get(0).stop();
        new Node(0, 4, directory.toFile(), Integer.MAX_VALUE, true, 66).start();
        assertFounded(nodes.values());
    }

    /** What the settings do not show: one makes another block of the same joins, as another build may */
    @Test
    public void aFounderThatMakesAnotherBlock() {
        for (int i = 0; i < 4; i++) {
            var node = new Node(i, 4);
            node.odd = i == 0;
            node.start();
        }
        assertFounded(nodes.values());
        assertEquals(0, nodes.get(0).genesis().block.getGenesis().getInitializeCount());
    }

    /** There is no quorum for either block */
    @Test
    public void halfOfTheFoundersMakeAnotherBlock() throws Exception {
        for (int i = 0; i < 4; i++) {
            var node = new Node(i, 4);
            node.odd = i < 2;
            node.start();
        }
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> votes.size() == 4));
        Thread.sleep(300);
        assertTrue(nodes.values().stream().allMatch(n -> n.genesis() == null));
    }

    /** It would not know after a restart what it has signed */
    @Test
    public void aFounderWithoutAStoreSignsNothing() throws Exception {
        for (int i = 0; i < 3; i++) {
            new Node(i, 4).start();
        }
        new Node(3, 4, null, Integer.MAX_VALUE, true).start();
        Thread.sleep(300);
        assertTrue(nodes.values().stream().allMatch(n -> n.genesis() == null));
        assertEquals(FoundingAnswer.getDefaultInstance().getVote(), nodes.get(3).ask().getVote());
        assertTrue(nodes.get(3)
                        .ask()
                        .getJoinsList()
                        .stream()
                        .flatMap(j -> j.getCountersignaturesList().stream())
                        .noneMatch(c -> Digest.from(c.getId()).equals(members.get(3).getId())));
    }

    /** It shows one join to some, and another to the others. The one that two of the correct founders see first is fixed */
    @ParameterizedTest
    @ValueSource(ints = { 1, 2 })
    public void aFounderWithTwoJoins(int first) {
        var founding = founding(4);
        var faulty = members.get(3);
        var one = join(faulty, founding);
        var two = join(faulty, founding);
        var forger = new Node(3, 4);
        forger.faulty = true;
        forger.lies = (to, _) -> FoundingAnswer.newBuilder()
                                               .addJoins(FoundingJoin.newBuilder()
                                                                  .setJoin(to < first ? one : two)
                                                                  .addCountersignatures(
                                                                  countersignature(faulty, faulty, to < first ? one : two,
                                                                                   founding)))
                                            .build();
        for (int i = 0; i < 3; i++) {
            var node = new Node(i, 4);
            // each sees the join of the forger before those that the others pass on
            node.unreachable.addAll(Set.of(0, 1, 2));
            node.start();
        }
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> IntStream.range(0, 3)
                                                                         .allMatch(i -> nodes.get(i)
                                                                                             .joinsOf(forger)
                                                                                             .size() == 1)));
        IntStream.range(0, 3).forEach(i -> nodes.get(i).unreachable.clear());
        // Two of the correct founders and itself have countersigned the same
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> IntStream.range(0, 3)
                                                                         .allMatch(i -> nodes.get(i).fixed(forger))));
        forger.lies = (_, _) -> FoundingAnswer.getDefaultInstance();
        assertFounded(List.of(nodes.get(0), nodes.get(1), nodes.get(2)));
        assertTrue(nodes.get(0).genesis().block.getGenesis().getInitialView().getJoinsList().contains(first == 1 ? two : one));
    }

    /** Each of the others gets another join of it, and countersigns that. None can be fixed, so there is no genesis */
    @Test
    public void aFounderWithAJoinForEach() throws Exception {
        var founding = founding(4);
        var faulty = members.get(3);
        var joins = IntStream.range(0, 3).mapToObj(_ -> join(faulty, founding)).toList();
        var forger = new Node(3, 4);
        forger.faulty = true;
        forger.lies = (to, _) -> answerWith(joins.get(to), countersignature(faulty, faulty, joins.get(to), founding));
        for (int i = 0; i < 3; i++) {
            var node = new Node(i, 4);
            // each sees the join that is for it before those that the others pass on
            node.unreachable.addAll(Set.of(0, 1, 2));
            node.start();
        }
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> IntStream.range(0, 3)
                                                                         .allMatch(i -> nodes.get(i)
                                                                                             .joinsOf(forger)
                                                                                             .size() == 1)));
        IntStream.range(0, 3).forEach(i -> nodes.get(i).unreachable.clear());
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> IntStream.range(0, 3)
                                                                         .allMatch(i -> nodes.get(i)
                                                                                             .joinsOf(forger)
                                                                                             .size() == 3)));
        Thread.sleep(300);
        assertTrue(IntStream.range(0, 3).noneMatch(i -> nodes.get(i).fixed(forger)));
        assertTrue(votes.isEmpty());
    }

    /** A faulty founder passes on the join of another with other events of its key, and the others get that first */
    @Test
    public void aJoinWithOtherEvents() throws Exception {
        var founding = founding(4);
        var faulty = members.get(3);
        for (int i = 0; i < 4; i++) {
            new Node(i, 4);
        }
        var victim = nodes.get(2);
        var forger = nodes.get(3);
        nodes.get(0).unreachable.add(2);
        nodes.get(1).unreachable.add(2);
        forger.faulty = true;
        var sent = ConcurrentHashMap.<Integer>newKeySet();
        forger.lies = (to, answer) -> {
            var lie = answer.toBuilder().clearJoins();
            answer.getJoinsList().forEach(j -> {
                if (!founderOf(j).equals(members.get(2).getId())) {
                    lie.addJoins(j);
                    return;
                }
                var altered = j.getJoin()
                               .toBuilder()
                               .setKerl(KERL_.newBuilder().addEvents(KeyEventWithAttachments.getDefaultInstance()))
                               .build();
                lie.addJoins(j.toBuilder()
                              .setJoin(altered)
                              .addCountersignatures(countersignature(faulty, members.get(2), altered, founding)));
                sent.add(to);
            });
            return lie.build();
        };
        nodes.values().forEach(Node::start);
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> sent.containsAll(Set.of(0, 1))));
        Thread.sleep(100);
        assertTrue(nodes.get(0).joinsOf(victim).isEmpty());
        assertTrue(nodes.get(1).joinsOf(victim).isEmpty());

        nodes.get(0).unreachable.clear();
        nodes.get(1).unreachable.clear();
        assertFounded(List.of(nodes.get(0), nodes.get(1), nodes.get(2)));
        assertTrue(victim.genesis()
                         .block.getGenesis()
                               .getInitialView()
                               .getJoinsList()
                               .stream()
                               .noneMatch(j -> j.getKerl().getEventsCount() > 0));
    }

    /** The answers of those that took it in would be too large for the transport, and nothing could be passed on */
    @Test
    public void aJoinThatIsTooLarge() throws Exception {
        var founding = founding(4);
        var faulty = members.get(3);
        var large = join(faulty, founding).toBuilder()
                                          .setKerl(KERL_.newBuilder().setUnknownFields(
                                          padding(GenesisExchange.MAX_JOINS)))
                                          .build();
        var forger = new Node(3, 4);
        forger.faulty = true;
        forger.lies = (_, _) -> answerWith(large, countersignature(faulty, faulty, large, founding));
        for (int i = 0; i < 3; i++) {
            new Node(i, 4).start();
        }
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> IntStream.range(0, 3).allMatch(
        i -> IntStream.range(0, 3).allMatch(j -> nodes.get(i).fixed(nodes.get(j))))));
        Thread.sleep(100);
        assertTrue(IntStream.range(0, 3).allMatch(i -> nodes.get(i).joinsOf(forger).isEmpty()));
    }

    /** It is passed on and kept as it came. No answer of those that keep it could have the join, or none at all get through */
    @Test
    public void aCountersignatureThatIsTooLarge() {
        var founding = founding(4);
        var faulty = members.get(3);
        for (int i = 0; i < 4; i++) {
            new Node(i, 4);
        }
        var forger = nodes.get(3);
        forger.faulty = true;
        forger.lies = (_, answer) -> {
            var lie = answer.toBuilder().clearJoins();
            answer.getJoinsList().forEach(j -> lie.addJoins(
            FoundingJoin.newBuilder()
                        .setJoin(j.getJoin())
                        .addAllCountersignatures(j.getCountersignaturesList()
                                                  .stream()
                                                  .filter(c -> !c.getId().equals(faulty.getId().toDigeste()))
                                                  .toList())
                        .addCountersignatures(countersignature(faulty, member(founderOf(j)), j.getJoin(), founding)
                                              .toBuilder()
                                              .setUnknownFields(padding(GenesisExchange.MAX_JOINS)))));
            return lie.addAllJoins(answer.getJoinsList().stream().filter(j -> founderOf(j).equals(faulty.getId())).toList())
                      .build();
        };
        nodes.values().forEach(Node::start);
        assertFounded(List.of(nodes.get(0), nodes.get(1), nodes.get(2)));
    }

    /** Each of them becomes a transaction, and the genesis would be much larger than the join */
    @Test
    public void aJoinWithTooManyEvents() throws Exception {
        var founding = founding(4);
        var faulty = members.get(3);
        var lengthy = join(faulty, founding).toBuilder()
                                          .setKerl(KERL_.newBuilder()
                                                        .addAllEvents(Collections.nCopies(GenesisExchange.MAX_EVENTS,
                                                                                          KeyEventWithAttachments.getDefaultInstance())))
                                          .build();
        var forger = new Node(3, 4);
        forger.faulty = true;
        forger.lies = (_, _) -> answerWith(lengthy, countersignature(faulty, faulty, lengthy, founding));
        for (int i = 0; i < 3; i++) {
            new Node(i, 4).start();
        }
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> IntStream.range(0, 3).allMatch(
        i -> IntStream.range(0, 3).allMatch(j -> nodes.get(i).fixed(nodes.get(j))))));
        Thread.sleep(100);
        assertTrue(IntStream.range(0, 3).allMatch(i -> nodes.get(i).joinsOf(forger).isEmpty()));
    }

    /** How far the others are must be heard, however large the genesis is */
    @Test
    public void theGenesisIsNotSentToThoseThatHaveIt() {
        start(4);
        assertFounded(nodes.values());
        var genesis = nodes.get(0).genesis();
        var query = FoundingQuery.newBuilder().setFounding(founding(4).digest(ALGO).toDigeste());
        var from = members.get(1).getId();
        assertTrue(nodes.get(0).exchange.answer(query.build(), from).hasAccepted());
        var answer = nodes.get(0).exchange.answer(query.setGenesis(genesis.hash.toDigeste()).build(), from);
        assertFalse(answer.hasAccepted());
        assertEquals(genesis.hash.toDigeste(), answer.getGenesis());
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> nodes.values()
                                                                     .stream()
                                                                     .allMatch(n -> n.exchange.onset()
                                                                     == GenesisExchange.Onset.GENESIS)));
    }

    /**
     * What the others say of themselves decides whether a founder that comes late goes on from the genesis: -1 is nothing,
     * -2 that it has no genesis, and else its latest checkpoint
     */
    @ParameterizedTest
    @CsvSource({ "0,0,0,GENESIS", "0,0,-1,GENESIS", "0,0,100,GENESIS", "0,0,-2,GENESIS", "1,1,1,GENESIS", "1,1,-1,GENESIS", "1,100,-1,UNKNOWN", "0,100,-1,UNKNOWN",
                 "0,100,-2,UNKNOWN", "0,-2,-2,UNKNOWN", "0,-1,-1,UNKNOWN", "100,100,-1,PAST", "100,100,0,PAST",
                 "100,-2,-2,UNKNOWN" })
    public void goesOnFromTheGenesisWhileItCan(long one, long two, long three, GenesisExchange.Onset expected)
    throws Exception {
        start(4);
        assertFounded(nodes.values());
        var late = late(List.of(one, two, three));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> late.genesis() != null));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> late.exchange.onset() == expected),
                   () -> late.exchange.onset().toString());
        if (expected == GenesisExchange.Onset.UNKNOWN) {
            assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> IntStream.range(1, 4)
                                                                             .allMatch(i -> asked.getOrDefault(i, 0) > 2)));
            for (int i = 0; i < 100; i++) {
                assertEquals(expected, late.exchange.onset());
                Thread.sleep(1);
            }
        }
    }

    /** What the others said before this one was cut off is not how far they are now */
    @Test
    public void forgetsHowFarTheOthersWere() {
        start(4);
        assertFounded(nodes.values());
        var late = late(List.of(0L, 0L, 0L));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> late.exchange.onset() == GenesisExchange.Onset.GENESIS));
        late.cut = true;
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> late.exchange.onset() == GenesisExchange.Onset.UNKNOWN));
    }

    /** An answer counts until the next, and that may take long */
    @Test
    public void anOldAnswerTellsNothing() {
        start(4);
        assertFounded(nodes.values());
        var late = late(List.of(0L, 0L, 0L));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> late.exchange.onset() == GenesisExchange.Onset.GENESIS));
        late.exchange.stop();
        var genesis = late.genesis().certifiedBlock;
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> late.exchange.onset() == GenesisExchange.Onset.UNKNOWN));
        assertEquals(genesis, late.genesis().certifiedBlock);
    }

    private Member member(Digest id) {
        return members.stream().filter(m -> m.getId().equals(id)).findFirst().orElseThrow();
    }

    private Node late(List<Long> checkpoints) {
        var genesis = nodes.get(0).genesis().certifiedBlock;
        nodes.get(0).stop();
        for (int i = 1; i < 4; i++) {
            var checkpoint = checkpoints.get(i - 1);
            var index = i;
            nodes.get(i).faulty = true;
            nodes.get(i).lies = (to, _) -> {
                asked.merge(to * 10 + index, 1, Integer::sum);
                if (checkpoint == -1) {
                    throw new IllegalStateException("no answer");
                }
                return checkpoint == -2 ? FoundingAnswer.getDefaultInstance() : FoundingAnswer.newBuilder()
                                                                                              .setAccepted(genesis)
                                                                                              .setCheckpoint(checkpoint)
                                                                                              .build();
            };
        }
        var late = new Node(0, 4, new File(directory.toFile(), "late"), Integer.MAX_VALUE, true);
        late.faulty = true; // it does not know what it has signed before
        late.start();
        return late;
    }

    private static UnknownFieldSet padding(int size) {
        return UnknownFieldSet.newBuilder()
                              .addField(1000, UnknownFieldSet.Field.newBuilder()
                                                                   .addLengthDelimited(ByteString.copyFrom(new byte[size]))
                                                                   .build())
                              .build();
    }

    private static FoundingAnswer answerWith(Join join, Certification... by) {
        return FoundingAnswer.newBuilder()
                             .addJoins(FoundingJoin.newBuilder().setJoin(join).addAllCountersignatures(List.of(by)))
                             .build();
    }

    private static Digest founderOf(FoundingJoin join) {
        return Digest.from(join.getJoin().getMember().getVm().getId());
    }

    @Test
    public void aJoinThatItsFounderHasNotCountersigned() throws Exception {
        var founding = founding(4);
        var founder = members.get(3);
        var join = join(founder, founding); // which has the signatures of the founder in it
        var forged = countersignature(members.get(2), founder, join, founding).toBuilder()
                                                                              .setId(founder.getId().toDigeste())
                                                                              .build();
        var node = new Node(0, 4);
        node.start();
        node.exchange.adopt(members.get(2).getId(),
                            answerWith(join, forged, countersignature(members.get(2), founder, join, founding)),
                            System.nanoTime());
        assertEquals(List.of(), node.joinsOf(new Node(3, 4)));
    }

    /** Without the key the founder's units have no value for the vote on timing units */
    @Test
    public void aJoinWithoutAValueKey() throws Exception {
        var founding = founding(4);
        var join = join(members.get(3), founding).toBuilder();
        var vm = join.getMember().getVm().toBuilder().clearValueKey().clearValueKeyProof().build();
        join.getMemberBuilder().setVm(vm).setSignature(members.get(3).sign(vm.toByteString()).toSig());
        assertNotCountersigned(join, founding);
    }

    /** The third founder says that it and the fourth have countersigned the join of the fourth */
    private void assertNotCountersigned(Join.Builder forged, Founding founding) throws Exception {
        for (int i = 0; i < 3; i++) {
            new Node(i, 4).start();
        }
        var forger = nodes.get(2);
        forger.faulty = true;
        forger.lies = (_, answer) -> answer.toBuilder()
                                           .addJoins(FoundingJoin.newBuilder()
                                                                 .setJoin(forged)
                                                                 .addCountersignatures(
                                                                 countersignature(members.get(2), members.get(3),
                                                                                  forged.build(), founding))
                                                                 .addCountersignatures(
                                                                 countersignature(members.get(3), members.get(3),
                                                                                  forged.build(), founding)))
                                           .build();
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> IntStream.range(0, 2).noneMatch(
        i -> nodes.get(i).ask().getJoinsList().stream().noneMatch(j -> j.getJoin().equals(forged.build())))));
        Thread.sleep(300);
        for (int i = 0; i < 2; i++) {
            var joins = nodes.get(i).ask().getJoinsList().stream().filter(j -> j.getJoin().equals(forged.build())).toList();
            assertEquals(1, joins.size(), "the genesis is made, so the join was fixed");
            assertEquals(2, joins.getFirst().getCountersignaturesCount(), "countersigned the join");
        }
    }

    /** One that is faulty can say what it likes. More than can be faulty have seen it */
    @Test
    public void takesAGenesisOnTheWordOfMoreThanCanBeFaulty() throws Exception {
        start(4);
        assertFounded(nodes.values());
        var genesis = nodes.get(0).genesis().certifiedBlock.toBuilder().clearCertifications().build();
        nodes.values().forEach(Node::stop);

        var late = new Node(0, 4, new File(directory.toFile(), "late"), Integer.MAX_VALUE, true);
        late.start();
        late.exchange.adopt(members.get(1).getId(), FoundingAnswer.newBuilder().setAccepted(genesis).build(), System.nanoTime());
        late.exchange.adopt(members.get(1).getId(), FoundingAnswer.newBuilder().setAccepted(genesis).build(), System.nanoTime());
        assertNull(late.genesis());
        late.exchange.adopt(members.get(2).getId(), FoundingAnswer.newBuilder().setAccepted(genesis).build(), System.nanoTime());
        assertNotNull(late.genesis());
    }

    /** The first to report it can be the faulty one. Those that know the founders can then still check what the other said */
    @Test
    public void keepsTheCertificationsOfAllThatReportAGenesis() throws Exception {
        start(4);
        assertFounded(nodes.values());
        var genesis = nodes.get(0).genesis().certifiedBlock;
        nodes.values().forEach(Node::stop);

        // this member can verify neither
        var one = genesis.toBuilder().clearCertifications();
        var two = genesis.toBuilder().clearCertifications();
        for (var founder : founding(4).founders()) {
            one.addCertifications(Certification.newBuilder().setId(founder.toDigeste()).setSignature(
            members.get(1).sign("one").toSig()));
            two.addCertifications(Certification.newBuilder().setId(founder.toDigeste()).setSignature(
            members.get(2).sign("two").toSig()));
        }
        var expected = Stream.concat(one.getCertificationsList().stream(), two.getCertificationsList().stream())
                             .collect(Collectors.toSet());
        one.addCertifications(one.getCertifications(0).toBuilder().setSignature(members.get(1).sign("again").toSig()));
        two.addCertifications(two.getCertifications(0).toBuilder().setId(ALGO.getLast().toDigeste()));

        var late = new Node(0, 4, new File(directory.toFile(), "late"), Integer.MAX_VALUE, true);
        late.start();
        late.exchange.adopt(members.get(1).getId(), FoundingAnswer.newBuilder().setAccepted(one).build(), System.nanoTime());
        late.exchange.adopt(members.get(2).getId(), FoundingAnswer.newBuilder().setAccepted(two).build(), System.nanoTime());
        assertEquals(expected, Set.copyOf(late.genesis().certifiedBlock.getCertificationsList()));
    }

    @Test
    public void takesNoGenesisOfAnEarlierFounding() {
        start(4);
        assertFounded(nodes.values());
        var earlier = nodes.get(0).genesis();
        nodes.values().forEach(Node::stop);
        taken.clear();

        nonce = ALGO.getLast();
        var node = new Node(0, 4);
        node.start();
        for (int i = 1; i < 4; i++) {
            node.exchange.adopt(members.get(i).getId(),
                                FoundingAnswer.newBuilder().setAccepted(earlier.certifiedBlock).build(), System.nanoTime());
        }
        node.exchange.heard(earlier);
        assertNull(node.genesis());
    }

    /** The body is not the one that was certified */
    @Test
    public void takesNoForgedGenesis() {
        start(4);
        assertFounded(nodes.values());
        var forged = nodes.get(0).genesis().certifiedBlock.toBuilder();
        forged.getBlockBuilder().getGenesisBuilder().addInitialize(Transaction.getDefaultInstance());
        nodes.values().forEach(Node::stop);

        var late = new Node(0, 4, new File(directory.toFile(), "late"), Integer.MAX_VALUE, true);
        late.start();
        for (int i = 1; i < 4; i++) {
            late.exchange.adopt(members.get(i).getId(), FoundingAnswer.newBuilder().setAccepted(forged).build(), System.nanoTime());
        }
        late.exchange.heard(new HashedCertifiedBlock(ALGO, forged.build()));
        assertNull(late.genesis());
    }

    private Digest nonce = ALGO.getOrigin();

    private void start(int founders) {
        for (int i = 0; i < founders; i++) {
            new Node(i, founders).start();
        }
    }

    private void assertFounded(Collection<Node> founders) {
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 1, () -> founders.stream().allMatch(n -> n.genesis() != null)),
                   () -> founders.stream().map(n -> n.exchange.toString()).toList().toString());
        founders.forEach(n -> taken.add(n.genesis().hash));
        assertEquals(1, taken.size());
    }

    private Founding founding(int founders) {
        return Founding.of(members.subList(0, founders), settings(50), nonce);
    }

    private static Digest settings(int delta) {
        return Parameters.newBuilder().setCheckpointBlockDelta(delta).settings(_ -> List.of());
    }

    private NextView key(SigningMember member) {
        var pair = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy);
        var pub = bs(pair.getPublic());
        return new NextView(ValueKeysTest.name(ViewMember.newBuilder()
                                      .setId(member.getId().toDigeste())
                                      .setConsensusKey(pub)
                                      .setSignature(member.sign(pub.toByteString()).toSig())).build(), pair,
                            ValueKeysTest.keyOf(member.getId()));
    }

    private Join join(SigningMember member, Founding founding) {
        var vm = key(member).member().toBuilder().setView(founding.digest(ALGO).toDigeste()).build();
        return Join.newBuilder()
                   .setMember(SignedViewMember.newBuilder()
                                              .setVm(vm)
                                              .setSignature(member.sign(vm.toByteString()).toSig()))
                   .build();
    }

    private static Certification countersignature(SigningMember by, Member founder, Join join, Founding founding) {
        var signed = Countersigned.newBuilder()
                                  .setPurpose("the join of a founder")
                                  .setFounding(founding.digest(ALGO).toDigeste())
                                  .setFounder(founder.getId().toDigeste())
                                  .setJoin(ALGO.digest(join.toByteString()).toDigeste())
                                  .build();
        return Certification.newBuilder()
                            .setId(by.getId().toDigeste())
                            .setSignature(by.sign(signed.toByteString()).toSig())
                            .build();
    }

    /** As a member that is known from its key event log only. One with its own keys takes what it signed before, too */
    private static class WithPresentKeys extends ControlledIdentifierMember {
        private WithPresentKeys(ControlledIdentifierMember member) {
            super(member.getIdentifier());
        }

        @Override
        public boolean verify(JohnHancock signature, InputStream message) {
            return new Verifier.DefaultVerifier(getIdentifier().getKeys()).verify(signature, message);
        }
    }

    private interface Lie {
        FoundingAnswer of(int to, FoundingAnswer answer);
    }

    private class Node {
        private final    DynamicContextImpl<Member> context     = new DynamicContextImpl<>(ALGO.getOrigin(), 9, 0.2, 3);
        private final    GenesisExchange            exchange;
        private final    int                        index;
        private final    Set<Integer>               unreachable = ConcurrentHashMap.newKeySet();
        private volatile boolean                    cut;
        private volatile boolean                    failed;
        private volatile boolean                    faulty;
        private volatile Lie                        lies        = (_, answer) -> answer;
        private volatile boolean                    odd;
        private volatile boolean                    stopped;

        private Node(int index, int founders) {
            this(index, founders, directory.toFile(), Integer.MAX_VALUE, true);
        }

        private Node(int index, int founders, File home, int steps, boolean kept) {
            this(index, founders, home, steps, kept, 50);
        }

        /** Which stops when it is about to say something for the given time */
        private Node(int index, int founders, File home, int steps, boolean kept, int delta) {
            this.index = index;
            var member = members.get(index);
            members.subList(0, founders).forEach(context::activate);
            var blocks = home == null ? null : new File(home, "member-" + index);
            if (blocks != null) {
                home.mkdirs();
            }
            var params = Parameters.newBuilder()
                                   .setCheckpointBlockDelta(delta)
                                   .setGossipDuration(Duration.ofMillis(2))
                                   .setMvBuilder(new MvStoreBuilder().setFileName(blocks))
                                   .setFounding(founding(founders))
                                   .build(RuntimeParameters.newBuilder()
                                                           .setContext(context)
                                                           .setMember(member)
                                                           .setGenesisData(joins -> odd && !joins.isEmpty()
                                                                                    ? List.of(
                                                           Transaction.getDefaultInstance()) : List.of())
                                                           .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                           .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                           .build());
            var records = new ConsensusRecords(blocks) {
                private int step;

                @Override
                synchronized void keep(Digest founding, FoundingRecord record) {
                    var last = ++step == steps;
                    if (!last || kept) {
                        super.keep(founding, record);
                    }
                    if (last) {
                        throw new IllegalStateException("The test stops this member");
                    }
                }
            };
            exchange = new GenesisExchange(params, records, network(), scheduler, () -> key(member), () -> {
            }, _ -> failed = true);
            nodes.put(index, this);
        }

        private void start() {
            exchange.start();
        }

        private void knowPresentKeysOf(int... founders) {
            for (var i : founders) {
                var member = members.get(i);
                context.remove(member); // or the one that is there stays
                context.activate(new WithPresentKeys((ControlledIdentifierMember) member));
                assertInstanceOf(WithPresentKeys.class, context.getMember(member.getId()));
            }
        }

        private void stop() {
            stopped = true;
            exchange.stop();
        }

        private HashedCertifiedBlock genesis() {
            return exchange.genesis().orElse(null);
        }

        private FoundingAnswer ask() {
            return exchange.answer(FoundingQuery.newBuilder().setFounding(founding(4).digest(ALGO).toDigeste()).build(),
                                   members.get(index).getId());
        }

        private List<FoundingJoin> joinsOf(Node founder) {
            return ask().getJoinsList()
                        .stream()
                        .filter(j -> founderOf(j).equals(members.get(founder.index).getId()))
                        .toList();
        }

        private boolean fixed(Node founder) {
            return genesis() != null || ask().getJoinsList()
                                             .stream()
                                             .anyMatch(j -> Digest.from(j.getJoin().getMember().getVm().getId())
                                                                  .equals(members.get(founder.index).getId())
                                             && j.getCountersignaturesCount() >= 3);
        }

        @SuppressWarnings("unchecked")
        private CommonCommunications<Terminal, ?> network() {
            var comm = (CommonCommunications<Terminal, ?>) mock(CommonCommunications.class);
            when(comm.connect(any())).thenAnswer(connect -> {
                var to = members.indexOf(connect.getArgument(0, Member.class));
                var client = mock(Terminal.class);
                when(client.found(any())).thenAnswer(ask -> {
                    var other = nodes.get(to);
                    if (other == null || other.stopped || other.failed || stopped || cut || other.cut
                    || unreachable.contains(to)) {
                        throw new IllegalStateException("unreachable");
                    }
                    var answer = other.lies.of(index, other.exchange.answer(ask.getArgument(0),
                                                                            members.get(index).getId()));
                    if (answer.getSerializedSize() > 4 * 1024 * 1024) {
                        throw Status.RESOURCE_EXHAUSTED.asRuntimeException(); // as the transport does
                    }
                    return heard(to, answer);
                });
                return client;
            });
            return comm;
        }

        /** All that a correct founder says */
        private FoundingAnswer heard(int from, FoundingAnswer answer) {
            var who = members.get(from).getId();
            var faulty = nodes.get(from).faulty;
            if (answer.hasVote()) {
                signers.add(who);
                votes.computeIfAbsent(who, _ -> ConcurrentHashMap.newKeySet()).add(answer.getVote());
            }
            answer.getJoinsList()
                  .forEach(j -> j.getCountersignaturesList()
                                 .stream()
                                 .filter(c -> !faulty && c.getId().equals(who.toDigeste()))
                                 .peek(_ -> signers.add(who))
                                 .forEach(c -> countersigned.computeIfAbsent(
                                 ALGO.digest(who + "/" + Digest.from(j.getJoin().getMember().getVm().getId()) + "/" + nonce),
                                 _ -> ConcurrentHashMap.newKeySet()).add(ALGO.digest(j.getJoin().toByteString()))));
            return answer;
        }
    }
}
