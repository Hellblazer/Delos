/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.support.ImmutablePendingViews;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * @author hal.hildebrand
 */
public class KeylessSeatTest {

    /**
     * Ethereal accepts a unit unverified from a process whose verifier is null, so a seat without a consensus key must
     * have a verifier which accepts nothing.
     */
    @Test
    public void aSeatWithoutAKeyVerifiesNothing() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        List<SigningMember> members = IntStream.range(0, 4)
                                               .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(
                                               stereotomy.newIdentifier()))
                                               .toList();
        var context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2,
                                                new ArrayList<Member>(members), 3);
        var keys = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy);
        var validators = new HashMap<Member, Verifier>();
        members.subList(0, 3).forEach(m -> validators.put(m, new DefaultVerifier(keys.getPublic())));
        var params = Parameters.newBuilder()
                               .build(RuntimeParameters.newBuilder()
                                                       .setContext(context)
                                                       .setMember(members.getFirst())
                                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .build());
        var view = new ViewContext(context, params, () -> new PendingViews(ImmutablePendingViews.EMPTY),
                                   new SignerImpl(keys.getPrivate(), ULong.MIN), validators,
                                   mock(BlockProducer.class));

        var verifiers = view.verifiersByPid();

        assertEquals(4, verifiers.length);
        var seat = view.roster().get(members.get(3).getId());
        assertNotNull(verifiers[seat], "a null verifier is no verification at all");
        var signer = new SignerImpl(keys.getPrivate(), ULong.MIN);
        var message = DigestAlgorithm.DEFAULT.getOrigin().toDigeste().toByteString();
        assertFalse(verifiers[seat].verify(signer.sign(message), message));
        assertTrue(verifiers[view.roster().get(members.get(0).getId())].verify(signer.sign(message), message));
    }
}
