/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.gorgoneion;

import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

/**
 * Only credentials that have been authenticated enter the replay cache
 */
public class ReplayCacheAuthenticationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    /** The client keeps its credentials to try again when a registration fails */
    @Test
    public void aFailedRegistrationDoesNotUseUpTheNonce() throws Exception {
        var refuse = new AtomicBoolean(true);
        try (var harness = new GorgoneionHarness(1, 6, UnaryOperator.identity(), _ -> !refuse.get())) {
            var client = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
            var admissions = harness.admissionsFor(client);
            var credentials = GorgoneionHarness.credentials(admissions.apply(client.kerl(), TIMEOUT), client.kerl(),
                                                            client.getIdentifier().getSigner());
            assertThrows(StatusRuntimeException.class, () -> admissions.register(credentials, TIMEOUT));

            // a failure to enroll, thrown rather than given in the future
            refuse.set(false);
            doThrow(new IllegalStateException("not now")).doNothing().when(harness.observer).publish(any(), any());
            assertThrows(StatusRuntimeException.class, () -> admissions.register(credentials, TIMEOUT));

            assertNotNull(admissions.register(credentials, TIMEOUT));
            assertThrows(StatusRuntimeException.class, () -> admissions.register(credentials, TIMEOUT));
        }
    }

    @Test
    public void unauthenticatedCredentialsDoNotEnterTheCache() throws Exception {
        try (var harness = new GorgoneionHarness(1, 5)) {
            var client = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
            var other = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
            var admissions = harness.admissionsFor(client);
            var nonce = admissions.apply(client.kerl(), TIMEOUT);
            var signer = client.getIdentifier().getSigner();
            var genuine = GorgoneionHarness.credentials(nonce, client.kerl(), signer);

            // The nonce without the endorsements
            var unendorsed = GorgoneionHarness.credentials(nonce.toBuilder().clearSignatures().build(),
                                                           client.kerl(), signer);
            assertThrows(StatusRuntimeException.class, () -> admissions.register(unendorsed, TIMEOUT));
            // The endorsed nonce, attested by someone who does not hold the client's keys
            var forged = GorgoneionHarness.credentials(nonce, client.kerl(), other.getIdentifier().getSigner());
            assertThrows(StatusRuntimeException.class, () -> admissions.register(forged, TIMEOUT));

            assertEquals(0, harness.gorgoneion.getReplayCache().size(),
                         "unauthenticated credentials entered the replay cache");
            assertNotNull(admissions.register(genuine, TIMEOUT));
            assertEquals(1, harness.gorgoneion.getReplayCache().size());
            assertThrows(StatusRuntimeException.class, () -> admissions.register(genuine, TIMEOUT));
        }
    }
}
