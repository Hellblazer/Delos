/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.gorgoneion;

import com.hellblazer.delos.gorgoneion.proto.Notarization;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Credentials are taken only from the one that they are for
 *
 * @author hal.hildebrand
 */
public class RegistrantTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    /** A member that has not seen the credentials before is given them by somebody who has got hold of them */
    @Test
    public void nobodyElseCanUseTheCredentials() throws Exception {
        try (var harness = new GorgoneionHarness(1, 8)) {
            var client = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
            var other = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
            var admissions = harness.admissionsFor(client);
            var credentials = GorgoneionHarness.credentials(admissions.apply(client.kerl(), TIMEOUT), client.kerl(),
                                                            client.getIdentifier().getSigner());

            var refused = assertThrows(StatusRuntimeException.class,
                                       () -> harness.admissionsFor(other).register(credentials, TIMEOUT));
            assertEquals(Status.Code.UNAUTHENTICATED, refused.getStatus().getCode());
            verify(harness.observer, never()).publish(any(), any());

            // and that has not used up the nonce
            assertNotNull(admissions.register(credentials, TIMEOUT));
        }
    }

    /** The members ask each other with these calls, but the same router takes in applicants */
    @Test
    public void nobodyElseCanHaveTheMembersEnrolThem() throws Exception {
        try (var harness = new GorgoneionHarness(1, 10)) {
            var client = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
            var other = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
            var nonce = harness.admissionsFor(client).apply(client.kerl(), TIMEOUT);
            var credentials = GorgoneionHarness.credentials(nonce, client.kerl(), client.getIdentifier().getSigner());

            var endorsement = harness.endorsementFor(other);
            var refused = assertThrows(StatusRuntimeException.class, () -> endorsement.validate(credentials, TIMEOUT));
            assertEquals(Status.Code.PERMISSION_DENIED, refused.getStatus().getCode());

            var notarization = Notarization.newBuilder().setKerl(client.kerl()).build();
            refused = assertThrows(StatusRuntimeException.class, () -> endorsement.enroll(notarization, TIMEOUT));
            assertEquals(Status.Code.PERMISSION_DENIED, refused.getStatus().getCode());
            verify(harness.observer, never()).publish(any(), any());
        }
    }

    /** It is the identifier that counts, and not the keys that it had at first */
    @Test
    public void anApplicantThatHasRotatedItsKeysCanUseThem() throws Exception {
        try (var harness = new GorgoneionHarness(1, 9)) {
            var client = new ControlledIdentifierMember(harness.stereotomy.newIdentifier());
            client.getIdentifier().rotate();
            var admissions = harness.admissionsFor(client);
            var credentials = GorgoneionHarness.credentials(admissions.apply(client.kerl(), TIMEOUT), client.kerl(),
                                                            client.getIdentifier().getSigner());
            assertNotNull(admissions.register(credentials, TIMEOUT));
        }
    }
}
