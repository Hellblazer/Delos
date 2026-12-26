/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth.grpc.dht;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.thoth.proto.SignedDhtResponse;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.security.SecureRandom;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

public class DhtClientTest {

    /** Neither answer counts, but only the one made with keys that are known here is proof against the member */
    @Test
    public void onlyASignatureOfKnownKeysIsProof() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 9, 9, 9 });
        var content = ByteString.copyFromUtf8("an answer");
        var keys = SignatureAlgorithm.ED_25519.generateKeyPair(entropy);
        var signature = new Signer.SignerImpl(keys.getPrivate(), ULong.valueOf(1)).sign(content);
        var response = SignedDhtResponse.newBuilder().setContent(content).setSig(signature.toSig()).build();
        // its verify answers false
        var member = Mockito.mock(Member.class);
        var channel = Mockito.mock(ManagedServerChannel.class);
        Mockito.when(channel.getMember()).thenReturn(member);
        var client = new DhtClient(channel, Duration.ofSeconds(1), null);
        for (var known : new boolean[] { true, false }) {
            Mockito.when(member.isMadeWithKnownKeys(signature)).thenReturn(known);
            client.verifySignature(response);
            assertThat(client.wasLastVerificationValid()).isFalse();
            assertThat(client.wasLastFailureProven()).isEqualTo(known);
        }
        client.verifySignature(SignedDhtResponse.newBuilder().setContent(content).build());
        assertThat(client.wasLastVerificationValid()).isTrue();
        assertThat(client.wasLastFailureProven()).isFalse();
    }
}
