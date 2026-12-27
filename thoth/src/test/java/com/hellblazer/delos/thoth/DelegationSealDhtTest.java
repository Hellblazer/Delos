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
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.Seal.EventSeal;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.db.UniKERLDirectPooled;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.processing.Delegations;
import com.hellblazer.delos.thoth.exception.DhtException;
import com.hellblazer.delos.utils.Utils;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The delegator and the delegate have different replicas, so those of the delegate ask for the seals
 *
 * @author hal.hildebrand
 */
public class DelegationSealDhtTest extends AbstractDhtTest {
    private static final DigestAlgorithm ALGORITHM = DigestAlgorithm.DEFAULT;

    private List<KERL.AppendKERL> logs;

    protected int getBias() {
        return 2;
    }

    /** More than the rings, so that not every member is a replica of every identifier */
    @Override
    protected int getCardinality() {
        return 7;
    }

    /** Each DHT keeps the members that there are when it is made, so all of them are there before */
    @Override
    protected DynamicContext<Member> newContext() {
        DynamicContext<Member> all = DynamicContext.newBuilder()
                                                   .setpByz(PBYZ)
                                                   .setBias(getBias())
                                                   .setCardinality(getCardinality())
                                                   .build();
        identities.keySet().forEach(all::activate);
        return all;
    }

    private static SecureRandom entropy(int seed) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { (byte) seed });
        return entropy;
    }

    private static InteractionSpecification.Builder sealOf(KeyEvent event) {
        return InteractionSpecification.newBuilder()
                                       .addAllSeals(List.of(
                                       EventSeal.construct(event.getIdentifier(), event.hash(ALGORITHM),
                                                           event.getSequenceNumber().longValue())));
    }

    private static AttachmentEvent commitment(KeyEvent event, EventCoordinates sealing) {
        return ProtobufEventFactory.INSTANCE.attachment(event, new AttachmentImpl(
        EventSeal.construct(sealing.getIdentifier(), sealing.getDigest(), sealing.getSequenceNumber().longValue())));
    }

    private static MemKeyStore stolen(StereotomyKeyStore keys, KERL log, Identifier identifier) {
        var at = KeyCoordinates.of(
        (EstablishmentEvent) log.getKeyEvent(log.getKeyState(identifier).getLastEstablishmentEvent()), 0);
        var stolen = new MemKeyStore();
        stolen.storeKey(at, keys.getKey(at).orElseThrow());
        stolen.storeNextKey(at, keys.getNextKey(at).orElseThrow());
        keys.getInteractions(identifier).forEach(stolen::storeInteraction); // else it would not follow them
        return stolen;
    }

    private static boolean isAt(KERL log, KeyEvent event) {
        try {
            var state = log.getKeyState(event.getIdentifier());
            return state != null && state.getDigest().equals(event.hash(ALGORITHM));
        } catch (DhtException e) {
            return false; // the replicas do not agree yet
        }
    }

    /** Straight into the store of the member */
    private void write(SigningMember member, List<KeyEvent> events) {
        var url = "jdbc:h2:mem:%s-%s;DB_CLOSE_ON_EXIT=FALSE".formatted(member.getId(), prefix);
        var store = JdbcConnectionPool.create(url, "", "");
        try (var kerl = new UniKERLDirectPooled(store, ALGORITHM, Delegations.NOT_CHECKED).create()) {
            kerl.append(events, List.of());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            store.dispose();
        }
    }

    private List<SigningMember> replicas(Identifier identifier) {
        var holders = context.bftSubset(ALGORITHM.digest(identifier.toIdent().toByteString()));
        return dhts.keySet().stream().filter(holders::contains).toList();
    }

    /**
     * One replica has a false rotation, which had a seal first. The owner's own follows an interaction that this replica
     * refuses therefore, so it only gets both together, and only once it has found the seal, which it does not store
     */
    @Test
    public void aReplicaThatHasAFalseRotationGetsTheOwnersFromTheOthers() throws Exception {
        var keys = new MemKeyStore();
        var log = new MemKERL(ALGORITHM);
        var delegator = new StereotomyImpl(keys, log, entropy(1)).newIdentifier();
        var sealers = replicas(delegator.getIdentifier());
        var delegate = delegator.newIdentifier(IdentifierSpecification.newBuilder());
        var someAreOutside = context.getRingCount() < dhts.size();
        while (someAreOutside && sealers.containsAll(replicas(delegate.getIdentifier()))) {
            delegate = delegator.newIdentifier(IdentifierSpecification.newBuilder());
        }
        var replicas = replicas(delegate.getIdentifier());
        var behind = replicas.stream().filter(m -> !sealers.contains(m)).findFirst().orElseGet(replicas::getFirst);
        var inception = log.getKeyEvent(delegate.getCoordinates());
        var thiefLog = new MemKERL(ALGORITHM);
        log.kerl(delegator.getIdentifier()).forEach(e -> thiefLog.append(e.event()));
        thiefLog.append(inception);
        var stolen = new StereotomyImpl(stolen(keys, log, delegate.getIdentifier()), thiefLog, entropy(2)).controlOf(
        delegate.getIdentifier()).delegateRotate(RotationSpecification.newBuilder());
        delegator.seal(sealOf(stolen));
        delegate.seal(InteractionSpecification.newBuilder());
        var interaction = log.getKeyEvent(log.getKeyState(delegate.getIdentifier()).getCoordinates());
        var own = delegate.delegateRotate(RotationSpecification.newBuilder());
        delegate.commit(own, commitment(own, delegator.seal(sealOf(own))));

        var sealing = log.kerl(delegator.getIdentifier()).stream().map(e -> (KeyEvent) e.event()).toList();
        // before they run, or the one passes the false rotation on to another that has nothing yet
        write(behind, List.of(inception, stolen));
        replicas.stream().filter(m -> !m.equals(behind)).forEach(m -> write(m, List.of(inception, interaction, own)));
        start();
        sealing.forEach(e -> logs.get(0).append(e));

        var url = "jdbc:h2:mem:%s-%s;DB_CLOSE_ON_EXIT=FALSE".formatted(behind.getId(), prefix);
        var store = JdbcConnectionPool.create(url, "", "");
        try (var kerl = new UniKERLDirectPooled(store, ALGORITHM, Delegations.NOT_CHECKED).create()) {
            assertTrue(Utils.waitForCondition(20_000, 50, () -> isAt(kerl, own)));
        } finally {
            store.dispose();
        }
    }

    private void start() {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(dht -> dht.start(Duration.ofMillis(20)));
        logs = new ArrayList<>(dhts.values().stream().map(KerlDHT::asKERL).toList());
    }

    @Test
    public void anOutsiderIsNoDelegate() throws Exception {
        start();
        var delegator = new StereotomyImpl(new MemKeyStore(), logs.get(0), entropy(1)).newIdentifier();
        var outsider = new StereotomyImpl(new MemKeyStore(), logs.get(1), entropy(2));
        var claim = outsider.newDelegatedIdentifier(delegator.getIdentifier(), IdentifierSpecification.newBuilder());

        assertThrows(DhtException.class, () -> logs.get(1).append(claim));
        // the replicas have answered, so none of them has failed
        dhts.values().forEach(dht -> assertEquals(0, dht.getByzantineProvider().getTrackedMemberCount()));
        for (var log : logs) {
            assertNull(log.getKeyState(claim.getIdentifier()));
        }

        // it was no refusal
        delegator.seal(sealOf(claim));
        assertTrue(Utils.waitForCondition(20_000, 50, () -> {
            try {
                return logs.get(1).append(claim) != null;
            } catch (DhtException e) {
                return false;
            }
        }));
        assertTrue(Utils.waitForCondition(20_000, 50, () -> logs.stream().allMatch(l -> isAt(l, claim))));
    }

    @Test
    public void aFalseRotationIsGoneWithItsSeal() throws Exception {
        start();
        var keys = new MemKeyStore();
        var delegator = new StereotomyImpl(keys, logs.get(0), entropy(1)).newIdentifier();
        var delegate = delegator.newIdentifier(IdentifierSpecification.newBuilder());
        var inception = logs.get(0).getKeyEvent(delegate.getCoordinates());
        assertTrue(Utils.waitForCondition(20_000, 50, () -> logs.stream().allMatch(l -> isAt(l, inception))));

        // Someone has the current key of the delegator, and the next one of the delegate
        var thief = new StereotomyImpl(stolen(keys, logs.get(0), delegate.getIdentifier()), logs.get(1),
                                       entropy(2)).controlOf(delegate.getIdentifier());
        var forger = new StereotomyImpl(stolen(keys, logs.get(0), delegator.getIdentifier()), logs.get(1),
                                        entropy(3)).controlOf(delegator.getIdentifier());
        var stolen = thief.delegateRotate(RotationSpecification.newBuilder());
        thief.commit(stolen, commitment(stolen, forger.seal(sealOf(stolen))));
        assertTrue(Utils.waitForCondition(20_000, 50, () -> logs.stream().allMatch(l -> isAt(l, stolen))));
        logs.forEach(l -> assertNotNull(l.getKeyState(stolen.getCoordinates())));

        // The rotation of the delegator takes the seal out, and nothing else has to happen
        delegator.rotate();
        assertTrue(Utils.waitForCondition(20_000, 50, () -> logs.stream().allMatch(l -> isAt(l, inception))));
        for (var log : logs) {
            assertNull(log.getKeyState(stolen.getCoordinates()));
            assertEquals(1, log.kerl(delegate.getIdentifier()).size());
        }

        var own = delegate.delegateRotate(RotationSpecification.newBuilder());
        delegate.commit(own, commitment(own, delegator.seal(sealOf(own))));
        assertTrue(Utils.waitForCondition(20_000, 50, () -> logs.stream().allMatch(l -> isAt(l, own))));
        for (var log : logs) {
            var state = log.getKeyState(own.getCoordinates());
            assertEquals(own.hash(ALGORITHM), state.getDigest(), "the coordinates are those of the false one too");
            assertEquals(List.of(inception.hash(ALGORITHM), own.hash(ALGORITHM)),
                         log.kerl(delegate.getIdentifier()).stream().map(e -> e.event().hash(ALGORITHM)).toList());
        }
        assertTrue(logs.stream().map(l -> l.getKeyState(delegate.getIdentifier())).allMatch(Objects::nonNull));
    }
}
