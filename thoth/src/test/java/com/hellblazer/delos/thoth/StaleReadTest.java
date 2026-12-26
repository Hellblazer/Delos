/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.stereotomy.ControlledIdentifier;
import com.hellblazer.delos.stereotomy.FirstSight.Verdict;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.thoth.exception.DhtException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Reads of the current key state while replicas hold different logs. Each replica answers with the log that it is given
 * here
 */
public class StaleReadTest extends AbstractDhtTest {
    private final Map<KerlDHT, MemKERL>                          answers = new ConcurrentHashMap<>();
    private       MemKERL                                        own;
    private       ControlledIdentifier<SelfAddressingIdentifier> owner;
    private       List<KerlDHT>                                  replicas;
    private final Set<KerlDHT>                                   silent  = ConcurrentHashMap.newKeySet();
    private volatile boolean                                     refusesLogs;

    @BeforeEach
    @Override
    public void before() throws Exception {
        super.before();
        own = new MemKERL(DigestAlgorithm.DEFAULT);
        owner = new StereotomyImpl(new MemKeyStore(), own, seeded(9)).newIdentifier();
        group(3);
        assertEquals(4, context.getRingCount());
        assertEquals(3, context.majority());
        assertEquals(4, replicas.size());
    }

    private void group(int bias) {
        group(bias, getCardinality());
    }

    private void group(int bias, int size) {
        routers.values().forEach(r -> r.close(Duration.ofMillis(1)));
        dhts.values().forEach(d -> d.stop());
        dhts.clear();
        routers.clear();
        // each DHT keeps the members there are when it is made
        prefix = prefix + "-" + bias + "-" + size;
        answers.clear();
        var members = identities.keySet().stream().limit(size).toList();
        context = DynamicContext.newBuilder().setBias(bias).setpByz(0.1).setCardinality(size).build();
        members.forEach(m -> context.activate((Member) m));
        members.forEach(m -> instantiate(m, context, new ConcurrentSkipListMap<>()));
        var slice = context.bftSubset(
        DigestAlgorithm.DEFAULT.digest(owner.getIdentifier().toIdent().toByteString()));
        replicas = new ArrayList<>();
        slice.forEach(m -> replicas.add(dhts.get(m)));

        routers.values().forEach(r -> r.start());
        dhts.values().forEach(d -> d.start(Duration.ofHours(1)));
    }

    /** The write is done with three of four, and one of these says that it has only the old log */
    @Test
    public void aReadGivesTheNewStateWhileAReplicaLags() {
        var old = copy();
        owner.rotate();
        var rotated = copy();
        give(old, old, rotated, rotated);
        for (var reader : dhts.values()) {
            assertEquals(state(rotated), read(reader));
        }
    }

    @Test
    public void aReplicaThatCannotReadItsLogDoesNotSayThatItIsUnknown() {
        var old = copy();
        owner.rotate();
        give(old, old, copy(), copy());
        refusesLogs = true;
        assertThrows(DhtException.class, () -> read(dhts.firstEntry().getValue()));
        for (var replica : replicas) {
            assertThrows(DhtException.class, () -> replica.asKERL().kerl(owner.getIdentifier()));
        }
    }

    @Test
    public void ofConflictingRotationsTheStoredOneOrNone() throws Exception {
        var thief = new Controller();
        thief.rotateToOtherKeys();
        owner.rotate();
        var stored = copy();
        give(thief.kerl, thief.kerl, stored, stored);
        for (var reader : dhts.values()) {
            assertThrows(DhtException.class, () -> read(reader));
        }
        give(thief.kerl, stored, stored, stored);
        for (var reader : dhts.values()) {
            assertEquals(state(stored), read(reader));
        }
    }

    /** With 2t + 1 replicas a faulty one and one that lags are a majority */
    @Test
    public void withABiasOfTwoDifferentLogsAreNoAnswer() throws Exception {
        group(2);
        assertEquals(3, replicas.size());
        assertEquals(2, context.majority());
        var old = copy();
        var thief = new Controller();
        thief.rotateToOtherKeys();
        owner.rotate();
        give(thief.kerl, old, copy());
        for (var reader : dhts.values()) {
            assertThrows(DhtException.class, () -> read(reader));
        }
    }

    /** A group with fewer members than a majority of the rings needs all of them */
    @Test
    public void inASmallGroupAllAreAQuorum() {
        for (var size : new int[] { 1, 2, 3 }) {
            group(3, size);
            assertEquals(3, context.majority());
            assertEquals(size, context.quorum());
            var old = copy();
            give(logs(size, old));
            for (var reader : dhts.values()) {
                assertEquals(state(old), read(reader));
                assertEquals(Verdict.TAKE, compare(old));
            }
        }
    }

    /** One that is lost is still a member, so the other one alone is no quorum */
    @Test
    public void aLostMemberCounts() {
        group(3, 2);
        var old = copy();
        give(old, old);
        context.offline(context.allMembers().filter(m -> dhts.get(m) == replicas.get(1)).findFirst().orElseThrow());
        replicas.get(1).stop();
        assertEquals(2, context.quorum());
        assertThrows(DhtException.class, () -> read(replicas.get(0)));
        assertEquals(Verdict.RETRY, replicas.get(0)
                                            .firstSight(Duration.ofSeconds(5))
                                            .compare(owner.getIdentifier(), log(old)));
    }

    /** Of three replicas or fewer none can be faulty, so one that has another log is enough */
    @Test
    public void inASmallGroupOneReplicaCanRefuse() throws Exception {
        var old = copy();
        var thief = new Controller();
        thief.rotateToOtherKeys();
        owner.rotate();
        for (var size : new int[] { 1, 2, 3 }) {
            group(3, size);
            var logs = logs(size, old);
            logs[size - 1] = copy();
            give(logs);
            assertEquals(Verdict.REFUSE, compare(thief.kerl));
        }
    }

    private static MemKERL[] logs(int size, MemKERL log) {
        var logs = new MemKERL[size];
        Arrays.fill(logs, log);
        return logs;
    }

    @Test
    public void anIdentifierThatNoOneHasIsUnknown() {
        assertNull(read(dhts.firstEntry().getValue()));
    }

    @Test
    public void aLogThatNoReplicaContradictsIsTaken() {
        var old = copy();
        assertEquals(Verdict.TAKE, compare(old)); // nobody has it
        owner.rotate();
        give(old, old, old, null);
        assertEquals(Verdict.TAKE, compare(copy()));
        give(copy(), copy(), old, copy());
        assertEquals(Verdict.TAKE, compare(copy()));
        silent.add(replicas.get(0));
        assertEquals(Verdict.TAKE, compare(copy()));
    }

    /** One replica that has the rotation is enough, as only the owner can make it */
    @Test
    public void aLogWithReplacedKeysIsRefused() {
        var old = copy();
        owner.rotate();
        give(old, old, old, copy());
        silent.add(replicas.get(0));
        assertEquals(Verdict.REFUSE, compare(old));
    }

    @Test
    public void aLogIsRefusedIfMoreReplicasThanCanBeFaultyHaveAnother() throws Exception {
        var old = copy();
        var thief = new Controller();
        thief.rotateToOtherKeys();
        owner.rotate();
        give(old, old, copy(), copy());
        assertEquals(Verdict.REFUSE, compare(thief.kerl));
        // a faulty replica alone does not keep the owner out
        give(thief.kerl, old, copy(), copy());
        assertEquals(Verdict.TAKE, compare(copy()));
        // but what it has may be stored if another one does not answer
        silent.add(replicas.get(1));
        assertEquals(Verdict.RETRY, compare(copy()));
    }

    @Test
    public void withoutEnoughAnswersItIsTriedAgain() {
        silent.addAll(replicas.subList(0, 2));
        assertEquals(Verdict.RETRY, compare(copy()));
        silent.clear();
        var asked = dhts.firstEntry().getValue();
        asked.stop();
        assertEquals(Verdict.RETRY, asked.firstSight(Duration.ofSeconds(5)).compare(owner.getIdentifier(), log(copy())));
    }

    @Test
    public void aLogOfAnotherOrNoneIsRefused() {
        var check = dhts.firstEntry().getValue().firstSight(Duration.ofSeconds(5));
        assertEquals(Verdict.REFUSE, check.compare(owner.getIdentifier(), KERL_.getDefaultInstance()));
        var other = identities.values().iterator().next().getIdentifier();
        assertEquals(Verdict.REFUSE, check.compare(other, log(copy())));
    }

    /** One faulty replica and one that lags would hide a stored rotation */
    @Test
    public void withABiasOfTwoNothingIsCompared() {
        group(2);
        assertThrows(IllegalStateException.class,
                     () -> dhts.firstEntry().getValue().firstSight(Duration.ofSeconds(5)));
    }

    /** @return what every member says of the log */
    private Verdict compare(MemKERL presented) {
        var verdicts = dhts.values()
                           .stream()
                           .map(d -> d.firstSight(Duration.ofSeconds(5))
                                      .compare(owner.getIdentifier(), log(presented)))
                           .distinct()
                           .toList();
        assertEquals(1, verdicts.size(), verdicts::toString);
        return verdicts.getFirst();
    }

    private KERL_ log(MemKERL of) {
        var log = KERL_.newBuilder();
        of.kerl(owner.getIdentifier()).stream().map(KERL.EventWithAttachments::toKeyEvente).forEach(log::addEvents);
        return log.build();
    }

    @Override
    protected BiFunction<KerlDHT, KERL.AppendKERL, KERL.AppendKERL> wrap() {
        return (dht, kerl) -> (KERL.AppendKERL) Proxy.newProxyInstance(getClass().getClassLoader(),
                                                                       new Class<?>[] { KERL.AppendKERL.class },
                                                                       (_, method, args) -> {
            var ofIdentifier = args != null && args.length == 1 && args[0] instanceof Identifier;
            if (ofIdentifier && method.getName().equals("kerl") && (refusesLogs || silent.contains(dht))) {
                throw new IllegalStateException("refused");
            }
            var given = answers.get(dht);
            try {
                return method.invoke(ofIdentifier && given != null ? given : kerl, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    /** Has the keys of the owner, up to the next ones */
    private class Controller {
        private final SecureRandom                                   entropy = seeded(9);
        private final MemKERL                                        kerl    = new MemKERL(DigestAlgorithm.DEFAULT);
        private final ControlledIdentifier<SelfAddressingIdentifier> id      = new StereotomyImpl(new MemKeyStore(),
                                                                                                  kerl,
                                                                                                  entropy).newIdentifier();

        private Controller() throws Exception {
            assertEquals(owner.getIdentifier(), id.getIdentifier());
        }

        private void rotateToOtherKeys() {
            entropy.setSeed(new byte[] { 1 });
            id.rotate();
        }
    }

    private static SecureRandom seeded(int seed) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { (byte) seed });
        return entropy;
    }

    private MemKERL copy() {
        var copy = new MemKERL(DigestAlgorithm.DEFAULT);
        own.kerl(owner.getIdentifier()).forEach(e -> copy.append(e.event()));
        return copy;
    }

    private void give(MemKERL... logs) {
        for (int i = 0; i < logs.length; i++) {
            if (logs[i] == null) {
                answers.remove(replicas.get(i));
            } else {
                answers.put(replicas.get(i), logs[i]);
            }
        }
    }

    private KeyState read(KerlDHT reader) {
        return reader.asKERL().getKeyState(owner.getIdentifier());
    }

    private KeyState state(MemKERL log) {
        return log.getKeyState(owner.getIdentifier());
    }
}
