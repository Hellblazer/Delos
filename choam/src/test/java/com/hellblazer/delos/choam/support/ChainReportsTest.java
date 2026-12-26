/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.Founding;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.context.Context;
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
import java.time.Duration;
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

    private Context<Member>     context;
    private List<SigningMember> members;
    private Founding            founding;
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
        context = new StaticContext<Member>(DIGEST.getOrigin(), 0.2, new ArrayList<Member>(members), 3);
        tolerance = context.toleranceLevel();
        assertTrue(tolerance > 0);
        founding = Founding.of(members, DIGEST.getOrigin(), DIGEST.getOrigin());
        reports = reports();
    }

    private ChainReports reports() {
        return new ChainReports(Parameters.newBuilder()
                                             .setFounding(founding)
                                             .build(RuntimeParameters.newBuilder()
                                                                     .setContext(context)
                                                                     .setMember(members.getFirst())
                                                                     .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                                     .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                                     .build()));
    }

    @Test
    public void oneMemberShowsAGenesisThatAQuorumHasCertified() {
        assertFalse(report(1, genesis(members.subList(0, founding.quorum() - 1))));
        assertTrue(report(1, genesis(members.subList(0, founding.quorum()))));
    }

    /** Anyone who passes a block on can add to its certifications */
    @Test
    public void aCertificationOfNobodyDoesNotVoidTheOthers() {
        var id = DIGEST.getOrigin().toDigeste().toBuilder().clearHash().addHash(1);
        var genesis = genesis(members).toBuilder();
        genesis.addCertifications(0, genesis.getCertifications(0).toBuilder().setId(id));
        assertTrue(report(1, genesis.build()));
    }

    /** A founder signs as often as it likes */
    @Test
    public void oneMemberCannotMakeUpAChain() {
        var alone = members.get(1);
        assertFalse(report(1, genesis(IntStream.range(0, 7).mapToObj(_ -> alone).toList())));
        assertFalse(report(1, genesis(List.of())));
        assertEquals(1, reports.answered());
    }

    /** Whoever has certified it */
    @Test
    public void aGenesisOfAnotherFoundingIsNone() {
        founding = Founding.of(members, DIGEST.getOrigin(), DIGEST.getLast());
        for (int i = 1; i < members.size(); i++) {
            assertFalse(report(i, genesis(members)));
        }
    }

    @Test
    public void moreMembersThanCanBeFaultyArePastTheGenesis() {
        var genesis = genesis(members);
        var checkpoint = CertifiedBlock.newBuilder();
        for (int i = 1; i <= tolerance + 1; i++) {
            assertFalse(reports.isPastGenesis());
            // the genesis stands in for a checkpoint until there is one
            reports.add(members.get(i).getId(), Initial.newBuilder().setGenesis(genesis).setCheckpoint(genesis).build(), System.nanoTime());
            assertFalse(reports.isPastGenesis());
            checkpoint.getBlockBuilder().getHeaderBuilder().setHeight(4);
            reports.add(members.get(i).getId(),
                        Initial.newBuilder().setGenesis(genesis).setCheckpoint(checkpoint).build(), System.nanoTime());
        }
        assertTrue(reports.isPastGenesis());
        assertTrue(reports.isPastFirstCheckpoint());
    }

    /** It follows the genesis, and a founder can still go on from that */
    @Test
    public void theFirstCheckpointIsTheBlockAfterTheGenesis() {
        var genesis = genesis(members);
        var checkpoint = CertifiedBlock.newBuilder();
        checkpoint.getBlockBuilder().getHeaderBuilder().setHeight(1);
        for (int i = 1; i <= tolerance + 1; i++) {
            reports.add(members.get(i).getId(),
                        Initial.newBuilder().setGenesis(genesis).setCheckpoint(checkpoint).build(), System.nanoTime());
        }
        assertTrue(reports.isPastGenesis());
        assertFalse(reports.isPastFirstCheckpoint());
    }

    /** All seven are founders. What two that are past it say can be a lie */
    @Test
    public void aQuorumOfTheFoundersIsAtTheStart() {
        var genesis = genesis(members);
        for (int i = 1; i <= founding.quorum(); i++) {
            assertFalse(reports.isAtStart());
            reportCheckpoint(i, genesis, 1);
        }
        assertTrue(reports.isAtStart());
        reportCheckpoint(6, genesis, 7);
        assertTrue(reports.isAtStart());
        reportCheckpoint(5, genesis, 7);
        assertFalse(reports.isAtStart(), "too few are at the start");
    }

    /** A founder can have made more checkpoints since. It takes long to ask all members of a large group */
    @Test
    public void anOldAnswerSaysNothingOfTheStart() {
        var genesis = genesis(members);
        var longAgo = System.nanoTime() - Duration.ofMinutes(10).toNanos();
        for (int i = 1; i < founding.quorum(); i++) {
            reportCheckpoint(i, genesis, 1);
        }
        reports.add(members.get(6).getId(), Initial.newBuilder().setGenesis(genesis).build(), longAgo);
        assertFalse(reports.isAtStart());
        reportCheckpoint(6, genesis, 1);
        assertTrue(reports.isAtStart());
    }

    @Test
    public void nobodyElseNeedsToBeAskedOncePastTheFirstCheckpoint() {
        for (int i = 1; i <= tolerance + 1; i++) {
            assertFalse(reports.isSettled());
            reportCheckpoint(i, genesis(members), 7);
        }
        assertTrue(reports.isSettled());
    }

    /** Those that have joined late do not tell how far the founders are */
    @Test
    public void newcomersSayNothingOfTheStart() {
        founding = Founding.of(members.subList(0, 4), DIGEST.getOrigin(), DIGEST.getOrigin());
        reports = reports();
        var genesis = genesis(members.subList(0, 4));
        for (int i = 2; i < 7; i++) {
            reportCheckpoint(i, genesis, 0);
        }
        assertTrue(reports.genesis().isPresent());
        assertFalse(reports.isAtStart());
        reportCheckpoint(1, genesis, 0);
        assertTrue(reports.isAtStart());
    }

    private void reportCheckpoint(int member, CertifiedBlock genesis, long height) {
        var checkpoint = CertifiedBlock.newBuilder();
        checkpoint.getBlockBuilder().getHeaderBuilder().setHeight(height);
        reports.add(members.get(member).getId(),
                    Initial.newBuilder().setGenesis(genesis).setCheckpoint(checkpoint).build(), System.nanoTime());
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
        var genesis = genesis(members.subList(0, founding.quorum())).toBuilder();
        genesis.addCertifications(0, Certification.newBuilder()
                                                  .setId(members.getFirst().getId().toDigeste())
                                                  .setSignature(Sig.newBuilder().setCode(99)));
        assertTrue(report(1, genesis.build()));
    }

    @Test
    public void countsWhoAnswers() {
        reports.add(members.get(1).getId(), Initial.getDefaultInstance(), System.nanoTime());
        reports.add(members.get(1).getId(), Initial.getDefaultInstance(), System.nanoTime());
        reports.add(members.get(2).getId(), Initial.getDefaultInstance(), System.nanoTime());
        assertEquals(2, reports.answered());
        assertTrue(reports.genesis().isEmpty());
    }

    private boolean report(int member, CertifiedBlock genesis) {
        reports.add(members.get(member).getId(), Initial.newBuilder().setGenesis(genesis).build(), System.nanoTime());
        return reports.genesis().isPresent();
    }

    private CertifiedBlock genesis(List<SigningMember> certifiers) {
        var id = founding.digest(DIGEST).toDigeste();
        var view = Reconfigure.newBuilder().setId(id);
        founding.founders()
                .forEach(f -> view.addJoinsBuilder().getMemberBuilder().getVmBuilder().setId(f.toDigeste()).setView(id));
        var body = Block.newBuilder()
                        .setGenesis(Genesis.newBuilder().setInitialView(view).setFounding(founding.toProto()));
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
