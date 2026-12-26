/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.stereotomy.event.proto.KeyEvent_;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A member is charged with what it has done, and not with what others say in its name or what the one that asks lacks.
 *
 * @author hal.hildebrand
 */
public class UnprovenChargesTest extends AbstractDhtTest {

    /** Anyone can write an event that names a member */
    @Test
    public void aMalformedEventIsNotTheFaultOfWhomItNames() {
        start();
        var named = identities.values().iterator().next();
        var event = kerl.getKeyEvent(named.getLastEstablishmentEvent()).toKeyEvent_();
        var inception = event.getInception();
        var malformed = KeyEvent_.newBuilder(event)
                                 .setInception(inception.toBuilder()
                                                        .setCommon(inception.getCommon().toBuilder().clearAuthentication()))
                                 .build();
        assertThat(DhtValidationPipeline.validateEventStructure(malformed)).isFalse();
        var dht = dhts.firstEntry().getValue();
        try {
            dht.append(List.of(malformed));
        } catch (RuntimeException e) {
            // refused by the others
        }
        assertThat(dht.getByzantineProvider()
                      .getMemberAnomalyStates()
                      .values()
                      .stream()
                      .flatMap(state -> state.activeSignals().stream())).noneMatch(s -> s.contains("STRUCTURAL"));
    }

    /** The store of this member may lack what the others hold. A quorum of them is not at fault for it */
    @Test
    public void aQuorumIsNotChargedForWhatThisMemberCannotCheck() throws Exception {
        start();
        for (var dht : dhts.values()) {
            for (var identity : identities.values()) {
                dht.append(List.of(kerl.getKeyEvent(identity.getLastEstablishmentEvent()).toKeyEvent_()));
                assertThat(dht.getKeyState(identity.getIdentifier().toIdent())).isNotNull();
            }
        }
        // the check runs after the answer, and here also after the others can be reached
        var asking = dhts.firstEntry();
        routers.forEach((member, router) -> {
            if (!member.equals(asking.getKey())) {
                router.close(Duration.ZERO);
            }
        });
        Thread.sleep(2_000);
        for (var dht : dhts.values()) {
            assertThat(dht.getByzantineProvider().getMemberAnomalyStates().values().stream().flatMap(
            state -> state.activeSignals().stream())).noneMatch(s -> s.startsWith("VALIDATION"));
        }
    }

    private void start() {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(dht -> dht.start(Duration.ofMillis(10)));
    }
}
