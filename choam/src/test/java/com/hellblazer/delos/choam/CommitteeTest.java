/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.Join;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.proto.SignedViewMember;
import com.hellblazer.delos.choam.proto.ViewMember;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.proto.PubKey;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Test Committee.validatorsOf() strict validation with grace period and Byzantine monitoring.
 * Tests Delos-i642 (Verifier Bypass Fix).
 *
 * @author hal.hildebrand
 */
public class CommitteeTest {
    private static final Logger log = LoggerFactory.getLogger(CommitteeTest.class);

    private FeatureFlagManager manager;
    private StaticContext<Member> context;
    private ControlledIdentifierMember member1;
    private ControlledIdentifierMember member2;
    private ControlledIdentifierMember member3;
    private ControlledIdentifierMember member4;
    private Map<Digest, Member> members;
    private SecureRandom entropy;

    @BeforeEach
    public void setUp() throws Exception {
        // Reset feature flags before each test
        manager = FeatureFlagManager.getInstance();
        for (FeatureFlags flag : FeatureFlags.values()) {
            manager.resetToDefault(flag.name());
        }

        // Create test members with identities (minimum 4 for BFT)
        entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[]{1, 2, 3});
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);

        member1 = new ControlledIdentifierMember(stereotomy.newIdentifier());
        entropy.setSeed(new byte[]{4, 5, 6});
        member2 = new ControlledIdentifierMember(stereotomy.newIdentifier());
        entropy.setSeed(new byte[]{7, 8, 9});
        member3 = new ControlledIdentifierMember(stereotomy.newIdentifier());
        entropy.setSeed(new byte[]{10, 11, 12});
        member4 = new ControlledIdentifierMember(stereotomy.newIdentifier());

        // Create context with members
        members = new HashMap<>();
        members.put(member1.getId(), member1);
        members.put(member2.getId(), member2);
        members.put(member3.getId(), member3);
        members.put(member4.getId(), member4);

        context = new StaticContext<>(DigestAlgorithm.DEFAULT.getOrigin(), 0.1,
                                      List.of(member1, member2, member3, member4), 3);
    }

    @AfterEach
    public void tearDown() {
        // Clean up system properties and runtime overrides
        for (FeatureFlags flag : FeatureFlags.values()) {
            System.clearProperty(flag.getSystemProperty());
        }
        manager.resetAll();
    }

    /**
     * Test that a validator without a consensus key is excluded, and that the three remaining of four, which tolerate
     * that one fault, form the committee.
     */
    @Test
    public void testStrictValidationExcludesValidatorsWithoutKeys() {
        // Enable strict validation
        FeatureFlags.VERIFIER_VALIDATION.setEnabled(true);

        // Create reconfigure with validator lacking consensus key (need 4 for BFT)
        var reconfigure = createReconfigure(
            createViewMember(member1.getId(), null),  // No consensus key
            createViewMember(member2.getId(), generateFakeConsensusKey()),
            createViewMember(member3.getId(), generateFakeConsensusKey()),
            createViewMember(member4.getId(), generateFakeConsensusKey())
        );

        var validators = Committee.validatorsOf(reconfigure, context, member1.getId(), log);

        assertEquals(3, validators.size());
        assertTrue(validators.keySet().stream().noneMatch(m -> m.getId().equals(member1.getId())),
                   "A member without a key is not a validator");
    }

    /** A seat without a consensus key is no validator, whether or not verifier validation is enabled */
    @Test
    public void aSeatWithoutAKeyIsNoValidatorWithTheFlagDisabled() {
        FeatureFlags.VERIFIER_VALIDATION.setEnabled(false);
        var reconfigure = createReconfigure(
            createViewMember(member1.getId(), null),  // No consensus key
            createViewMember(member2.getId(), generateFakeConsensusKey()),
            createViewMember(member3.getId(), generateFakeConsensusKey()),
            createViewMember(member4.getId(), generateFakeConsensusKey())
        );

        var validators = Committee.validatorsOf(reconfigure, context, member1.getId(), log);

        assertEquals(3, validators.size());
        assertTrue(validators.keySet().stream().noneMatch(m -> m.getId().equals(member1.getId())));
    }

    /** Disabling verifier validation at runtime does not waive the quorum of keys */
    @Test
    public void theQuorumOfKeysIsRequiredWithTheFlagDisabled() {
        // 2 of 4 missing: below the quorum
        var reconfigure = createReconfigure(
            createViewMember(member1.getId(), null),
            createViewMember(member2.getId(), null),
            createViewMember(member3.getId(), generateFakeConsensusKey()),
            createViewMember(member4.getId(), generateFakeConsensusKey())
        );
        assertThrows(IllegalStateException.class,
                     () -> Committee.validatorsOf(reconfigure, context, member1.getId(), log));

        FeatureFlags.VERIFIER_VALIDATION.setEnabled(false);

        assertThrows(IllegalStateException.class,
                     () -> Committee.validatorsOf(reconfigure, context, member1.getId(), log));
    }

    /**
     * Test concurrent validations with feature flag enabled (thread safety).
     */
    @Test
    public void testConcurrentValidationsWithStrictMode() throws InterruptedException {
        // Enable strict validation
        FeatureFlags.VERIFIER_VALIDATION.setEnabled(true);

        var validReconfigure = createReconfigure(
            createViewMember(member1.getId(), generateFakeConsensusKey()),
            createViewMember(member2.getId(), generateFakeConsensusKey()),
            createViewMember(member3.getId(), generateFakeConsensusKey()),
            createViewMember(member4.getId(), generateFakeConsensusKey())
        );

        // Run 100 concurrent validations
        var threads = new Thread[100];
        var exceptions = new ArrayList<Exception>();

        for (int i = 0; i < threads.length; i++) {
            threads[i] = Thread.ofVirtual().start(() -> {
                try {
                    var validators = Committee.validatorsOf(validReconfigure, context, member1.getId(), log);
                    assertNotNull(validators);
                    assertEquals(4, validators.size());
                } catch (Exception e) {
                    synchronized (exceptions) {
                        exceptions.add(e);
                    }
                }
            });
        }

        // Wait for all threads
        for (Thread thread : threads) {
            thread.join();
        }

        // Should have no exceptions
        assertTrue(exceptions.isEmpty(),
                   "Should not have exceptions in concurrent validations: " + exceptions);
    }

    // Helper methods

    private Reconfigure createReconfigure(ViewMember... members) {
        var builder = Reconfigure.newBuilder();
        for (ViewMember vm : members) {
            builder.addJoins(Join.newBuilder()
                                .setMember(SignedViewMember.newBuilder()
                                              .setVm(vm)
                                              .build())
                                .build());
        }
        return builder.build();
    }

    private ViewMember createViewMember(Digest memberId, PubKey consensusKey) {
        var builder = ViewMember.newBuilder()
            .setId(memberId.toDigeste())
            .setView(DigestAlgorithm.DEFAULT.getOrigin().toDigeste());

        if (consensusKey != null) {
            builder.setConsensusKey(consensusKey);
        }

        return builder.build();
    }

    private PubKey generateFakeConsensusKey() {
        // Generate a consensus key using the default signature algorithm (ED_25519)
        var keyPair = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy);
        return bs(keyPair.getPublic());
    }
}
