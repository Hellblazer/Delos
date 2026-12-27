/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.stereotomy.Unanswered;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.proto.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.proto.IdentAndSeq;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachments;
import com.hellblazer.delos.stereotomy.event.proto.Validation_;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.thoth.exception.DhtTimeoutException;
import org.h2.jdbcx.JdbcConnectionPool;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Every write and read ends once its time is up
 *
 * @author hal.hildebrand
 */
public class OperationTimeoutTest extends AbstractDhtTest {

    @Test
    public void operationsEndWhenTheTimeIsUp() {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(d -> d.start(Duration.ofSeconds(60)));
        var dht = dhts.firstEntry().getValue();
        var identifier = identities.values().iterator().next();
        var event = kerl.getKeyEvent(identifier.getCoordinates());
        var coordinates = event.getCoordinates().toEventCoords();
        var ident = identifier.getIdentifier().toIdent();
        var attachment = AttachmentEvent.newBuilder()
                                        .setCoordinates(coordinates)
                                        .setAttachment(new AttachmentImpl(
                                        Seal.DigestSeal.construct(DigestAlgorithm.DEFAULT.getOrigin())).toAttachemente())
                                        .build();
        var validations = Validations.newBuilder()
                                     .setCoordinates(coordinates)
                                     .addValidations(Validation_.newBuilder().setValidator(coordinates))
                                     .build();
        var log = KERL_.newBuilder()
                       .addEvents(KeyEventWithAttachments.newBuilder()
                                                         .setInception(event.toKeyEvent_().getInception()))
                       .build();

        ends("append event", () -> dht.append(event.toKeyEvent_()));
        ends("append KERL", () -> dht.append(log));
        ends("append attachment", () -> dht.append(attachment));
        ends("append attachments", () -> dht.appendAttachments(List.of(attachment)));
        ends("append validations", () -> dht.appendValidations(validations));
        ends("get attachment", () -> dht.getAttachment(coordinates));
        ends("get KERL", () -> dht.getKERL(ident));
        ends("get key state", () -> dht.getKeyState(ident));
        ends("get key state at coordinates", () -> dht.getKeyState(coordinates));
        ends("get key state at sequence", () -> dht.getKeyState(ident, ULong.valueOf(0)));
        ends("get key state by number",
             () -> dht.getKeyStateSeqNum(IdentAndSeq.newBuilder().setIdentifier(ident).build()));
        ends("get key state with attachments", () -> dht.getKeyStateWithAttachments(coordinates));
        ends("get key state with validations", () -> dht.getKeyStateWithEndorsementsAndValidations(coordinates));
        ends("get validations", () -> dht.getValidations(coordinates));

        // what reads through the cache is told that it was not answered, not that there is nothing
        var cached = dht.asKERL();
        // all can have been asked before the millisecond is up, without a majority for one answer
        assertInstanceOf(Unanswered.class, assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThrows(
        RuntimeException.class, () -> cached.getKeyEvent(event.getCoordinates()))));
        ends("read a key state through the cache", () -> cached.getKeyState(identifier.getIdentifier()));
        ends("read validations through the cache", () -> cached.getValidations(event.getCoordinates()));
        // and what cannot be read in time is not verified
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            var validation = dht.getAni().eventValidation(Duration.ofSeconds(1));
            assertFalse(validation.validate(identifier.getIdentifier()));
            var verifier = dht.getVerifiers().verifierFor(identifier.getIdentifier()).orElseThrow();
            assertFalse(verifier.verify(identifier.getSigner().sign(new byte[4]), new byte[4]));
        });
    }

    /** No member has answered twice over by the time that a millisecond is up */
    private void ends(String operation, Executable call) {
        assertTimeoutPreemptively(Duration.ofSeconds(20),
                                  () -> assertThrows(DhtTimeoutException.class, call, operation), operation);
    }

    /** A warm machine answers within the millisecond, so the replicas take longer than that */
    @Override
    protected BiFunction<KerlDHT, KERL.AppendKERL, KERL.AppendKERL> wrap() {
        return (_, kerl) -> {
            LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
            return kerl;
        };
    }

    @Override
    protected void instantiate(SigningMember member, DynamicContext<Member> context,
                               ConcurrentSkipListMap<Digest, Member> serverMembers) {
        context.activate(member);
        final var url = String.format("jdbc:h2:mem:%s-%s;DB_CLOSE_ON_EXIT=FALSE", member.getId(), prefix);
        JdbcConnectionPool connectionPool = JdbcConnectionPool.create(url, "", "");
        connectionPool.setMaxConnections(10);
        var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(2));
        routers.put(member, router);
        dhts.put(member,
                 new KerlDHT(Duration.ofMillis(20), context, member, wrap(), connectionPool, DigestAlgorithm.DEFAULT,
                             router, Duration.ofMillis(1), 0.0125, null));
    }
}
