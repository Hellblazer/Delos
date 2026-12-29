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
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachments;
import com.hellblazer.delos.stereotomy.event.proto.Validation_;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.thoth.exception.DhtQuorumException;
import com.hellblazer.delos.thoth.exception.DhtResourceException;
import com.hellblazer.delos.thoth.metrics.KerlDhtMetrics;
import com.hellblazer.delos.thoth.metrics.MicrometerKerlDhtMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * One call can append attachments to the events of several identifiers, which have other replicas
 *
 * @author hal.hildebrand
 */
public class AttachmentsOfManyTest extends AbstractDhtTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Test
    public void eachGoesToTheReplicasOfItsIdentifier() throws Exception {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(dht -> dht.start(Duration.ofHours(1)));
        var dht = dhts.firstEntry().getValue();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 7 });
        var controller = new StereotomyImpl(new MemKeyStore(), dht.asKERL(), entropy);

        var attachments = new ArrayList<AttachmentEvent>();
        for (int i = 0; i < 12; i++) {
            var identifier = controller.newIdentifier();
            var event = dht.asKERL().getKeyEvent(identifier.getLastEstablishmentEvent());
            attachments.add(ProtobufEventFactory.INSTANCE.attachment(event, new AttachmentImpl(
            Map.of(0, identifier.getSigner().sign("endorsement " + i)))));
        }
        var placements = attachments.stream()
                                    .map(a -> context.bftSubset(DigestAlgorithm.DEFAULT.digest(
                                    a.coordinates().getIdentifier().toIdent().toByteString())))
                                    .collect(Collectors.toSet());
        assertTrue(placements.size() > 1, "setup: all have the same replicas");

        dht.asKERL().append(attachments);

        for (var attachment : attachments) {
            assertEquals(attachment.attachments().toAttachemente(),
                         dht.getAttachment(attachment.coordinates().toEventCoords()));
        }
    }

    /** The replicas of one identifier cannot be reached. The attachments of the other are stored, and the caller is told */
    @Test
    public void oneThatFailsDoesNotKeepTheOthersFromTheirs() throws Exception {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(dht -> dht.start(Duration.ofHours(1)));
        var dht = dhts.firstEntry().getValue();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 7 });
        var controller = new StereotomyImpl(new MemKeyStore(), dht.asKERL(), entropy);
        var attachments = new ArrayList<AttachmentEvent>();
        for (int i = 0; i < 12; i++) {
            var identifier = controller.newIdentifier();
            var event = dht.asKERL().getKeyEvent(identifier.getLastEstablishmentEvent());
            attachments.add(ProtobufEventFactory.INSTANCE.attachment(event, new AttachmentImpl(
            Map.of(0, identifier.getSigner().sign("endorsement " + i)))));
        }
        var first = attachments.getFirst();
        var gone = replicasOf(first);
        gone.remove(dhts.firstKey());
        var other = attachments.stream().filter(a -> {
            var left = replicasOf(a);
            left.removeAll(gone);
            return left.size() >= context.quorum();
        }).findFirst().orElseThrow(() -> new IllegalStateException("setup: all lose their quorum"));
        gone.forEach(m -> routers.get(m).close(Duration.ZERO));
        var third = attachments.stream().filter(a -> a != first && a != other).filter(a -> {
            var left = replicasOf(a);
            left.removeAll(gone);
            return left.size() < context.quorum();
        }).findFirst().orElseThrow(() -> new IllegalStateException("setup: the others keep their quorum"));

        var failed = assertThrows(DhtQuorumException.class, () -> dht.asKERL().append(List.of(first, third, other)));
        assertTrue(failed.operation().contains(first.coordinates().getIdentifier().toString()), failed.operation());
        assertEquals(1, failed.getSuppressed().length);
        var next = assertInstanceOf(DhtQuorumException.class, failed.getSuppressed()[0]);
        assertTrue(next.operation().contains(third.coordinates().getIdentifier().toString()), next.operation());
        assertEquals(other.attachments().toAttachemente(), dht.getAttachment(other.coordinates().toEventCoords()));

        // as with events
        var last = attachments.stream().filter(a -> a != first && a != other).filter(a -> {
            var left = replicasOf(a);
            left.removeAll(gone);
            return left.size() >= context.quorum();
        }).findFirst().orElseThrow(() -> new IllegalStateException("setup: only one keeps its quorum"));
        assertThrows(DhtQuorumException.class, () -> dht.asKERL().append(List.of(), List.of(first, last)));
        assertEquals(last.attachments().toAttachemente(), dht.getAttachment(last.coordinates().toEventCoords()));
    }

    /** Those that follow are not tried */
    @Test
    public void anInterruptEndsIt() throws Exception {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(dht -> dht.start(Duration.ofHours(1)));
        var dht = dhts.firstEntry().getValue();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 7 });
        var controller = new StereotomyImpl(new MemKeyStore(), dht.asKERL(), entropy);
        var attachments = new ArrayList<com.hellblazer.delos.stereotomy.event.proto.AttachmentEvent>();
        for (int i = 0; i < 2; i++) {
            var identifier = controller.newIdentifier();
            var event = dht.asKERL().getKeyEvent(identifier.getLastEstablishmentEvent());
            attachments.add(ProtobufEventFactory.INSTANCE.attachment(event, new AttachmentImpl(
            Map.of(0, identifier.getSigner().sign("endorsement " + i)))).toEvent_());
        }

        Thread.currentThread().interrupt();
        var failed = assertThrows(DhtResourceException.class, () -> dht.appendAttachments(attachments));
        assertTrue(Thread.interrupted());
        assertInstanceOf(InterruptedException.class, failed.getCause());
        assertEquals(0, failed.getSuppressed().length, "the second was tried");
    }

    /** That too few have answered is not the same as a failure of this member */
    @Test
    public void whatTooFewHaveAnsweredIsToldAsThat() throws Exception {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(dht -> dht.start(Duration.ofHours(1)));
        var dht = dhts.firstEntry().getValue();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 7 });
        var identifier = new StereotomyImpl(new MemKeyStore(), dht.asKERL(), entropy).newIdentifier();
        var event = dht.asKERL().getKeyEvent(identifier.getLastEstablishmentEvent());
        var attachment = ProtobufEventFactory.INSTANCE.attachment(event, new AttachmentImpl(
        Map.of(0, identifier.getSigner().sign("endorsement"))));
        var kerl = KERL_.newBuilder().addEvents(KeyEventWithAttachments.newBuilder().setInception(event.toKeyEvent_().getInception())).build();
        var keyEvents = List.of(event.toKeyEvent_());
        var coordinates = event.getCoordinates().toEventCoords();
        routers.values().forEach(r -> r.close(Duration.ZERO));

        assertThrows(DhtQuorumException.class, () -> dht.append(attachment.toEvent_()));
        assertThrows(DhtQuorumException.class, () -> dht.append(kerl));
        assertThrows(DhtQuorumException.class, () -> dht.append(keyEvents));
        assertThrows(DhtQuorumException.class, () -> dht.appendAttachments(List.of(attachment.toEvent_())));
        assertThrows(DhtQuorumException.class,
                     () -> dht.appendValidations(Validations.newBuilder().setCoordinates(coordinates)
                                                            .addValidations(Validation_.getDefaultInstance()).build()));
        assertThrows(DhtQuorumException.class, () -> dht.getAttachment(coordinates));
        assertThrows(DhtQuorumException.class, () -> dht.getKeyEvent(coordinates));
        assertThrows(DhtQuorumException.class, () -> dht.getKERL(event.getIdentifier().toIdent()));
    }

    /** A series of its own for each identifier or event would never be dropped */
    @Test
    public void theMetricsHaveNoSeriesForEachIdentifier() throws Exception {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(dht -> dht.start(Duration.ofHours(1)));
        var dht = dhts.firstEntry().getValue();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 7 });
        var controller = new StereotomyImpl(new MemKeyStore(), dht.asKERL(), entropy);
        for (int i = 0; i < 3; i++) {
            var identifier = controller.newIdentifier();
            var event = dht.asKERL().getKeyEvent(identifier.getLastEstablishmentEvent());
            var attachment = ProtobufEventFactory.INSTANCE.attachment(event, new AttachmentImpl(
            Map.of(0, identifier.getSigner().sign("endorsement " + i)))).toEvent_();
            dht.append(attachment);
            dht.appendAttachments(List.of(attachment));
        }
        assertEquals(Set.of("appendEvent", "appendAttachments"),
                     registry.getMeters()
                             .stream()
                             .map(m -> m.getId())
                             .filter(id -> id.getName().endsWith("quorum.respondents"))
                             .map(id -> id.getTag("operation"))
                             .filter(operation -> operation.startsWith("append"))
                             .collect(Collectors.toSet()));
    }

    @Override
    protected KerlDhtMetrics dhtMetrics() {
        return new MicrometerKerlDhtMetrics(registry);
    }

    private Set<Member> replicasOf(AttachmentEvent attachment) {
        return new HashSet<>(context.bftSubset(DigestAlgorithm.DEFAULT.digest(
        attachment.coordinates().getIdentifier().toIdent().toByteString())));
    }

    @Override
    protected int getCardinality() {
        return 20;
    }

    /** With few enough rings that the replicas of two identifiers can be other members */
    @Override
    protected DynamicContext<Member> newContext() {
        return DynamicContext.newBuilder().setpByz(0.01).setCardinality(getCardinality()).build();
    }
}
