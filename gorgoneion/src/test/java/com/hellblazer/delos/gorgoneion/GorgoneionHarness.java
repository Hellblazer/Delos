/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.gorgoneion;

import com.google.protobuf.Any;
import com.google.protobuf.Timestamp;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.gorgoneion.comm.admissions.AdmissionsServer;
import com.hellblazer.delos.gorgoneion.comm.admissions.AdmissionsService;
import com.hellblazer.delos.gorgoneion.comm.endorsement.Endorsement;
import com.hellblazer.delos.gorgoneion.comm.endorsement.EndorsementClient;
import com.hellblazer.delos.gorgoneion.comm.endorsement.EndorsementServer;
import com.hellblazer.delos.gorgoneion.comm.endorsement.EndorsementService;
import com.hellblazer.delos.gorgoneion.proto.Attestation;
import com.hellblazer.delos.gorgoneion.proto.Credentials;
import com.hellblazer.delos.gorgoneion.proto.SignedAttestation;
import com.hellblazer.delos.gorgoneion.proto.SignedNonce;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.services.proto.ProtoEventObserver;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import static org.mockito.Mockito.mock;

/**
 * A context of members, a Gorgoneion on the first of them and a client link to it
 */
class GorgoneionHarness implements AutoCloseable {
    final MemKERL                          kerl     = new MemKERL(DigestAlgorithm.DEFAULT);
    final ProtoEventObserver               observer = mock(ProtoEventObserver.class);
    final String                           prefix   = UUID.randomUUID().toString();
    final List<ControlledIdentifierMember> members  = new ArrayList<>();
    final StereotomyImpl                   stereotomy;
    final DynamicContext<Member>           context;
    final Parameters                       parameters;
    final Gorgoneion                       gorgoneion;
    private final List<Router>             routers  = new ArrayList<>();

    GorgoneionHarness(int size, int seed) throws Exception {
        this(size, seed, UnaryOperator.identity());
    }

    /**
     * @param view how the Gorgoneion under test sees the KERL
     */
    GorgoneionHarness(int size, int seed, UnaryOperator<KERL> view) throws Exception {
        this(size, seed, view, _ -> true);
    }

    /**
     * @param verifier of the attestations of applicants
     */
    GorgoneionHarness(int size, int seed, UnaryOperator<KERL> view, Predicate<SignedAttestation> verifier)
    throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 4, 2, (byte) seed });
        stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        var builder = DynamicContext.<Member>newBuilder();
        builder.setCardinality(size);
        context = builder.build();
        for (int i = 0; i < size; i++) {
            var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
            members.add(member);
            context.activate(member);
        }
        parameters = Parameters.newBuilder().setKerl(view.apply(kerl)).build();
        gorgoneion = new Gorgoneion(verifier, (c, v) -> Any.getDefaultInstance(), parameters, members.getFirst(),
                                    context, observer, router(members.getFirst()), null);
    }

    static Credentials credentials(SignedNonce nonce, KERL_ kerl, Signer signer) {
        return credentials(nonce, kerl, signer, Instant.now());
    }

    static Credentials credentials(SignedNonce nonce, KERL_ kerl, Signer signer, Instant now) {
        var attestation = Attestation.newBuilder()
                                     .setAttestation(Any.getDefaultInstance())
                                     .setTimestamp(Timestamp.newBuilder()
                                                            .setSeconds(now.getEpochSecond())
                                                            .setNanos(now.getNano()))
                                     .setNonce(signer.sign(nonce.toByteString()).toSig())
                                     .setKerl(kerl)
                                     .build();
        return Credentials.newBuilder()
                          .setNonce(nonce)
                          .setAttestation(SignedAttestation.newBuilder()
                                                           .setAttestation(attestation)
                                                           .setSignature(signer.sign(attestation.toByteString())
                                                                               .toSig()))
                          .build();
    }

    Admissions admissionsFor(ControlledIdentifierMember client) {
        var router = router(client);
        var communications = router.create(client, context.getId(), mock(AdmissionsService.class), ":admissions",
                                           r -> new AdmissionsServer(router.getClientIdentityProvider(), r, null),
                                           AdmissionsClient.getCreate(), Admissions.getLocalLoopback(client));
        return communications.connect(members.getFirst());
    }

    /** The link that the members use among themselves */
    Endorsement endorsementFor(ControlledIdentifierMember caller) {
        var router = router(caller);
        var service = mock(EndorsementService.class);
        var communications = router.create(caller, context.getId(), service, ":endorsement",
                                           r -> new EndorsementServer(router.getClientIdentityProvider(), r, null),
                                           EndorsementClient.getCreate(null),
                                           Endorsement.getLocalLoopback(caller, service));
        return communications.connect(members.getFirst());
    }

    @Override
    public void close() {
        gorgoneion.close();
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
    }

    Router router(ControlledIdentifierMember member) {
        var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(2));
        router.start();
        routers.add(router);
        return router;
    }
}
