/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Whether what the members answer shows that there is a chain
 *
 * @author hal.hildebrand
 */
public class ChainReportsTest {
    private static final DigestAlgorithm DIGEST = DigestAlgorithm.DEFAULT;

    private List<SigningMember> members;
    private ChainReports        reports;
    private int                 tolerance;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DIGEST), entropy);
        members = IntStream.range(0, 7)
                           .mapToObj(_ -> stereotomy.newIdentifier())
                           .map(ControlledIdentifierMember::new)
                           .map(m -> (SigningMember) m)
                           .toList();
        var context = new StaticContext<Member>(DIGEST.getOrigin(), 0.2, new ArrayList<Member>(members), 3);
        tolerance = context.toleranceLevel();
        assertTrue(tolerance > 0);
        reports = new ChainReports(context, DIGEST, members.getFirst().getId());
    }

    @Test
    public void oneMemberShowsAGenesisThatOthersHaveCertified() {
        assertTrue(report(1, genesis(members.subList(0, tolerance + 1))));
    }

    /** A founder signs as often as it likes */
    @Test
    public void oneMemberCannotMakeUpAChain() {
        var alone = members.get(1);
        assertFalse(report(1, genesis(IntStream.range(0, 5).mapToObj(_ -> alone).toList())));
        assertFalse(report(1, genesis(List.of())));
        assertEquals(0, reports.without(), "it has not said that there is none");
    }

    /** The founders have left, or have new keys */
    @Test
    public void moreMembersThanCanBeFaultyReportTheSame() {
        var genesis = genesis(List.of());
        for (int i = 1; i <= tolerance; i++) {
            assertFalse(report(i, genesis));
            assertFalse(report(i, genesis), "counted once");
        }
        assertTrue(report(tolerance + 1, genesis));
    }

    @Test
    public void certificationsOfAnotherBodyDoNotCount() {
        var forged = genesis(members).toBuilder();
        forged.getBlockBuilder().getGenesisBuilder().getInitialViewBuilder().setCheckpointTarget(66);
        assertFalse(report(1, forged.build()));
    }

    @Test
    public void malformedReportsSayNothing() {
        var malformed = genesis(List.of()).toBuilder();
        malformed.addCertifications(Certification.newBuilder().setId(Digeste.newBuilder().setType(99)));
        assertFalse(report(1, malformed.build()));
        assertFalse(report(2, CertifiedBlock.getDefaultInstance()));
    }

    /** Whoever passes the genesis on can have added one */
    @Test
    public void aMalformedCertificationDoesNotVoidTheOthers() {
        var genesis = genesis(members.subList(0, tolerance + 1)).toBuilder();
        genesis.addCertifications(0, Certification.newBuilder()
                                                  .setId(members.getFirst().getId().toDigeste())
                                                  .setSignature(Sig.newBuilder().setCode(99)));
        assertTrue(report(1, genesis.build()));
    }

    @Test
    public void countsWhoHasNone() {
        assertFalse(reports.add(members.get(1).getId(), Initial.getDefaultInstance()));
        assertFalse(reports.add(members.get(1).getId(), Initial.getDefaultInstance()));
        assertFalse(reports.add(members.get(2).getId(), Initial.getDefaultInstance()));
        assertEquals(2, reports.without());
    }

    private boolean report(int member, CertifiedBlock genesis) {
        return reports.add(members.get(member).getId(), Initial.newBuilder().setGenesis(genesis).build());
    }

    private CertifiedBlock genesis(List<SigningMember> certifiers) {
        var body = Block.newBuilder().setGenesis(Genesis.newBuilder().setInitialView(Reconfigure.newBuilder()));
        var block = body.setHeader(Header.newBuilder()
                                         .setHeight(0)
                                         .setBodyHash(HashedBlock.hashBody(body.build(), DIGEST).toDigeste())).build();
        var header = block.getHeader().toByteString();
        return CertifiedBlock.newBuilder()
                             .setBlock(block)
                             .addAllCertifications(certifiers.stream()
                                                             .map(m -> Certification.newBuilder()
                                                                                    .setId(m.getId().toDigeste())
                                                                                    .setSignature(
                                                                                    m.sign(header).toSig())
                                                                                    .build())
                                                             .toList())
                             .build();
    }
}
