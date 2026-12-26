/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.cryptography.SigningThreshold;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.stereotomy.ControlledIdentifier;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.db.UniKERLDirectPooled;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachmentAndValidations_;
import com.hellblazer.delos.stereotomy.event.proto.Validation_;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.SelfSigningIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLAdapter;
import com.hellblazer.delos.utils.Utils;
import org.h2.jdbcx.JdbcConnectionPool;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/**
 * A replica that holds an event, but not the log of its validator, keeps a good validation whoever brings another
 *
 * @author hal.hildebrand
 */
public class ValidationConflictsTest extends AbstractDhtTest {
    private static final DigestAlgorithm ALGORITHM = DigestAlgorithm.DEFAULT;

    private static Validations validations(KeyEvent event, EventCoordinates by, JohnHancock signature) {
        return Validations.newBuilder()
                          .setCoordinates(event.getCoordinates().toEventCoords())
                          .addValidations(Validation_.newBuilder()
                                                     .setValidator(by.toEventCoords())
                                                     .setSignature(signature.toSig()))
                          .build();
    }

    private static Digest placement(EventCoordinates coordinates) {
        return ALGORITHM.digest(coordinates.getIdentifier().toIdent().toByteString());
    }

    private static JohnHancock sign(ControlledIdentifier<SelfAddressingIdentifier> by, KeyEvent event) {
        return by.getSigner().sign(event.getSignedBytes());
    }

    @Test
    public void aFalseValidationDoesNotReplaceAGoodOne() throws Exception {
        write(true);
    }

    @Test
    public void aGoodValidationReplacesAFalseOne() throws Exception {
        write(false);
    }

    /** Every holder of the event ends with the good validation, in whatever order the two come */
    private void write(boolean goodFirst) throws Exception {
        routers.values().forEach(r -> r.start());
        // no reconciliation while this runs, so that each replica has only what is written to it
        dhts.values().forEach(dht -> dht.start(Duration.ofDays(1)));
        // each was made when only some of the members were in the context
        var view = new ViewChange(context.asStatic(), context.getId(), List.of(), List.of());
        dhts.values().forEach(dht -> dht.nextView(view));
        var dht = dhts.firstEntry().getValue();
        var validator = stereotomy.newIdentifier();
        var by = validator.getCoordinates();
        var knowing = ((Context<Member>) context).bftSubset(placement(by));
        ControlledIdentifier<SelfAddressingIdentifier> identifier;
        do {
            identifier = stereotomy.newIdentifier();
        } while (knowing.containsAll(((Context<Member>) context).bftSubset(placement(identifier.getCoordinates()))));
        var event = kerl.getKeyEvent(identifier.getCoordinates());
        var holders = ((Context<Member>) context).bftSubset(placement(event.getCoordinates()));
        var good = sign(validator, event);
        var junk = sign(stereotomy.newIdentifier(), event);
        dht.append(List.of(kerl.getKeyEvent(by).toKeyEvent_()));
        dht.append(List.of(event.toKeyEvent_()));

        var stores = new ArrayList<JdbcConnectionPool>();
        try {
            for (var holder : holders) {
                stores.add(JdbcConnectionPool.create(
                "jdbc:h2:mem:%s-%s;DB_CLOSE_ON_EXIT=FALSE".formatted(holder.getId(), prefix), "", ""));
            }
            assertTrue(everywhere(stores, k -> k.getKeyEvent(event.getCoordinates()) != null));
            var first = goodFirst ? good : junk;
            dht.appendValidations(validations(event, by, first));
            assertTrue(everywhere(stores, k -> Map.of(by, first).equals(k.getValidations(event.getCoordinates()))));

            dht.appendValidations(validations(event, by, goodFirst ? junk : good));

            // a conflict is settled after the write
            Thread.sleep(goodFirst ? 1_000 : 0);
            assertTrue(everywhere(stores, k -> Map.of(by, good).equals(k.getValidations(event.getCoordinates()))));
        } finally {
            stores.forEach(JdbcConnectionPool::dispose);
        }
    }

    private boolean everywhere(List<JdbcConnectionPool> stores, Predicate<KERL> has)
    throws Exception {
        return Utils.waitForCondition(20_000, 50, () -> stores.stream().allMatch(store -> {
            try (var replica = new UniKERLDirectPooled(store, ALGORITHM).create()) {
                return has.test(replica);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }));
    }

    /** What a peer sends when it reconciles costs a bounded number of reads at a time, and none without a conflict */
    @Test
    public void whatAPeerSendsIsCheckedWithinABound() {
        var validator = stereotomy.newIdentifier();
        var by = validator.getCoordinates();
        var local = new MemKERL(ALGORITHM);
        var waiting = new ArrayList<Runnable>();
        var conflicts = new ValidationConflicts(local, kerl, waiting::add);
        var items = new ArrayList<KeyEventWithAttachmentAndValidations_>();
        var events = new ArrayList<KeyEvent>();
        for (int i = 0; i < ValidationConflicts.LIMIT + 4; i++) {
            var event = kerl.getKeyEvent(stereotomy.newIdentifier().getCoordinates());
            events.add(event);
            local.append(event);
            items.add(KeyEventWithAttachmentAndValidations_.newBuilder()
                                                           .setEvent(event.toKeyEvent_())
                                                           .setValidations(
                                                           validations(event, by, sign(validator, event)))
                                                           .build());
        }
        assertEquals(items, conflicts.settle(items));
        assertEquals(0, waiting.size(), "nothing is stored, so nothing is in conflict");

        var other = stereotomy.newIdentifier();
        events.forEach(e -> local.appendValidations(e.getCoordinates(), Map.of(by, sign(other, e))));
        for (var now : conflicts.settle(items)) {
            assertTrue(now.hasEvent());
            assertEquals(0, now.getValidations().getValidationsCount());
        }
        assertEquals(ValidationConflicts.LIMIT, waiting.size());
        waiting.forEach(Runnable::run);
        waiting.clear();
        assertEquals(ValidationConflicts.LIMIT, good(local, events, validator));

        // the rest when they come again
        conflicts.settle(items).forEach(now -> assertEquals(0, now.getValidations().getValidationsCount()));
        assertEquals(4, waiting.size());
        waiting.forEach(Runnable::run);
        assertEquals(events.size(), good(local, events, validator));
    }

    /** The validations are stored for the event they come with. What event they say they are for is up to the peer */
    @Test
    public void whatAPeerSaysItsValidationsAreForDoesNotMatter() throws Exception {
        // the store of a member that is not started
        var pool = JdbcConnectionPool.create(
        "jdbc:h2:mem:%s-%s;DB_CLOSE_ON_EXIT=FALSE".formatted(dhts.firstKey().getId(), prefix), "", "");
        var space = new KerlSpace(pool, ALGORITHM.getOrigin(), ALGORITHM);
        try (var local = new UniKERLDirectPooled(pool, ALGORITHM).create()) {
            var validator = stereotomy.newIdentifier();
            var by = validator.getCoordinates();
            var event = kerl.getKeyEvent(stereotomy.newIdentifier().getCoordinates());
            var another = kerl.getKeyEvent(stereotomy.newIdentifier().getCoordinates());
            local.append(event);
            var good = Map.of(by, sign(validator, event));
            local.appendValidations(event.getCoordinates(), good);
            var junk = sign(stereotomy.newIdentifier(), event);

            var conflicts = new ValidationConflicts(local, kerl, Runnable::run);
            for (var named : List.of(event, another)) {
                var item = KeyEventWithAttachmentAndValidations_.newBuilder()
                                                                .setEvent(event.toKeyEvent_())
                                                                .setValidations(validations(named, by, junk))
                                                                .build();
                space.update(conflicts.settle(List.of(item)), local);
                assertEquals(good, local.getValidations(event.getCoordinates()));
            }

            // Two validators that nobody has, which differ only in a sequence number. They must not hide the others
            for (var sequence : List.of(0, 1)) {
                var invented = new SelfSigningIdentifier(
                new JohnHancock(SignatureAlgorithm.DEFAULT, new byte[][] { new byte[64] }, ULong.valueOf(sequence)));
                space.update(List.of(KeyEventWithAttachmentAndValidations_.newBuilder()
                                                                          .setEvent(event.toKeyEvent_())
                                                                          .setValidations(validations(event,
                                                                                                      new EventCoordinates(
                                                                                                      invented,
                                                                                                      ULong.valueOf(0),
                                                                                                      ALGORITHM.getOrigin(),
                                                                                                      "icp"), junk))
                                                                          .build()), local);
            }
            try (var connection = pool.getConnection(); var statement = connection.createStatement();
                 var rows = statement.executeQuery("select count(*) from stereotomy.validation")) {
                assertTrue(rows.next());
                assertEquals(3, rows.getInt(1));
            }
            var again = KeyEventWithAttachmentAndValidations_.newBuilder()
                                                             .setEvent(event.toKeyEvent_())
                                                             .setValidations(validations(event, by, junk))
                                                             .build();
            space.update(conflicts.settle(List.of(again)), local);
            assertEquals(3, local.getValidations(event.getCoordinates()).size());
            assertEquals(good.get(by), local.getValidations(event.getCoordinates()).get(by));

            // and when the log cannot be read, nothing is known not to be in conflict
            var unreadable = mock(KERL.AppendKERL.class, delegatesTo(local));
            doReturn(null).when(unreadable).getValidations(event.getCoordinates());
            var left = new ValidationConflicts(unreadable, kerl, Runnable::run).settle(List.of(again));
            assertEquals(0, left.getFirst().getValidations().getValidationsCount());
        } finally {
            pool.dispose();
        }
    }

    private static long good(KERL local, List<KeyEvent> events,
                             ControlledIdentifier<SelfAddressingIdentifier> validator) {
        return events.stream()
                     .filter(e -> Map.of(validator.getCoordinates(), sign(validator, e))
                                     .equals(local.getValidations(e.getCoordinates())))
                     .count();
    }

    /** Others may come before the key state of the validator is here, also the stored one again */
    @Test
    public void whatComesMeanwhileDoesNotUndoTheGoodOne() throws Exception {
        var validator = stereotomy.newIdentifier();
        var by = validator.getCoordinates();
        var event = kerl.getKeyEvent(stereotomy.newIdentifier().getCoordinates());
        var good = sign(validator, event);
        var one = sign(stereotomy.newIdentifier(), event);
        var another = sign(stereotomy.newIdentifier(), event);
        for (var stored : List.of(one, another)) {
            var local = new MemKERL(ALGORITHM);
            local.append(event);
            local.appendValidations(event.getCoordinates(), Map.of(by, stored));
            var waiting = new ArrayList<Runnable>();
            var conflicts = new ValidationConflicts(local, kerl, waiting::add);

            var again = conflicts.settle(validations(event, by, stored));
            conflicts.settle(validations(event, by, good));
            conflicts.settle(validations(event, by, stored == one ? another : one));
            assertEquals(2, waiting.size());
            waiting.forEach(Runnable::run);
            assertEquals(good, local.getValidations(event.getCoordinates()).get(by));
            new ProtoKERLAdapter(local).appendValidations(again);
            assertEquals(good, local.getValidations(event.getCoordinates()).get(by));
        }
    }

    /** Two that verify, of a validator with several keys, which are settled at the same time */
    @Test
    public void theLesserOfTwoGoodOnesDoesNotReplaceTheOther() throws Exception {
        var keys = List.of(SignatureAlgorithm.DEFAULT.generateKeyPair(), SignatureAlgorithm.DEFAULT.generateKeyPair());
        var signer = new SignerImpl(keys.stream().map(KeyPair::getPrivate).toList(), ULong.valueOf(0));
        var specification = IdentifierSpecification.newBuilder();
        specification.setKeys(keys.stream().map(KeyPair::getPublic).toList())
                     .setSigningThreshold(SigningThreshold.unweighted(1))
                     .setNextKeys(List.of(SignatureAlgorithm.DEFAULT.generateKeyPair().getPublic()))
                     .setSigner(signer);
        var validator = ProtobufEventFactory.INSTANCE.inception(Identifier.NONE, specification.build());
        var by = validator.getCoordinates();
        var group = new MemKERL(ALGORITHM);
        group.append(validator);
        var event = kerl.getKeyEvent(stereotomy.newIdentifier().getCoordinates());
        var whole = signer.sign(event.getSignedBytes());
        var part = new JohnHancock(whole.getAlgorithm(), new byte[][] { whole.getBytes()[0], {} }, ULong.valueOf(0));
        var local = new MemKERL(ALGORITHM);
        local.append(event);
        local.appendValidations(event.getCoordinates(), Map.of(by, sign(stereotomy.newIdentifier(), event)));

        var waiting = new ArrayList<Runnable>();
        var conflicts = new ValidationConflicts(local, group, waiting::add);
        List.of(whole, part).forEach(s -> conflicts.settle(validations(event, by, s)));
        waiting.forEach(Runnable::run);
        assertEquals(whole, local.getValidations(event.getCoordinates()).get(by));
    }

    /** While the validator can't be read the stored one stays, and the good one can be brought again */
    @Test
    public void theStoredOneStaysWhileTheValidatorIsNotKnown() {
        var validator = stereotomy.newIdentifier();
        var by = validator.getCoordinates();
        var event = kerl.getKeyEvent(stereotomy.newIdentifier().getCoordinates());
        var local = new MemKERL(ALGORITHM);
        local.append(event);
        var stored = Map.of(by, sign(stereotomy.newIdentifier(), event));
        local.appendValidations(event.getCoordinates(), stored);
        var offered = validations(event, by, sign(validator, event));

        new ValidationConflicts(local, new MemKERL(ALGORITHM), Runnable::run).settle(offered);
        assertEquals(stored, local.getValidations(event.getCoordinates()));
        new ValidationConflicts(local, kerl, Runnable::run).settle(offered);
        assertEquals(Map.of(by, sign(validator, event)), local.getValidations(event.getCoordinates()));
    }
}
