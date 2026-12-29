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
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * One call can append attachments to the events of several identifiers, which have other replicas
 *
 * @author hal.hildebrand
 */
public class AttachmentsOfManyTest extends AbstractDhtTest {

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
