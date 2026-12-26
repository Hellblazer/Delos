/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.stereotomy.event.proto.KeyEvent_;
import com.hellblazer.delos.thoth.grpc.dht.DhtClient;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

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

    /** It may have new keys, which are only not known here yet */
    @Test
    public void aSignatureWithUnknownKeysIsNoForgery() {
        var dht = dhts.firstEntry().getValue();
        var client = Mockito.mock(DhtClient.class);
        var member = dhts.lastKey();
        dht.reportSignature(member, client);
        assertThat(signalsOf(dht)).containsExactly("UNKNOWN_KEYS");
        Mockito.when(client.wasLastFailureProven()).thenReturn(true);
        dht.reportSignature(member, client);
        assertThat(signalsOf(dht)).hasSize(2).anyMatch(s -> s.startsWith("SIGNATURE_FAILURE"));
    }

    private static List<String> signalsOf(KerlDHT dht) {
        return dht.getByzantineProvider()
                  .getMemberAnomalyStates()
                  .values()
                  .stream()
                  .flatMap(state -> state.activeSignals().stream())
                  .toList();
    }

    private void start() {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(dht -> dht.start(Duration.ofMillis(10)));
    }
}
