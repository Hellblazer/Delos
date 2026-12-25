/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.db.UniKERLDirectPooled;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.proto.Validation_;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLAdapter;
import com.hellblazer.delos.utils.Utils;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbcx.JdbcConnectionPool;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A member that was away while identifiers were written gets those that it holds from the others
 *
 * @author hal.hildebrand
 */
public class ReconciliationTest extends AbstractDhtTest {
    private static final DigestAlgorithm ALGORITHM = DigestAlgorithm.DEFAULT;

    /** Equal answers to every read, byte for byte */
    private static boolean same(ProtoKERLAdapter source, ProtoKERLAdapter replica, List<KeyEvent> events) {
        var identifier = events.getFirst().getIdentifier().toIdent();
        if (!source.getKERL(identifier).equals(replica.getKERL(identifier))) {
            return false;
        }
        return events.stream()
                     .map(e -> e.getCoordinates().toEventCoords())
                     .allMatch(c -> source.getValidations(c).equals(replica.getValidations(c))
                     && source.getAttachment(c).equals(replica.getAttachment(c)));
    }

    @Test
    public void aMemberThatMissedAppendsCatchesUp() throws Exception {
        var absent = dhts.lastKey();
        var present = dhts.firstKey();
        dhts.keySet().stream().filter(m -> !m.equals(absent)).forEach(m -> {
            routers.get(m).start();
            dhts.get(m).start(Duration.ofMillis(50));
        });

        // what a member holds that had every append made to it directly
        try (var reference = new Replica(store("reference-" + prefix));
             var replica = new Replica(store(absent.getId().toString() + "-" + prefix))) {
            var written = write(dhts.get(present), reference.kerl, 24);
            var expected = new ProtoKERLAdapter(reference.kerl);

            var held = written.stream().filter(e -> context.bftSubset(placement(e)).contains(absent)).toList();
            assertFalse(held.isEmpty(), "the absent member holds none of what was written");
            var others = written.stream().filter(e -> !held.contains(e)).toList();

            routers.get(absent).start();
            dhts.get(absent).start(Duration.ofMillis(50));
            var actual = new ProtoKERLAdapter(replica.kerl);

            var caughtUp = Utils.waitForCondition(60_000, 200,
                                                  () -> held.stream().allMatch(e -> same(expected, actual, e)));
            var missing = held.stream().filter(e -> !same(expected, actual, e)).count();
            assertTrue(caughtUp, "%s of the %s identifiers it holds are not as written".formatted(missing, held.size()));
            // and it is sent nothing that it does not hold
            others.forEach(e -> assertEquals(0, actual.getKERL(e.getFirst().getIdentifier().toIdent())
                                                      .getEventsCount()));
        }
    }

    private Digest placement(List<KeyEvent> events) {
        return ALGORITHM.digest(events.getFirst().getIdentifier().toIdent().toByteString());
    }

    private JohnHancock signature(SecureRandom entropy) {
        var signer = new Signer.SignerImpl(SignatureAlgorithm.DEFAULT.generateKeyPair(entropy).getPrivate(), ULong.MIN);
        return signer.sign(ALGORITHM.getOrigin().toDigeste().toByteString());
    }

    private JdbcConnectionPool store(String name) {
        return JdbcConnectionPool.create("jdbc:h2:mem:%s;DB_CLOSE_ON_EXIT=FALSE".formatted(name), "", "");
    }

    /**
     * Write identifiers, each with a rotation, an interaction, a validation and an endorsement, through the DHT, and the
     * same directly into the reference
     */
    private List<List<KeyEvent>> write(KerlDHT dht, KERL.AppendKERL reference, int count) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 16, 38 });
        var validator = identities.values().iterator().next().getCoordinates();
        var written = new ArrayList<List<KeyEvent>>();
        for (int i = 0; i < count; i++) {
            var log = new MemKERL(ALGORITHM);
            var identifier = new StereotomyImpl(new MemKeyStore(), log, entropy).newIdentifier();
            var events = new ArrayList<KeyEvent>();
            events.add(log.getKeyEvent(identifier.getCoordinates()));
            identifier.rotate();
            var rotation = (EstablishmentEvent) log.getKeyEvent(identifier.getCoordinates());
            events.add(rotation);
            identifier.seal(InteractionSpecification.newBuilder());
            events.add(log.getKeyEvent(identifier.getCoordinates()));
            for (var event : events) {
                dht.append(List.of(event.toKeyEvent_()));
                reference.append(event);
            }

            var signature = signature(entropy);
            var validations = Validations.newBuilder()
                                         .setCoordinates(rotation.getCoordinates().toEventCoords())
                                         .addValidations(Validation_.newBuilder()
                                                                    .setValidator(validator.toEventCoords())
                                                                    .setSignature(signature.toSig()))
                                         .build();
            var attachment = new AttachmentImpl(Map.of(0, signature));
            dht.appendValidations(validations);
            dht.appendAttachments(List.of(com.hellblazer.delos.stereotomy.event.proto.AttachmentEvent.newBuilder()
                                                                                                     .setCoordinates(
                                                                                                     rotation.getCoordinates()
                                                                                                             .toEventCoords())
                                                                                                     .setAttachment(
                                                                                                     attachment.toAttachemente())
                                                                                                     .build()));
            reference.appendValidations(rotation.getCoordinates(), Map.of(validator, signature));
            reference.append(List.of(ProtobufEventFactory.INSTANCE.attachment(rotation, attachment)));
            written.add(events);
        }
        return written;
    }

    /** A connection to the key log in a store, created if it is new */
    private static class Replica implements AutoCloseable {
        private final JdbcConnectionPool                  connections;
        private final UniKERLDirectPooled.ClosableKERL    kerl;

        private Replica(JdbcConnectionPool connections) throws Exception {
            this.connections = connections;
            try (var connection = connections.getConnection()) {
                var database = new H2Database();
                database.setConnection(new JdbcConnection(connection));
                try (var liquibase = new Liquibase("/initialize-thoth.xml", new ClassLoaderResourceAccessor(),
                                                   database)) {
                    liquibase.update((String) null);
                }
            }
            kerl = new UniKERLDirectPooled(connections, ALGORITHM).create();
        }

        @Override
        public void close() throws Exception {
            kerl.close();
            connections.dispose();
        }
    }

    @Override
    protected int getCardinality() {
        return 7;
    }

    /**
     * Every member is built knowing the whole view, as one is after a view change: a member refuses those that it does
     * not know
     */
    @Override
    protected void instantiate(SigningMember member, DynamicContext<Member> context,
                               ConcurrentSkipListMap<Digest, Member> serverMembers) {
        identities.keySet().forEach(context::activate);
        super.instantiate(member, context, serverMembers);
    }
}
